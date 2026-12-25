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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.data.domain.PageRequest;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A ordem das listas quando a primeira chave empata.
 *
 * <p>O extrato importado traz várias linhas no mesmo instante, e o relógio do
 * servidor pode dar o mesmo carimbo a duas gravações. Sem uma segunda chave o
 * banco devolve as empatadas na ordem que quiser, e a lista muda de lugar entre
 * duas aberturas. Aqui todas as linhas empatam de propósito, e o que se cobra é
 * a segunda chave: o id, ou a chave do índice único onde há uma.
 */
@DataJpaTest
@DisplayName("Ordem estável das listas quando a primeira chave empata")
class StableListOrderTest {

    /** Com oito ids sorteados, acertar a ordem por sorte é 1 em 40 mil. */
    private static final int LINHAS = 8;
    private static final OffsetDateTime INSTANTE = OffsetDateTime.of(2026, 7, 10, 12, 0, 0, 0, ZoneOffset.UTC);
    private static final OffsetDateTime INICIO = INSTANTE.minusDays(1);
    private static final OffsetDateTime FIM = INSTANTE.plusDays(1);

    @Autowired
    private BankTransactionRepository transactions;
    @Autowired
    private CategoryRepository categories;
    @Autowired
    private CategoryBudgetRepository budgets;
    @Autowired
    private ConnectorAccountRepository accounts;
    @Autowired
    private FamilyMemberRepository members;
    @Autowired
    private IncomeSourceRepository incomeSources;
    @Autowired
    private InvestmentPositionRepository positions;
    @Autowired
    private RecurringSeriesRepository series;
    @Autowired
    private RecurringSeriesLinkRepository links;
    @Autowired
    private ShoppingItemRepository items;
    @Autowired
    private ShoppingTripRepository trips;
    @Autowired
    private TransactionRepository operations;
    @Autowired
    private TestEntityManager em;

    private User dono;

    @BeforeEach
    void setUp() {
        dono = pessoa("dono");
    }

    @Test
    @DisplayName("Extrato: linhas do mesmo instante saem por id em toda listagem")
    void extrato() {
        UUID conta = UUID.randomUUID();
        UUID envio = UUID.randomUUID();
        List<UUID> esperado = porId(varias(i -> linha(i, conta, envio)), BankTransaction::getId);
        UUID eu = dono.getId();

        assertThat(ids(transactions.findAllByUserIdOrderByDateDesc(eu))).isEqualTo(esperado);
        assertThat(ids(transactions.findAllByUserIdAndDateGreaterThanEqualAndDateLessThanOrderByDateDesc(
                eu, INICIO, FIM))).isEqualTo(esperado);
        assertThat(ids(transactions.findAllByUserIdAndUploadIdOrderByDateDesc(eu, envio))).isEqualTo(esperado);
        assertThat(ids(transactions.findAllByUserIdAndUploadIdInOrderByDateDesc(eu, Set.of(envio))))
                .isEqualTo(esperado);
        assertThat(ids(transactions
                .findAllByUserIdAndAccountIdAndDateGreaterThanEqualAndDateLessThanOrderByDateDesc(
                        eu, conta, INICIO, FIM))).isEqualTo(esperado);
        assertThat(ids(transactions.findAllByUserIdAndReviewStatusInOrderByDateDesc(
                eu, Set.of(BankTransaction.ReviewStatus.SUGGESTED)))).isEqualTo(esperado);
        assertThat(ids(transactions.findCountedExpenses(eu))).isEqualTo(esperado);
        assertThat(ids(transactions.findCountedExpensesFrom(eu, INICIO, FIM, BigDecimal.ONE))).isEqualTo(esperado);
        assertThat(ids(transactions.findSharedInWindow(eu, INICIO, FIM, Set.of(), Set.of(), true)))
                .isEqualTo(esperado);
        assertThat(transactions.findStatementLines(eu, INICIO, FIM))
                .extracting(BankTransactionRepository.StatementLine::getId).isEqualTo(esperado);
    }

    @Test
    @DisplayName("Lançamentos vinculados: do mais recente para o mais antigo, e por id no mesmo instante")
    void vinculados() {
        RecurringSeries serie = em.persist(serie("financiamento", RecurringSeries.Flow.EXPENSE));
        BankTransaction antiga = linha(100, null, null);
        antiga.setDate(INICIO);
        List<UUID> esperado = new java.util.ArrayList<>(
                porId(varias(i -> linha(i, null, null)), BankTransaction::getId));
        vincular(serie, antiga);
        esperado.forEach(id -> vincular(serie, em.find(BankTransaction.class, id)));
        esperado.add(antiga.getId());
        em.flush();

        assertThat(links.findLinkedTransactions(dono.getId(), Set.of(serie.getId())))
                .extracting(link -> link.getTransaction().getId()).isEqualTo(esperado);
    }

