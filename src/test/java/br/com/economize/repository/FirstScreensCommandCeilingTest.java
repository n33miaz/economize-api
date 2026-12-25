package br.com.economize.repository;

import br.com.economize.model.BankTransaction;
import br.com.economize.model.Category;
import br.com.economize.model.CategoryBudget;
import br.com.economize.model.ConnectorAccount;
import br.com.economize.model.FamilyGroup;
import br.com.economize.model.FamilyMember;
import br.com.economize.model.IncomeSource;
import br.com.economize.model.InvestmentPosition;
import br.com.economize.model.RecurringSeries;
import br.com.economize.model.RecurringSeriesLink;
import br.com.economize.model.ShoppingItem;
import br.com.economize.model.ShoppingTrip;
import br.com.economize.model.Transaction;
import br.com.economize.model.User;
import br.com.economize.security.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Quantos comandos SQL cada rota das primeiras telas manda, com a aplicação
 * inteira (filtro, controller, serviço e banco).
 *
 * <p>As relações do modelo são preguiçosas e o banco fica longe da API: uma
 * relação lida dentro de um laço custa uma ida ao banco por linha, e nenhum
 * teste de resposta percebe. Aqui a mesma rota é medida com 1 e com 20 linhas
 * de relações diferentes, e os números são <b>tetos</b>: a mudança que voltar a
 * perguntar linha a linha reprova.
 *
 * <p>As respostas também são comparadas inteiras, com as casas decimais, contra
 * as gravadas em {@code first-screens-answers.json} — tiradas ANTES de as
 * consultas mudarem. Gastar menos comandos não pode mudar um centavo.
 */
@AutoConfigureWebTestClient
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Teto de comandos SQL das primeiras telas")
class FirstScreensCommandCeilingTest {

    private static final LocalDate HOJE = LocalDate.of(2026, 11, 13);
    private static final Pattern UUID_NO_TEXTO = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    /** Carimbos do relógio do servidor: mudam a cada execução e não são resposta. */
    private static final Set<String> CARIMBOS = Set.of("createdAt", "updatedAt", "joinedAt", "closedAt",
            "transactionDate", "importedAt");

    private static final String[] ROTAS = {
            "/users/me", "/users/me/stats", "/wallet/transactions",
            "/accounts", "/accounts/balance-check",
            "/transactions?month=2026-11", "/transactions/review", "/transactions/review/count",
            "/categories", "/analytics/monthly?month=2026-11",
            "/analytics/budgets", "/analytics/budgets/status?month=2026-11",
            "/analytics/commitments", "/analytics/income-pattern",
            "/investments/summary", "/investments/positions", "/investments/movements",
            "/family", "/family/analytics/monthly?month=2026-11", "/family/transactions?month=2026-11",
            "/shopping/trips", "/shopping/summary"};

    @TestConfiguration
    static class RelogioFixo {
        @Bean
        @Primary
        Clock relogioFixo() {
            ZoneId zona = ZoneId.of("America/Sao_Paulo");
            return Clock.fixed(HOJE.atTime(12, 0).atZone(zona).toInstant(), zona);
        }
    }

    @Autowired
    private WebTestClient client;
    @Autowired
    private JwtUtil jwtUtil;
    @Autowired
    private EntityManagerFactory entityManagerFactory;
    @Autowired
    private EntityManager em;
    @Autowired
    private TransactionTemplate tx;
    @Autowired
    private ObjectMapper json;

    private Statistics statistics;
    private Category mercado;
    private Category investimentos;
    private final Map<Integer, Conta> contas = new HashMap<>();
    /** O apelido estável de cada id gravado, para comparar respostas entre execuções. */
    private final Map<UUID, String> apelidos = new HashMap<>();
    private int carimbos;

    private record Conta(User user, String token) {
    }

    @BeforeAll
    void gravar() {
        // o extrato de 20 linhas passa dos 256 KB que o cliente guarda por padrão
        client = client.mutate().codecs(c -> c.defaultCodecs().maxInMemorySize(4 * 1024 * 1024)).build();
        statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        mercado = doSistema("Mercado", "FOOD_GROCERIES");
        investimentos = doSistema("Investimentos", "INVESTMENT");
        for (int linhas : new int[] {1, 3, 20}) {
            User user = contaCom(linhas);
            Conta conta = new Conta(user, jwtUtil.generateToken(user));
            contas.put(linhas, conta);
            // A versão da sessão fica em cache depois do primeiro pedido: a rota
            // sem banco paga essa ida, e as medidas não dependem da ordem
            buscar(conta, "/users/me/connection");
        }
    }

