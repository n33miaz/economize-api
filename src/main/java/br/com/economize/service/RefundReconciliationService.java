package br.com.economize.service;

import br.com.economize.exception.ResourceNotFoundException;
import br.com.economize.model.BankTransaction;
import br.com.economize.model.User;
import br.com.economize.repository.BankTransactionRepository;
import br.com.economize.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.temporal.ChronoUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * A compra que foi estornada para de contar — sem sumir do extrato.
 *
 * <p><b>O defeito que isto resolve.</b> Quem gastou R$ 4,00 e recebeu R$ 4,00
 * de volta não gastou nada. Hoje o app conta os dois: R$ 4,00 de despesa e
 * R$ 4,00 de receita. Os dois totais ficam inflados na mesma medida, o saldo
 * fecha (por isso ninguém percebe), e a análise de gastos mente. É a
 * reclamação nº 2 do concorrente, medida nas avaliações dele — e nós tínhamos
 * o mesmo buraco.
 *
 * <p><b>A regra veio dos extratos reais</b>, lidos em 09/09/2026. O extrato do
 * Inter de 12/08/2024 a 11/08/2026 tem <b>nove</b> lançamentos com histórico
 * "Estorno":
 *
 * <table><caption>Os nove</caption>
 *   <tr><td>06/04/2026</td><td>+1,20</td><td>casa com Aplicação −1,20 do mesmo dia</td></tr>
 *   <tr><td>06/04/2026</td><td>+4,00</td><td>casa com Aplicação −4,00 do mesmo dia</td></tr>
 *   <tr><td>02/04/2026</td><td>+318,23</td><td>casa com Aplicação −318,23 do mesmo dia</td></tr>
 *   <tr><td>02/04/2026</td><td>+238,19</td><td>casa com Aplicação −238,19 do mesmo dia</td></tr>
 *   <tr><td>08/12/2025</td><td>+1,20</td><td>casa com Aplicação −1,20 do mesmo dia</td></tr>
 *   <tr><td>01/09/2025</td><td>+4,00</td><td>casa com Compra no débito −4,00 do mesmo dia</td></tr>
 *   <tr><td>30/06/2025</td><td>+4,00</td><td>casa com Compra no débito −4,00 do mesmo dia</td></tr>
 *   <tr><td>08/04/2025</td><td>+3,50</td><td>casa com Compra no débito −3,50 do mesmo dia</td></tr>
 *   <tr><td>22/04/2026</td><td>+539,70</td><td><b>não casa com nada</b></td></tr>
 * </table>
 *
 * <p><b>O nono é a razão de a varredura ser conservadora.</b> Em 22/04/2026 o
 * saldo do dia fechou em −539,70 e o banco lançou um "Estorno" de exatamente
 * R$ 539,70 zerando a conta: é correção de saldo negativo, não devolução de
 * compra. Não há uma compra de 539,70 para parear, e inventar um par ali
 * apagaria uma receita real. <b>Sem par exato, não marca.</b>
 *
 * <p><b>Marca, não apaga</b> — mesma decisão da V26 e da V28. As duas linhas
 * existem no extrato de verdade e o saldo fecha com elas; o que muda é só a
 * soma.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RefundReconciliationService {

    /**
     * Janela do pareamento, em dias de calendário.
     *
     * <p>Os oito pares medidos são todos do MESMO dia, e mesmo assim a janela é
     * de três: o estorno de compra no cartão costuma cair um ou dois dias
     * depois da compra, e a amostra do dono é pequena demais para transformar
     * "todos no mesmo dia" em regra. Três é curto o bastante para não varrer um
     * mês inteiro atrás de coincidência de valor.
     */
    static final long JANELA_DIAS = 3;

    /**
     * Janela quando o estorno NOMEIA a compra (EC-236).
     *
     * <p>Quarenta e cinco dias, contra os três do pareamento por valor, e a
     * diferença é o quanto o nome vale como prova. O Nubank escreve
     * {@code Estorno de "Mercadolivre*Homenow" (Mercado Livre)}: a compra está
     * dita na própria linha, e não há coincidência a temer. Quarenta e cinco
     * porque a compra costuma estar na fatura ANTERIOR — foi o caso dos quatro
     * estornos da fatura de setembro do dono, em que só um tinha a compra no
     * mesmo arquivo.
     */
    static final long JANELA_NOMEADA_DIAS = 45;

    /** Casas da coluna de valor: a fração abatida é arredondada uma vez, para elas. */
    private static final int CASAS_DO_VALOR = 4;

    /**
     * O nome da compra dentro da descrição do estorno.
     *
     * <p>Aceita aspas retas e curvas: o mesmo banco escreve as duas conforme o
     * canal (app, OFX, fatura em PDF). Exige pelo menos quatro caracteres —
     * um nome de duas letras entre aspas casaria com meio extrato.
     */
    private static final Pattern NOME_DA_COMPRA =
            Pattern.compile("[\"\u201c\u201d']([^\"\u201c\u201d']{4,})[\"\u201c\u201d']");

    /**
     * O que marca um crédito como estorno na descrição.
     *
     * <p>Só o crédito precisa se anunciar — a compra do outro lado é uma compra
     * comum, e é justamente por isso que o pareamento existe. "Estorno" é o
     * termo do Inter; os outros vêm dos formatos que já lemos e do vocabulário
     * de cartão.
     */
    private static final List<String> MARCAS_DE_ESTORNO = List.of(
            "estorno", "estornado", "devolucao", "devolvido", "reembolso",
            "cancelamento", "chargeback", "refund");

    private final BankTransactionRepository bankTransactionRepository;
    private final UserRepository userRepository;

    /**
     * Acha os pares e marca os dois lados.
     *
     * @param dryRun true = só relata. É como o dono olha antes de qualquer
     *               marca, porque o critério é heurístico e a conta é dele.
     */
    @Transactional
    public Outcome sweep(String email, boolean dryRun) {
        User user = userRepository.findByEmail(email)
                .orElseThrow(() -> new ResourceNotFoundException("Usuário não encontrado"));
        List<BankTransaction> todas = bankTransactionRepository
                .findAllByUserIdOrderByDateDesc(user.getId());

        // Agrupa por valor ABSOLUTO: as duas pernas de um estorno têm o mesmo
        // valor e sinais opostos. stripTrailingZeros pelo mesmo motivo da
        // varredura de duplicatas — 4.0000 e 4.00 são o mesmo dinheiro e
        // chaves diferentes num BigDecimal. É só o índice da última passada:
        // quem diz se um crédito devolve uma compra é sempre o compara()
        Map<BigDecimal, List<BankTransaction>> porValor = new LinkedHashMap<>();
        for (BankTransaction tx : todas) {
            // Linha que ja saiu das somas nao precisa de um segundo motivo para
            // sair, e pare-la so inflaria o relatorio de estornos com pares que
            // nao mudam numero nenhum. O estorno de aplicacao do dono e o caso:
            // as duas pernas ja sao movimento conta <-> investimento (EC-214)
            if (foraDaVarredura(tx) && !aguardaCompra(tx)) continue;
            porValor.computeIfAbsent(tx.getAmount().abs().stripTrailingZeros(),
                    k -> new ArrayList<>()).add(tx);
        }

        List<Pair> pares = new ArrayList<>();
        List<Partial> parciais = new ArrayList<>();
        // Quanto cada compra já recebeu de abate NESTA passada. Os abates só
        // vão ao banco no fim, então sem esta conta dois créditos da mesma
        // passada enxergariam, os dois, a compra inteira
        Map<UUID, BigDecimal> abatidoAgora = new HashMap<>();

        // Os créditos já ligados a cada compra, por varreduras anteriores ou
        // por esta: é deles que sai quanto do valor ORIGINAL dela já voltou
        Map<UUID, List<BankTransaction>> devolucoes = new HashMap<>();
        for (BankTransaction tx : todas) {
            if (tx.getRefundOfId() == null) continue;
            devolucoes.computeIfAbsent(tx.getRefundOfId(), k -> new ArrayList<>()).add(tx);
        }

        // EC-236: primeiro os que NOMEIAM a compra. Vêm antes porque o nome é
        // prova mais forte que a coincidência de valor — deixá-los para o
        // pareamento por valor arriscaria casar o crédito com outra compra do
        // mesmo preço que por acaso esteja mais perto no tempo.
        //
        // Entre eles, primeiro os de valor original IGUAL ao da compra citada:
        // esses dizem QUAL compra voltou. Os créditos vêm do mais novo para o
        // mais velho, e um parcial mais novo tomaria a compra de um exato
        Set<UUID> consumidos = new HashSet<>();
        for (boolean soExatas : new boolean[]{true, false}) {
            for (BankTransaction credito : todas) {
                if (credito.getAmount().signum() <= 0 || consumidos.contains(credito.getId())) continue;
                if (soExatas && !temOriginal(credito)) continue;
                if (foraDaVarredura(credito) && !aguardaCompra(credito)) continue;
                String nome = nomeDaCompraCitada(credito.getDescription());
                if (nome == null) continue;

                Citada citada = compraCitada(credito, nome, todas, consumidos, abatidoAgora);
                if (citada == null || (soExatas && !citada.exata())) continue;
                Comparacao comparacao = citada.comparacao();
                // Crédito MAIOR que a compra citada: não é o estorno dela.
                // Marcar aqui somaria errado nas duas pontas
                if (comparacao.relacao() == Relacao.OUTRA_COMPRA) continue;

                BankTransaction compra = citada.compra();
                if (comparacao.relacao() == Relacao.INTEIRO && intacta(compra, abatidoAgora)) {
                    consumidos.add(compra.getId());
                    consumidos.add(credito.getId());
                    pares.add(parInteiro(user, compra, credito));
                    continue;
                }

                // PARCIAL — devolveram parte. Até 17/09/2026 era só reportado:
                // marcar o crédito sozinho tiraria os R$ 18,50 da receita e
                // deixaria a compra inteira na despesa. O dono decidiu o
                // tratamento — "abater a compra" — e a V40 deu à compra o lugar
                // para guardar o quanto voltou. Então: o crédito sai das somas
                // (marca + vínculo, como num par inteiro) e a compra fica,
                // valendo o líquido. A categoria passa a mostrar 586,41 e não
                // 604,91 com uma transferência de 18,50 solta ao lado.
                //
                // TETO: o que se abate é no máximo o que RESTA da compra, e não
                // o crédito inteiro. Comparar com o valor bruto deixava uma
                // compra de 100 com dois créditos de 60 ficar com 120
                // estornados. O segundo crédito abate 40. Os 20 que sobram não
                // viram receita (o crédito sai das somas, marcado e ligado à
                // compra, como todo estorno) e não somem: vão no relatório
                // (excessAmount), no log, e continuam deriváveis do banco —
                // a soma dos créditos ligados à compra menos o valor dela.
                // Ligado, e não solto: crédito marcado sem vínculo é o que a
                // varredura trata como "ainda procurando a compra", e ele
                // voltaria a ser pareado e relatado a cada passada.
                List<BankTransaction> ligados =
                        devolucoes.computeIfAbsent(compra.getId(), k -> new ArrayList<>());
                BigDecimal resta = restante(compra, abatidoAgora);
                BigDecimal parte = parteDevolvida(credito, compra, ligados, resta);
                BigDecimal abate = parte.min(resta);
                BigDecimal excedente = excedenteDoCredito(credito, parte, abate);
                if (excedente.signum() > 0) {
                    log.warn("Estorno maior que o que restava da compra: crédito {} de {}, "
                                    + "abatido {}, excedente {} fora das somas, compra {}, user={}",
                            credito.getId(), credito.getAmount(), abate, excedente,
                            compra.getId(), user.getId());
                }
                relataCotacao(user, compra, credito, abate, excedente);
                parciais.add(new Partial(compra.getId(), credito.getId(),
                        abate, compra.getAmount().abs(),
                        compra.getDescription(), credito.getDescription(), excedente));
                consumidos.add(credito.getId());
                abatidoAgora.merge(compra.getId(), abate, BigDecimal::add);
                ligados.add(credito);
            }
        }

        // Depois, os que não nomeiam mas têm o mesmo valor na moeda da compra:
        // os convertidos podem diferir, e o agrupamento abaixo não os juntaria
        for (BankTransaction credito : todas) {
            if (credito.getAmount().signum() <= 0 || !temOriginal(credito)) continue;
            if (foraDaVarredura(credito) && !aguardaCompra(credito)) continue;
            if (consumidos.contains(credito.getId()) || !pareceEstorno(credito)) continue;
            for (BankTransaction candidata : todas) {
                if (foraDaVarredura(candidata) || candidata.getAmount().signum() >= 0) continue;
                if (consumidos.contains(candidata.getId())) continue;
                if (!compara(credito, candidata).exata()
                        || !cabeNoParPorValor(credito, candidata, abatidoAgora)) continue;
                consumidos.add(candidata.getId());
                consumidos.add(credito.getId());
                pares.add(parInteiro(user, candidata, credito));
                break;
            }
        }
        for (List<BankTransaction> mesmoValor : porValor.values()) {
            if (mesmoValor.size() < 2) continue;
            List<BankTransaction> compras = new ArrayList<>(mesmoValor.stream()
                    .filter(t -> t.getAmount().signum() < 0).toList());

            for (BankTransaction credito : mesmoValor) {
                if (credito.getAmount().signum() <= 0 || !pareceEstorno(credito)) continue;
                if (consumidos.contains(credito.getId())) continue;
                BankTransaction compra = null;
                for (BankTransaction candidata : compras) {
                    if (consumidos.contains(candidata.getId())) continue;
                    // Convertidos iguais não bastam quando os originais dizem
                    // que são dinheiros diferentes
                    if (compara(credito, candidata).relacao() == Relacao.INTEIRO
                            && cabeNoParPorValor(credito, candidata, abatidoAgora)) {
                        compra = candidata;
                        break;
                    }
                }
                // Sem par exato não marca — o "Estorno" de R$ 539,70 do
                // 22/04/2026 é correção de saldo, e marcá-lo apagaria uma
                // receita real da soma
                if (compra == null) continue;
                compras.remove(compra);
                pares.add(parInteiro(user, compra, credito));
            }
        }

        if (!dryRun) {
            // REIVINDICA cada crédito antes de mexer na compra dele. O que foi
            // decidido acima saiu de uma LEITURA, e outra varredura (a higiene
            // e o botão rodam juntos) pode ter lido o mesmo crédito solto e
            // decidido o mesmo. O UPDATE condicionado é quem desempata: só a
            // varredura que alterou a linha do crédito abate ou marca a
            // compra. Sem isto, o estorno de 60 era abatido duas vezes — 100,
            // que cabe no teto e é mentira. Tudo na transação do método: a
            // reivindicação sem o abate deixaria um crédito ligado a uma
            // compra que não o recebeu.
            //
            // Quem perde sai também do RELATÓRIO: é dele que a higiene tira os
            // ids que o desfazer solta, e esta passada não marcou aquela linha
            List<Pair> paresFeitos = new ArrayList<>();
            List<UUID> comprasInteiras = new ArrayList<>();
            for (Pair par : pares) {
                if (!reivindica(user, par.refundId(), par.purchaseId())) continue;
                comprasInteiras.add(par.purchaseId());
                paresFeitos.add(par);
            }
            List<Partial> parciaisFeitos = new ArrayList<>();
            for (Partial parcial : parciais) {
                if (!reivindica(user, parcial.refundId(), parcial.purchaseId())) continue;
                bankTransactionRepository.applyPartialRefund(user.getId(),
                        parcial.purchaseId(), parcial.refundedAmount());
                parciaisFeitos.add(parcial);
            }
            if (!comprasInteiras.isEmpty()) {
                bankTransactionRepository.markAsRefundPair(user.getId(), comprasInteiras);
            }
            pares = paresFeitos;
            parciais = parciaisFeitos;
        }
        // O volume conta também o que voltou parcialmente: é dinheiro que
        // deixou de contar como gasto, e é isso que o recado do vigia diz
        BigDecimal volume = pares.stream().map(Pair::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .add(parciais.stream().map(Partial::refundedAmount)
                        .reduce(BigDecimal.ZERO, BigDecimal::add));
        log.info("Varredura de estornos: {} par(es), volume {}, dryRun={}, user={}",
                pares.size(), volume, dryRun, user.getId());
        return new Outcome(todas.size(), pares.size(), volume, dryRun, pares, parciais);
    }

    /**
     * O par de um estorno inteiro, pelo valor da COMPRA: é ele que deixa de
     * contar como gasto. O crédito só difere dela em compra de outra moeda,
     * quando a cotação dos dois dias não é a mesma. A diferença segue o
     * excedente do parcial: fora das somas, dita no log e derivável do vínculo.
     */
    private static Pair parInteiro(User user, BankTransaction compra, BankTransaction credito) {
        BigDecimal valor = compra.getAmount().abs();
        relataCotacao(user, compra, credito, valor, BigDecimal.ZERO);
        return new Pair(compra.getId(), credito.getId(), valor,
                compra.getDate().toLocalDate().toString(),
                credito.getDate().toLocalDate().toString(),
                compra.getDescription(), credito.getDescription());
    }

    /**
     * O que do crédito não coube na compra, na moeda da conta e pela cotação do
     * PRÓPRIO crédito.
     *
     * <p>{@code parte} e {@code abate} estão na cotação da compra, e o crédito
     * na dele. Subtrair um do outro misturava as duas: com a cotação em queda,
     * o excedente saía zero. A proporção que não coube não tem moeda. Sem valor
     * original a parte é o próprio crédito, e isto é a diferença simples.
     */
    private static BigDecimal excedenteDoCredito(BankTransaction credito, BigDecimal parte, BigDecimal abate) {
        BigDecimal naoCoube = parte.subtract(abate);
        if (naoCoube.signum() <= 0) return BigDecimal.ZERO;
        return credito.getAmount().multiply(naoCoube).divide(parte, CASAS_DO_VALOR, RoundingMode.HALF_UP);
    }

    /** Diz no log o que o crédito trouxe a mais, ou a menos, só por ser de outro dia. */
    private static void relataCotacao(User user, BankTransaction compra, BankTransaction credito,
                                      BigDecimal devolvido, BigDecimal excedente) {
        BigDecimal diferenca = credito.getAmount().subtract(devolvido).subtract(excedente);
        if (diferenca.signum() == 0) return;
        log.warn("Estorno em outra moeda: crédito {} de {}, devolvido {} da compra {}, "
                        + "diferença de cotação {} fora das somas, user={}",
                credito.getId(), credito.getAmount(), devolvido, compra.getId(), diferenca, user.getId());
    }

    /**
     * Desfaz o que uma passada marcou: solta os créditos dela e recalcula as
     * compras a partir dos créditos que CONTINUAM ligados.
     *
     * <p>O abate de uma compra é a soma de várias passadas, e não um número que
     * se guarda e se apaga: compra de 100 com 60 abatidos na passada A e 40 na
     * B, desfeita só a B, continua com os 60 da A. Para cada compra tocada:
     * <ul>
     *   <li>o abate vira o que os créditos ainda ligados devolvem dela, pela
     *       MESMA conta da varredura ({@link #devolvidoPor});</li>
     *   <li>a marca de estorno INTEIRO só se mantém se eles ainda devolvem a
     *       compra toda. Sem isso ela volta a contar, pelo líquido. A marca
     *       nunca é criada aqui.</li>
     * </ul>
     *
     * <p>Roda na transação de quem chama (o desfazer do vigia): soltar o
     * crédito sem refazer a compra o deixaria fora das duas contas. As leituras
     * são três, quantos forem os créditos; as escritas, uma por abate diferente.
     *
     * <p>Cada escrita grava o pendente e esvazia o contexto: quem ler uma destas
     * linhas depois, na mesma transação, lê o que ficou no banco. A entidade que
     * quem chama já tinha na mão fica destacada.
     *
     * @param ids as linhas que a passada tocou — créditos e compras
     */
    @Transactional
    public void release(UUID userId, Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) return;
        // As compras apontadas pelos créditos têm de ser lidas ANTES de soltar
        // o vínculo: depois, não há mais como chegar nelas. A passada grava as
        // duas pontas, então elas já costumam estar em `ids`; isto cobre a
        // passada antiga que só gravou o crédito
        Set<UUID> tocadas = new HashSet<>(ids);
        tocadas.addAll(bankTransactionRepository.findRefundTargets(userId, ids));
        bankTransactionRepository.releaseRefundCredits(userId, ids);

        List<BankTransaction> compras = bankTransactionRepository.findPurchases(userId, tocadas);
        if (compras.isEmpty()) return;
        Map<UUID, List<BankTransaction>> ligados = new HashMap<>();
        for (BankTransaction credito : bankTransactionRepository
                .findLinkedRefunds(userId, compras.stream().map(BankTransaction::getId).toList())) {
            ligados.computeIfAbsent(credito.getRefundOfId(), k -> new ArrayList<>()).add(credito);
        }

        List<UUID> inteiras = new ArrayList<>();
        Map<BigDecimal, List<UUID>> porAbate = new HashMap<>();
        for (BankTransaction compra : compras) {
            BigDecimal devolvido = devolvidoPor(ligados.getOrDefault(compra.getId(), List.of()), compra);
            if (devolvido.compareTo(compra.getAmount().abs()) >= 0) {
                inteiras.add(compra.getId());
            } else {
                porAbate.computeIfAbsent(devolvido.stripTrailingZeros(), k -> new ArrayList<>())
                        .add(compra.getId());
            }
        }
        if (!inteiras.isEmpty()) bankTransactionRepository.keepFullyRefunded(userId, inteiras);
        porAbate.forEach((abate, daquele) ->
                bankTransactionRepository.setPartiallyRefunded(userId, daquele, abate));
    }

    /** O que um crédito é de uma compra. */
    private enum Relacao { INTEIRO, PARCIAL, OUTRA_COMPRA }

    /**
     * @param parte          quanto da compra o crédito devolve, na moeda da conta
     *                       e antes do teto: passa do valor dela se o crédito é
     *                       maior, e é zero se os dois são de moedas diferentes
     * @param pelosOriginais a resposta veio dos valores originais, e não dos
     *                       convertidos
     */
    private record Comparacao(Relacao relacao, BigDecimal parte, boolean pelosOriginais) {

        /** Mesmo dinheiro na moeda da compra: diz QUAL compra voltou. */
        boolean exata() {
            return pelosOriginais && relacao == Relacao.INTEIRO;
        }
    }

    /**
     * O crédito devolve esta compra, e quanto dela? É o ÚNICO lugar que compara
     * os valores dos dois.
     *
     * <p>Quando os dois têm valor original, são os originais que decidem: cada
     * lançamento é convertido pela cotação do próprio dia, e a compra de 55,00
     * volta como 55,40. O convertido só decide quando falta o original de um
     * dos lados.
     *
     * <p>No parcial pelos originais, a parte é a FRAÇÃO da compra. Arredonda
     * para baixo para que as frações somadas nunca passem do valor dela; o que
     * sobrar sai com o crédito que completa o original.
     */
    private static Comparacao compara(BankTransaction credito, BankTransaction compra) {
        BigDecimal valorDaCompra = compra.getAmount().abs();
        boolean pelosOriginais = temOriginal(credito) && temOriginal(compra);
        if (pelosOriginais && !credito.getOriginalCurrency().equals(compra.getOriginalCurrency())) {
            return new Comparacao(Relacao.OUTRA_COMPRA, BigDecimal.ZERO, true);
        }
        BigDecimal devolvido = pelosOriginais ? credito.getOriginalAmount().abs() : credito.getAmount();
        BigDecimal total = pelosOriginais ? compra.getOriginalAmount().abs() : valorDaCompra;
        int comparacao = devolvido.compareTo(total);
        Relacao relacao = comparacao > 0 ? Relacao.OUTRA_COMPRA
                : comparacao == 0 ? Relacao.INTEIRO : Relacao.PARCIAL;
        if (!pelosOriginais) return new Comparacao(relacao, devolvido, false);
        BigDecimal parte = comparacao == 0 ? valorDaCompra
                : valorDaCompra.multiply(devolvido).divide(total, CASAS_DO_VALOR, RoundingMode.DOWN);
        return new Comparacao(relacao, parte, true);
    }

    /** Valor sem moeda, ou zero, não diz nada: a linha segue pelo convertido. */
    private static boolean temOriginal(BankTransaction tx) {
        return tx.getOriginalAmount() != null && tx.getOriginalAmount().signum() != 0
                && tx.getOriginalCurrency() != null;
    }

    /**
     * Quanto da compra volta com este crédito, antes do teto do que resta. É o
     * passo que a varredura dá a cada crédito e que {@link #devolvidoPor}
     * repete para todos os ligados.
     *
     * <p>O crédito que completa o valor original leva tudo o que resta: nada da
     * compra continua contando, nem a sobra do arredondamento das frações.
     *
     * @param anteriores os créditos já ligados à compra, sem este
     */
    private static BigDecimal parteDevolvida(BankTransaction credito, BankTransaction compra,
                                             List<BankTransaction> anteriores, BigDecimal resta) {
        Comparacao comparacao = compara(credito, compra);
        return comparacao.pelosOriginais() && completaOOriginal(credito, compra, anteriores)
                ? comparacao.parte().max(resta) : comparacao.parte();
    }

    /** Quanto da compra estes créditos devolvem juntos, com o teto do valor dela. */
    private static BigDecimal devolvidoPor(List<BankTransaction> creditos, BankTransaction compra) {
        BigDecimal valor = compra.getAmount().abs();
        BigDecimal resta = valor;
        for (int i = 0; i < creditos.size() && resta.signum() > 0; i++) {
            resta = resta.subtract(parteDevolvida(creditos.get(i), compra, creditos.subList(0, i), resta))
                    .max(BigDecimal.ZERO);
        }
        return valor.subtract(resta);
    }

    /** Este crédito, somado aos já ligados à compra, devolve o valor original dela inteiro? */
    private static boolean completaOOriginal(BankTransaction credito, BankTransaction compra,
                                             List<BankTransaction> ligados) {
        BigDecimal devolvido = Stream.concat(ligados.stream(), Stream.of(credito))
                .filter(tx -> temOriginal(tx) && tx.getOriginalCurrency().equals(compra.getOriginalCurrency()))
                .map(tx -> tx.getOriginalAmount().abs())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return devolvido.compareTo(compra.getOriginalAmount().abs()) >= 0;
    }

    /** A compra que o crédito cita, e o que ele é dela. */
    private record Citada(BankTransaction compra, Comparacao comparacao, boolean exata) {
    }

    /** Acha a compra que o crédito cita pelo nome, ou nulo. */
    private static Citada compraCitada(BankTransaction credito, String nome, List<BankTransaction> todas,
                                       Set<UUID> consumidos, Map<UUID, BigDecimal> abatidoAgora) {
        Citada escolhida = null;
        for (BankTransaction candidata : todas) {
            if (foraDaVarredura(candidata) || candidata.getAmount().signum() >= 0) continue;
            if (consumidos.contains(candidata.getId())) continue;
            // Compra que já voltou inteira não tem mais o que devolver: o
            // crédito seguinte não é dela, e cai no caminho de sempre do
            // estorno que não acha a compra
            if (restante(candidata, abatidoAgora).signum() <= 0) continue;
            if (candidata.getDate().isAfter(credito.getDate())) continue;
            if (Math.abs(ChronoUnit.DAYS.between(credito.getDate().toLocalDate(),
                    candidata.getDate().toLocalDate())) > JANELA_NOMEADA_DIAS) continue;
            if (!CounterpartyMatcher.normalize(candidata.getDescription())
                    .contains(CounterpartyMatcher.normalize(nome))) continue;
            Comparacao comparacao = compara(credito, candidata);
            // Os originais descartam a compra, e outra da mesma loja pode ser a
            // certa. O convertido não descarta: a mais recente continua sendo a
            // escolhida, e o crédito maior que ela fica sem par, como sempre foi
            if (comparacao.pelosOriginais() && comparacao.relacao() == Relacao.OUTRA_COMPRA) continue;
            // O mesmo valor na moeda da compra diz QUAL delas voltou, se ela
            // ainda está intacta: a que já voltou em parte não tem como voltar
            // inteira. Sem isso, a compra mais RECENTE que ainda cabe: quem
            // compra duas vezes na mesma loja recebe de volta a mais próxima
            boolean exata = comparacao.exata() && intacta(candidata, abatidoAgora)
                    && mesmaConta(credito, candidata);
            if (escolhida == null || (exata && !escolhida.exata())
                    || (exata == escolhida.exata()
                            && candidata.getDate().isAfter(escolhida.compra().getDate()))) {
                escolhida = new Citada(candidata, comparacao, exata);
            }
        }
        return escolhida;
    }

    /**
     * Valor igual em contas DIFERENTES é coincidência: o estorno de uma compra
     * volta para a conta em que ela foi feita. Sem isto, o estorno de 50,00 do
     * cartão apagava o mercado de 50,00 pago no débito. Só barra quando os DOIS
     * lados dizem a conta — linha de arquivo antigo não tem, e segue como era.
     */
    private static boolean mesmaConta(BankTransaction credito, BankTransaction compra) {
        return credito.getAccountId() == null || compra.getAccountId() == null
                || credito.getAccountId().equals(compra.getAccountId());
    }

    /** Além do valor, o que o par sem nome exige: compra intacta, perto, antes e na mesma conta. */
    private static boolean cabeNoParPorValor(BankTransaction credito, BankTransaction compra,
                                             Map<UUID, BigDecimal> abatidoAgora) {
        // Compra já abatida em parte não vale mais o valor bruto: o crédito do
        // tamanho dela inteira deixou de ser par exato, e sem par exato não marca
        if (!intacta(compra, abatidoAgora)) return false;
        // A compra vem ANTES do estorno, nunca depois: dinheiro não volta de uma
        // compra que ainda não aconteceu
        if (compra.getDate().isAfter(credito.getDate())) return false;
        long dias = Math.abs(ChronoUnit.DAYS.between(
                credito.getDate().toLocalDate(), compra.getDate().toLocalDate()));
        return dias <= JANELA_DIAS && mesmaConta(credito, compra);
    }

    /**
     * O crédito se anuncia como estorno?
     *
     * <p>Compara sem acento e em minúscula porque as fontes escrevem
     * "Devolução", "DEVOLUCAO" e "devolucao" para a mesma coisa.
     */
    static boolean pareceEstorno(BankTransaction tx) {
        return anunciaEstorno(tx.getDescription());
    }

    /**
     * A mesma pergunta, feita ANTES de a linha existir no banco.
     *
     * <p>É pública por causa da sincronização do conector: ela precisa decidir
     * se um crédito no cartão é pagamento de fatura ou devolução, e as marcas
     * têm de ser as MESMAS daqui — se a importação chamasse de estorno o que a
     * varredura não reconhece (ou o contrário), a linha ficaria num limbo, fora
     * das duas contas.
     */
    public static boolean anunciaEstorno(String descricaoBruta) {
        String descricao = normalizar(descricaoBruta);
        if (descricao.isEmpty()) return false;
        return MARCAS_DE_ESTORNO.stream().anyMatch(descricao::contains);
    }

    static String normalizar(String texto) {
        if (texto == null) return "";
        return java.text.Normalizer.normalize(texto, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT);
    }

    /** Um par: a compra, o crédito que a desfez, e o que cada lado dizia. */
    public record Pair(UUID purchaseId, UUID refundId, BigDecimal amount,
                       String purchaseDate, String refundDate,
                       String purchaseDescription, String refundDescription) {
    }

    /**
     * Um estorno PARCIAL: devolveram parte da compra.
     *
     * <p>Achado na fatura real do dono: {@code Estorno de
     * "Mercadolivre*Homenow"} de R$ 18,50 sobre uma compra de R$ 604,91.
     * Ver o comentário no pareamento por nome.
     *
     * @param refundedAmount o que foi ABATIDO da compra — nunca mais do que
     *                       restava dela
     * @param excessAmount   o que o crédito trouxe além do que restava, na moeda
     *                       da conta e pela cotação dele; zero no caso comum.
     *                       Não é receita nem abate: fica dito aqui para não
     *                       sumir
     */
    public record Partial(UUID purchaseId, UUID refundId, BigDecimal refundedAmount,
                          BigDecimal purchaseAmount, String purchaseDescription,
                          String refundDescription, BigDecimal excessAmount) {
    }

    /**
     * @param partials estornos parciais achados — desde a V40 também marcados:
     *                 o crédito sai das somas e a compra passa a valer o líquido
     */
    public record Outcome(int scanned, int pairs, BigDecimal volume, boolean dryRun,
                          List<Pair> details, List<Partial> partials) {

        /** Sem parciais — como as chamadas antigas montavam o resultado. */
        public Outcome(int scanned, int pairs, BigDecimal volume, boolean dryRun,
                       List<Pair> details) {
            this(scanned, pairs, volume, dryRun, details, List.of());
        }
    }

    /** O crédito ficou com esta varredura? Falso quando outra chegou antes. */
    private boolean reivindica(User user, UUID creditoId, UUID compraId) {
        boolean ganhou = bankTransactionRepository
                .claimRefund(user.getId(), creditoId, compraId) == 1;
        if (!ganhou) {
            log.info("Estorno já reivindicado por outra varredura: crédito {}, compra {}, user={}",
                    creditoId, compraId, user.getId());
        }
        return ganhou;
    }

    /**
     * Quanto da compra ainda pode voltar: o valor dela menos o que já foi
     * abatido — o gravado por passadas anteriores e o desta.
     */
    private static BigDecimal restante(BankTransaction compra, Map<UUID, BigDecimal> abatidoAgora) {
        BigDecimal jaGravado = compra.getRefundedAmount() == null
                ? BigDecimal.ZERO : compra.getRefundedAmount();
        return compra.getAmount().abs().subtract(jaGravado)
                .subtract(abatidoAgora.getOrDefault(compra.getId(), BigDecimal.ZERO))
                .max(BigDecimal.ZERO);
    }

    /** Nada da compra voltou ainda: só assim um crédito a devolve INTEIRA. */
    private static boolean intacta(BankTransaction compra, Map<UUID, BigDecimal> abatidoAgora) {
        return restante(compra, abatidoAgora).compareTo(compra.getAmount().abs()) == 0;
    }

    /** Linha que já saiu das somas por outro motivo não entra na varredura. */
    private static boolean foraDaVarredura(BankTransaction tx) {
        return !tx.countsInTotals();
    }

    /**
     * Crédito que já está fora das somas mas ainda NÃO achou a compra.
     *
     * <p>É o estorno anunciado dentro de um cartão de crédito: o conector o
     * grava neutro na chegada, porque crédito em cartão nunca é receita do
     * titular — esperar a varredura para neutralizá-lo deixava como RECEITA
     * todo estorno cuja compra não é encontrada ("Estorno parcial" sem nome
     * de loja, compra fora da janela). Só que neutro não pode significar
     * esquecido: a compra dele continua inteira na despesa até alguém abatê-la
     * (V40), e quem faz isso é esta varredura.
     *
     * <p>O que o distingue do par já fechado é a AUSÊNCIA do vínculo: a V29
     * criou a marca e o {@code refundOfId} juntos, e todo pareamento daqui
     * grava os dois no crédito. Com vínculo, a compra já foi achada e a linha
     * fica de fora como sempre.
     */
    private static boolean aguardaCompra(BankTransaction tx) {
        return tx.isRefunded() && tx.getRefundOfId() == null
                && !tx.isIgnored() && !tx.isInternalTransfer()
                && tx.getAmount().signum() > 0;
    }

    /**
     * O nome da compra que o estorno cita, ou nulo.
     *
     * <p>É o padrão do Nubank: {@code Estorno de "Mercadolivre*Homenow"
     * (Mercado Livre)}. Só vale quando a linha também se anuncia como estorno
     * — um texto qualquer com aspas não é devolução de nada.
     */
    static String nomeDaCompraCitada(String descricao) {
        if (descricao == null) return null;
        String normalizado = normalizar(descricao);
        if (MARCAS_DE_ESTORNO.stream().noneMatch(normalizado::contains)) return null;
        Matcher m = NOME_DA_COMPRA.matcher(descricao);
        return m.find() ? m.group(1).trim() : null;
    }
}