    @Test
    @DisplayName("Itens da compra anotados no mesmo instante saem por id")
    void itensDaCompra() {
        ShoppingTrip viagem = viagem(0);
        List<UUID> esperado = porId(varias(i -> em.persist(ShoppingItem.builder().tripId(viagem.getId())
                .clientId("item-" + i).name("Arroz").normalizedName("arroz").quantity(BigDecimal.ONE)
                .unitPrice(BigDecimal.TEN).addedBy(dono.getId()).clientUpdatedAt(INSTANTE).build())),
                ShoppingItem::getId);
        empatar("shopping_items", "created_at");
        empatar("shopping_items", "updated_at");

        assertThat(items.findAllByTripIdOrderByCreatedAtAsc(viagem.getId()))
                .extracting(ShoppingItem::getId).isEqualTo(esperado);
        assertThat(items.findAllByTripIdInOrderByCreatedAtAsc(Set.of(viagem.getId())))
                .extracting(ShoppingItem::getId).isEqualTo(esperado);
        assertThat(items.findPriceHistory(dono.getId(), ShoppingTripRepository.NO_GROUP, "arroz", true, "",
                PageRequest.of(0, LINHAS))).extracting(preco -> preco.getItem().getId()).isEqualTo(esperado);
    }

    @Test
    @DisplayName("Compras do mesmo instante saem por id, abertas ou encerradas")
    void compras() {
        List<UUID> esperado = porId(varias(this::viagem), ShoppingTrip::getId);
        empatar("shopping_trips", "created_at");
        Set<ShoppingTrip.Status> encerradas = Set.of(ShoppingTrip.Status.CLOSED);
        UUID semCasa = ShoppingTripRepository.NO_GROUP;

        assertThat(trips.findVisible(dono.getId(), semCasa, encerradas, PageRequest.of(0, LINHAS)))
                .extracting(ShoppingTrip::getId).isEqualTo(esperado);
        assertThat(trips.findVisibleClosed(dono.getId(), semCasa, encerradas, PageRequest.of(0, LINHAS)))
                .extracting(ShoppingTrip::getId).isEqualTo(esperado);
        assertThat(trips.findVisibleClosedInWindow(dono.getId(), semCasa, encerradas, INICIO, FIM))
                .extracting(ShoppingTrip::getId).isEqualTo(esperado);
    }

    @Test
    @DisplayName("Moradores que entraram no mesmo instante saem por id")
    void moradores() {
        FamilyGroup casa = em.persist(FamilyGroup.builder().name("Casa").owner(dono).build());
        List<UUID> esperado = porId(varias(i -> em.persist(FamilyMember.builder().group(casa)
                .user(pessoa("morador-" + i)).role(FamilyMember.Role.MEMBER)
                .shareScope(FamilyMember.ShareScope.TOTALS).build())), FamilyMember::getId);
        empatar("family_members", "joined_at");

        assertThat(members.findAllByGroupIdOrderByJoinedAtAsc(casa.getId()))
                .extracting(FamilyMember::getId).isEqualTo(esperado);
    }

    @Test
    @DisplayName("Fontes de renda ativas saem por tipo e nome, como na tela de renda")
    void fontesDeRenda() {
        for (String nome : List.of("Delta", "Alfa", "Echo", "Bravo", "Charlie")) {
            em.persist(IncomeSource.builder().user(dono).kind(IncomeSource.Kind.SALARY).name(nome)
                    .confirmed(true).active(true).build());
        }
        em.persist(IncomeSource.builder().user(dono).kind(IncomeSource.Kind.ADVANCE).name("Zulu")
                .confirmed(true).active(true).build());
        em.flush();

        assertThat(incomeSources.findAllByUserIdAndActiveTrue(dono.getId())).extracting(IncomeSource::getName)
                .containsExactly("Zulu", "Alfa", "Bravo", "Charlie", "Delta", "Echo");
    }

    @Test
    @DisplayName("Séries saem pela chave do estabelecimento e pelo fluxo")
    void series() {
        for (String chave : List.of("delta", "alfa", "echo", "bravo", "charlie")) {
            em.persist(serie(chave, RecurringSeries.Flow.INCOME));
        }
        em.persist(serie("alfa", RecurringSeries.Flow.EXPENSE));
        em.flush();

        assertThat(series.findAllByUserId(dono.getId()))
                .extracting(s -> s.getMerchantKey() + " " + s.getFlow())
                .containsExactly("alfa EXPENSE", "alfa INCOME", "bravo INCOME", "charlie INCOME",
                        "delta INCOME", "echo INCOME");
    }