    // ------------------------------------------------------------------ teto

    /** O teto é o mesmo com 1 e com 20 linhas: é isso que prova que não há laço. */
    @ParameterizedTest(name = "{0}: até {1} comando(s)")
    @CsvSource({
            "/users/me, 1",
            "/users/me/stats, 4",
            "/wallet/transactions, 2",
            "/accounts, 2",
            "/accounts/balance-check, 2",
            "/transactions?month=2026-11, 2",
            "/transactions/review, 2",
            "/transactions/review/count, 2",
            "/categories, 2",
            "/analytics/monthly?month=2026-11, 7",
            "/analytics/budgets, 3",
            "/analytics/budgets/status?month=2026-11, 4",
            "/analytics/commitments, 12",
            "/analytics/income-pattern, 7",
            "/investments/summary, 5",
            "/investments/positions, 2",
            "/investments/movements, 4",
            "/family, 4",
            "/shopping/trips, 5",
            "/shopping/summary, 6"})
    void naoCresceComAsLinhas(String rota, long teto) {
        for (int linhas : new int[] {1, 20}) {
            assertThat(comandos(linhas, rota)).as("%s com %d linha(s)", rota, linhas).isLessThanOrEqualTo(teto);
        }
    }

    /**
     * A visão da casa soma UMA consulta por membro, de propósito: os filtros de
     * cada um descem na cláusula, e o que ele escondeu não sai do banco. O que
     * não pode crescer com a casa é o resto.
     */
    @ParameterizedTest(name = "{0}: até {1} comando(s), mais um por membro")
    @CsvSource({
            "/family/analytics/monthly?month=2026-11, 4",
            "/family/transactions?month=2026-11, 4"})
    void aCasaCustaUmaConsultaPorMembro(String rota, long fixos) {
        for (int linhas : new int[] {1, 20}) {
            int membros = linhas + 1;
            assertThat(comandos(linhas, rota)).as("%s com %d membros", rota, membros)
                    .isLessThanOrEqualTo(fixos + membros);
        }
    }

    @Test
    @DisplayName("O teto por categoria é somado no banco: nenhum lançamento é lido")
    void oTetoPorCategoriaNaoLeOExtrato() {
        comandos(20, "/analytics/budgets/status?month=2026-11");

        assertThat(statistics.getEntityStatistics(BankTransaction.class.getName()).getLoadCount()).isZero();
    }

    // -------------------------------------------------------------- respostas

    @ParameterizedTest
    @ValueSource(ints = {1, 3})
    @DisplayName("Cada resposta é a mesma de antes, inteira e com as casas decimais")
    void asRespostasNaoMudaram(int linhas) throws Exception {
        JsonNode gravadas;
        try (InputStream arquivo = new ClassPathResource("first-screens-answers.json").getInputStream()) {
            gravadas = json.readTree(arquivo).get(String.valueOf(linhas));
        }
        for (String rota : ROTAS) {
            assertThat(respostaEstavel(linhas, rota)).as("%s com %d linha(s)", rota, linhas)
                    .isEqualTo(gravadas.get(rota).asText());
        }
    }

    // ----------------------------------------------------------------- apoio

    private long comandos(int linhas, String rota) {
        statistics.clear();
        buscar(contas.get(linhas), rota);
        return statistics.getPrepareStatementCount();
    }