    @Test
    @DisplayName("Tetos saem pela categoria, a chave única de cada um")
    void tetos() {
        List<UUID> esperado = porId(varias(i -> em.persist(CategoryBudget.builder().user(dono)
                .categoryId(UUID.randomUUID()).monthlyLimit(BigDecimal.TEN).build())), CategoryBudget::getCategoryId);

        assertThat(budgets.findAllByUserId(dono.getId()))
                .extracting(CategoryBudget::getCategoryId).isEqualTo(esperado);
    }

    @Test
    @DisplayName("Categorias, contas, posições e operações empatadas saem por id")
    void cadastros() {
        List<UUID> categorias = porId(varias(i -> em.persist(Category.builder().user(dono).name("Casa")
                .slug("casa-" + i).flow(Category.Flow.EXPENSE).build())), Category::getId);
        List<UUID> contas = porId(varias(i -> em.persist(ConnectorAccount.builder().user(dono)
                .providerAccountId("conta-" + i).name("Conta corrente")
                .type(ConnectorAccount.AccountType.BANK).build())), ConnectorAccount::getId);
        List<UUID> papeis = porId(varias(i -> em.persist(InvestmentPosition.builder().user(dono)
                .source(InvestmentPosition.Source.MANUAL).name("CDB").type(InvestmentPosition.Type.values()[0])
                .currency("BRL").currentValue(BigDecimal.TEN).build())), InvestmentPosition::getId);
        List<UUID> operacoes = porId(varias(i -> em.persist(Transaction.builder().user(dono).assetCode("ATV" + i)
                .type("BUY").quantity(BigDecimal.ONE).priceAtTransaction(BigDecimal.TEN)
                .build())), Transaction::getId);
        empatar("transactions", "transaction_date");

        assertThat(categories.findVisibleTo(dono.getId())).extracting(Category::getId).isEqualTo(categorias);
        assertThat(accounts.findAllByUserIdOrderByNameAsc(dono.getId()))
                .extracting(ConnectorAccount::getId).isEqualTo(contas);
        assertThat(positions.findAllByUserIdOrderByNameAsc(dono.getId()))
                .extracting(InvestmentPosition::getId).isEqualTo(papeis);
        assertThat(operations.findAllByUserIdOrderByTransactionDateDesc(dono.getId()))
                .extracting(Transaction::getId).isEqualTo(operacoes);
    }

    // ----------------------------------------------------------------- apoio

    private <T> List<T> varias(IntFunction<T> gravar) {
        List<T> gravadas = IntStream.range(0, LINHAS).mapToObj(gravar).toList();
        em.flush();
        return gravadas;
    }

    /** Como o banco ordena UUID: byte a byte, igual ao texto. O compareTo do Java tem sinal. */
    private static <T> List<UUID> porId(List<T> linhas, Function<T, UUID> id) {
        return linhas.stream().map(id).sorted(Comparator.comparing(UUID::toString)).toList();
    }

    private static List<UUID> ids(List<BankTransaction> linhas) {
        return linhas.stream().map(BankTransaction::getId).toList();
    }

    /** O carimbo é posto pela entidade ao gravar: só o SQL direto consegue empatá-lo. */
    private void empatar(String tabela, String coluna) {
        em.getEntityManager().createNativeQuery("update " + tabela + " set " + coluna + " = :instante")
                .setParameter("instante", INSTANTE).executeUpdate();
    }

    private User pessoa(String nome) {
        return em.persist(User.builder().name(nome).email(nome + "@economize.test").password("x")
                .createdAt(INSTANTE).build());
    }

    private BankTransaction linha(int i, UUID conta, UUID envio) {
        return em.persist(BankTransaction.builder().user(dono).transactionId("ext-" + i).type("DEBIT")
                .amount(new BigDecimal("-10.00")).description("Lancamento").date(INSTANTE).accountId(conta)
                .uploadId(envio).reviewStatus(BankTransaction.ReviewStatus.SUGGESTED).build());
    }

    private ShoppingTrip viagem(int i) {
        return em.persist(ShoppingTrip.builder().userId(dono.getId()).clientId("viagem-" + i)
                .status(ShoppingTrip.Status.CLOSED).startedAt(INSTANTE).closedAt(INSTANTE).build());
    }

    private RecurringSeries serie(String chave, RecurringSeries.Flow fluxo) {
        return RecurringSeries.builder().user(dono).merchantKey(chave).flow(fluxo)
                .cadence(RecurringSeries.Cadence.MONTHLY).amountType(RecurringSeries.AmountType.FIXED)
                .expectedAmount(BigDecimal.TEN).occurrences(3).active(true).dismissed(false)
                .source(RecurringSeries.Source.DETECTED).build();
    }

    private void vincular(RecurringSeries serie, BankTransaction linha) {
        em.persist(RecurringSeriesLink.builder().seriesId(serie.getId()).bankTransactionId(linha.getId()).build());
    }
}