    private String buscar(Conta conta, String rota) {
        return client.get().uri("/api/v1" + rota)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + conta.token())
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody();
    }

    /** O corpo da resposta, sem o que muda a cada execução: ids e carimbos. */
    private String respostaEstavel(int linhas, String rota) throws Exception {
        String corpo = UUID_NO_TEXTO.matcher(buscar(contas.get(linhas), rota))
                .replaceAll(id -> Matcher.quoteReplacement(
                        apelidos.getOrDefault(UUID.fromString(id.group()), "id-desconhecido")));
        JsonNode arvore = json.reader()
                .with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .with(com.fasterxml.jackson.databind.node.JsonNodeFactory.withExactBigDecimals(true))
                .readTree(corpo);
        return estabilizar(arvore).toString();
    }

    private static JsonNode estabilizar(JsonNode no) {
        if (no instanceof ObjectNode objeto) {
            List<String> campos = new ArrayList<>();
            objeto.fieldNames().forEachRemaining(campos::add);
            for (String campo : campos) {
                if (CARIMBOS.contains(campo) && objeto.get(campo).isTextual()) {
                    objeto.set(campo, TextNode.valueOf("carimbo"));
                } else {
                    objeto.set(campo, estabilizar(objeto.get(campo)));
                }
            }
        } else if (no instanceof ArrayNode lista && !lista.isEmpty() && lista.get(0).isTextual()) {
            // lista de ids vem ordenada pelo id, que é sorteado: vale o conjunto
            List<JsonNode> itens = new ArrayList<>();
            lista.forEach(itens::add);
            itens.sort(Comparator.comparing(JsonNode::asText));
            lista.removeAll();
            lista.addAll(itens);
        } else if (no instanceof ArrayNode lista) {
            lista.forEach(FirstScreensCommandCeilingTest::estabilizar);
        }
        return no;
    }

    // ---------------------------------------------------------------- cenário

    /** Uma conta em que cada linha aponta para uma relação só dela. */
    private User contaCom(int linhas) {
        String prefixo = "c" + linhas + "-";
        User eu = pessoa(prefixo + "eu");
        FamilyGroup casa = gravar(prefixo + "casa", FamilyGroup.builder().name("Casa").owner(eu).build());
        membro(prefixo + "eu", casa, eu, FamilyMember.Role.OWNER, FamilyMember.ShareScope.TOTALS, Set.of(), Set.of());
        for (int i = 0; i < linhas; i++) {
            String n = prefixo + i;
            Category grupo = categoria(n + "-grupo", eu, "Grupo " + letra(i), null);
            Category filha = categoria(n + "-filha", eu, "Filha " + letra(i), grupo);
            ConnectorAccount conta = conta(n, eu, i);
            gravar(n + "-teto", CategoryBudget.builder().user(eu)
                    .categoryId(i % 2 == 0 ? grupo.getId() : filha.getId())
                    .monthlyLimit(valor(300 + i)).build());
            extrato(eu, i, n, filha, grupo, conta);
            divida(eu, i, n, conta);
            renda(eu, i, n, conta);
            gravar(n + "-ativo", Transaction.builder().user(eu).assetCode("ATV" + i).type("BUY")
                    .quantity(new BigDecimal("1.50000000")).priceAtTransaction(valor(10 + i))
                    .transactionDate(dia(2026, 10, 1).plusMinutes(i)).build());
            gravar(n + "-posicao", InvestmentPosition.builder().user(eu)
                    .source(InvestmentPosition.Source.MANUAL).institution("Corretora " + letra(i))
                    .name("Papel " + letra(i)).type(InvestmentPosition.Type.values()[i % 8])
                    .currency("BRL").investedAmount(valor(1000 + i)).currentValue(valor(1100 + 3 * i)).build());
            User outro = pessoa(n + "-morador");
            morador(casa, outro, i, n);
            compra(casa, i % 2 == 0 ? eu : outro, i % 2 == 0 ? outro : eu, i, n);
        }
        return eu;
    }

    private void extrato(User eu, int i, String n, Category filha, Category grupo, ConnectorAccount conta) {
        lancamento(n + "-gasto", eu, "Loja " + letra(i), "-" + (120 + i) + ".3700", dia(2026, 11, 3).plusMinutes(i),
                filha, conta).build(b -> b.refundedAmount(new BigDecimal(i % 3 == 0 ? "20.15" : "0")));
        lancamento(n + "-gasto-no-grupo", eu, "Posto " + letra(i), "-" + (210 + i) + ".0100",
                dia(2026, 11, 4).plusMinutes(i), grupo, conta).build(b -> { });
        lancamento(n + "-devolvido", eu, "Troca " + letra(i), "-50.0000", dia(2026, 11, 5).plusMinutes(i),
                filha, conta).build(b -> b.refundedAmount(new BigDecimal("60.00")));
        lancamento(n + "-ignorado", eu, "Repetido " + letra(i), "-75.0000", dia(2026, 11, 6).plusMinutes(i),
                filha, conta).build(b -> b.ignored(true));
        lancamento(n + "-interno", eu, "Entre contas " + letra(i), "-85.0000", dia(2026, 11, 6).plusMinutes(100 + i),
                filha, conta).build(b -> b.internalTransfer(true));
        lancamento(n + "-estornado", eu, "Estornado " + letra(i), "-95.0000", dia(2026, 11, 6).plusMinutes(200 + i),
                filha, conta).build(b -> b.refunded(true));
        lancamento(n + "-entrada", eu, "Venda " + letra(i), "33.3300", dia(2026, 11, 7).plusMinutes(i),
                filha, conta).build(b -> { });
        lancamento(n + "-sem-categoria", eu, "Avulso " + letra(i), "-12.3400", dia(2026, 11, 8).plusMinutes(i),
                null, null).build(b -> { });
        lancamento(n + "-mercado", eu, "Feira " + letra(i), "-" + (90 + i) + ".5000",
                dia(2026, 9 + i % 2, 5).plusMinutes(i), mercado, conta).build(b -> { });
        lancamento(n + "-aplicacao", eu, "Aplicacao CDB " + letra(i), "-" + (500 + i) + ".0000",
                dia(2026, 10, 9).plusMinutes(i), investimentos, conta).build(b -> { });
        // No mês também: empatadas em zero sairiam na ordem do id, que é sorteado a cada execução
        lancamento(n + "-mercado-do-mes", eu, "Feira " + letra(i), "-" + (81 + i) + ".4000",
                dia(2026, 11, 7).plusMinutes(100 + i), mercado, conta).build(b -> { });
        lancamento(n + "-aplicacao-do-mes", eu, "Aplicacao CDB " + letra(i), "-" + (150 + i) + ".6000",
                dia(2026, 11, 10).plusMinutes(100 + i), investimentos, conta).build(b -> { });
        lancamento(n + "-parcela", eu, "Magazine " + letra(i) + " - Parcela 2/6", "-" + (60 + i) + ".9900",
                dia(2026, 10, 10).plusMinutes(i), null, conta).build(b -> { });
    }

    /** Financiamento mensal com três cobranças, uma delas estornada. */
    private void divida(User eu, int i, String n, ConnectorAccount conta) {
        RecurringSeries serie = gravar(n + "-divida", serie(eu, "financiamento veiculo " + letra(i),
                RecurringSeries.Flow.EXPENSE, (short) 20, valor(800 + i)));
        for (int mes = 8; mes <= 10; mes++) {
            boolean estornada = mes == 8;
            vincular(serie, lancamento(n + "-divida-" + mes, eu, "Financiamento veiculo " + letra(i),
                    "-" + (800 + i) + ".5000", dia(2026, mes, 20).plusMinutes(i), null, conta)
                    .build(b -> b.refunded(estornada)));
        }
    }

    /** Fonte confirmada SEM valor: a renda sai do que o extrato mediu. */
    private void renda(User eu, int i, String n, ConnectorAccount conta) {
        RecurringSeries serie = gravar(n + "-renda", serie(eu, "salario " + letra(i),
                RecurringSeries.Flow.INCOME, (short) 5, valor(3000 + i)));
        for (int mes = 7; mes <= 10; mes++) {
            vincular(serie, lancamento(n + "-renda-" + mes, eu, "Salario " + letra(i),
                    (3000 + i + mes) + ".2500", dia(2026, mes, 5 + i % 4).plusMinutes(i), null, conta)
                    .build(b -> { }));
        }
        gravar(n + "-fonte", IncomeSource.builder().user(eu).kind(IncomeSource.Kind.SALARY)
                .name("Fonte " + letra(i)).confirmed(true).active(true).seriesId(serie.getId()).build());
    }

    private void morador(FamilyGroup casa, User outro, int i, String n) {
        Category visivel = categoria(n + "-morador-visivel", outro, "Visivel " + letra(i), null);
        Category doVisivel = categoria(n + "-morador-do-visivel", outro, "Do visivel " + letra(i), visivel);
        Category oculta = categoria(n + "-morador-oculta", outro, "Oculta " + letra(i), null);
        Category daOculta = categoria(n + "-morador-da-oculta", outro, "Da oculta " + letra(i), oculta);
        ConnectorAccount aberta = conta(n + "-morador-aberta", outro, i);
        ConnectorAccount outraAberta = conta(n + "-morador-outra", outro, i);
        ConnectorAccount fechada = conta(n + "-morador-fechada", outro, i);
        membro(n + "-morador", casa, outro, FamilyMember.Role.MEMBER,
                i % 3 == 1 ? FamilyMember.ShareScope.TOTALS : FamilyMember.ShareScope.TRANSACTIONS,
                Set.of(oculta.getId(), mercado.getId()), Set.of(aberta.getId(), outraAberta.getId()));
        lancamento(n + "-morador-1", outro, "Padaria " + letra(i), "-" + (40 + i) + ".1200",
                dia(2026, 11, 9).plusMinutes(i), doVisivel, aberta).build(b -> { });
        lancamento(n + "-morador-2", outro, "Segredo " + letra(i), "-" + (400 + i) + ".0000",
                dia(2026, 11, 9).plusMinutes(100 + i), daOculta, aberta).build(b -> { });
        lancamento(n + "-morador-3", outro, "Outra conta " + letra(i), "-" + (500 + i) + ".0000",
                dia(2026, 11, 9).plusMinutes(200 + i), visivel, fechada).build(b -> { });
        lancamento(n + "-morador-4", outro, "Entrada " + letra(i), (70 + i) + ".0500",
                dia(2026, 11, 9).plusMinutes(300 + i), visivel, outraAberta).build(b -> { });
    }

    /** Metade com o total da nota, metade só com a soma do corredor. */
    private void compra(FamilyGroup casa, User dono, User ajudante, int i, String n) {
        // O resumo do mercado usa o mês do relógio do servidor, e não o do teste
        OffsetDateTime esteMes = YearMonth.now(ZoneOffset.UTC).atDay(1).atStartOfDay().atOffset(ZoneOffset.UTC);
        ShoppingTrip viagem = gravar(n + "-compra", ShoppingTrip.builder().userId(dono.getId())
                .familyGroupId(casa.getId()).clientId(n).storeName("Mercado " + letra(i))
                .status(ShoppingTrip.Status.CLOSED).startedAt(dia(2026, 11, 2).plusMinutes(i))
                .closedAt(esteMes.plusMinutes(i))
                .receiptTotal(i % 2 == 1 ? valor(77 + i) : null).build());
        item(viagem, n + "-pesado", "0.755", "12.3456", dono, true, false);
        item(viagem, n + "-contado", "3.000", (5 + i) + ".9900", ajudante, true, false);
        item(viagem, n + "-deixado", "1.000", "99.0000", ajudante, false, false);
        item(viagem, n + "-removido", "1.000", "88.0000", dono, true, true);
        item(viagem, n + "-sem-preco", "2.000", null, dono, true, false);
    }

    private void item(ShoppingTrip viagem, String clientId, String quantidade, String preco, User quem,
                      boolean pego, boolean removido) {
        gravar(clientId, ShoppingItem.builder().tripId(viagem.getId()).clientId(clientId).name(clientId)
                .normalizedName(clientId).quantity(new BigDecimal(quantidade))
                .unitPrice(preco == null ? null : new BigDecimal(preco)).checked(pego).deleted(removido)
                .addedBy(quem.getId()).clientUpdatedAt(dia(2026, 11, 2)).build());
    }

    // --------------------------------------------------------------- gravação

    private <T> T gravar(String apelido, T entidade) {
        tx.executeWithoutResult(s -> em.persist(entidade));
        UUID id = (UUID) entityManagerFactory.getPersistenceUnitUtil().getIdentifier(entidade);
        apelidos.put(id, apelido);
        if (entidade instanceof ShoppingItem) carimbar("shopping_items", "created_at", id);
        if (entidade instanceof FamilyMember) carimbar("family_members", "joined_at", id);
        if (entidade instanceof Transaction) carimbar("transactions", "transaction_date", id);
        return entidade;
    }

    /**
     * Um instante só desta linha, na ordem em que foi gravada. A entidade põe o
     * carimbo do relógio do servidor, e num relógio grosso duas linhas empatam:
     * a resposta gravada não pode depender disso.
     */
    private void carimbar(String tabela, String coluna, UUID id) {
        OffsetDateTime instante = dia(2026, 1, 2).plusSeconds(++carimbos);
        tx.executeWithoutResult(s -> em.createNativeQuery(
                        "update " + tabela + " set " + coluna + " = :instante where id = :id")
                .setParameter("instante", instante).setParameter("id", id).executeUpdate());
    }

    private User pessoa(String apelido) {
        return gravar(apelido + "-pessoa", User.builder().name("Pessoa " + apelido)
                .email(apelido + "@economize.test").password("x").createdAt(dia(2026, 1, 1)).build());
    }

    private void membro(String apelido, FamilyGroup casa, User user, FamilyMember.Role papel,
                        FamilyMember.ShareScope escopo, Set<UUID> ocultas, Set<UUID> abertas) {
        gravar(apelido + "-membro", FamilyMember.builder().group(casa).user(user).role(papel).shareScope(escopo)
                .hiddenCategoryIds(new java.util.HashSet<>(ocultas))
                .sharedAccountIds(new java.util.HashSet<>(abertas)).build());
    }

    private Category doSistema(String nome, String chave) {
        return gravar("sistema-" + chave, Category.builder().name(nome).slug(chave.toLowerCase())
                .systemKey(chave).flow(Category.Flow.EXPENSE).build());
    }

    private Category categoria(String apelido, User dono, String nome, Category pai) {
        return gravar(apelido, Category.builder().user(dono).name(nome).slug(apelido).parent(pai)
                .flow(Category.Flow.EXPENSE).build());
    }

    private ConnectorAccount conta(String apelido, User dono, int i) {
        return gravar(apelido + "-conta", ConnectorAccount.builder().user(dono).providerAccountId(apelido)
                .name("Conta " + letra(i)).institution("Banco " + letra(i))
                .type(ConnectorAccount.AccountType.BANK).reportedBalance(valor(1000 + i))
                .reportedBalanceAt(dia(2026, 11, 1)).build());
    }

    private RecurringSeries serie(User dono, String nome, RecurringSeries.Flow fluxo, short diaDoMes,
                                  BigDecimal esperado) {
        return RecurringSeries.builder().user(dono).merchantKey(nome).displayName(nome).flow(fluxo)
                .cadence(RecurringSeries.Cadence.MONTHLY).anchorDay(diaDoMes)
                .amountType(RecurringSeries.AmountType.FIXED).expectedAmount(esperado).occurrences(3)
                .active(true).dismissed(false).source(RecurringSeries.Source.DETECTED).build();
    }

    private void vincular(RecurringSeries serie, BankTransaction linha) {
        gravar(linha.getTransactionId() + "-vinculo", RecurringSeriesLink.builder().seriesId(serie.getId())
                .bankTransactionId(linha.getId()).build());
    }

    private interface Linha {
        BankTransaction build(java.util.function.Consumer<BankTransaction.BankTransactionBuilder> ajuste);
    }

    private Linha lancamento(String apelido, User dono, String descricao, String quanto, OffsetDateTime quando,
                             Category categoria, ConnectorAccount conta) {
        return ajuste -> {
            BankTransaction.BankTransactionBuilder linha = BankTransaction.builder().user(dono)
                    .transactionId(apelido).type(quanto.startsWith("-") ? "DEBIT" : "CREDIT")
                    .amount(new BigDecimal(quanto)).description(descricao)
                    .normalizedDescription(descricao.toLowerCase()).date(quando)
                    .reviewStatus(BankTransaction.ReviewStatus.SUGGESTED)
                    .categoryId(categoria == null ? null : categoria.getId())
                    .accountId(conta == null ? null : conta.getId());
            ajuste.accept(linha);
            return gravar(apelido, linha.build());
        };
    }

    private static OffsetDateTime dia(int ano, int mes, int dia) {
        return LocalDate.of(ano, mes, dia).atTime(12, 0).atOffset(ZoneOffset.UTC);
    }

    private static BigDecimal valor(int inteiro) {
        return new BigDecimal(inteiro + ".2500");
    }

    /** Letra, e não número: dígito na descrição seria lido como parcela ou código. */
    private static String letra(int i) {
        return String.valueOf((char) ('a' + i)).repeat(4);
    }
}
