package br.com.economize.service;

import br.com.economize.dto.analytics.CommitmentsResponse;
import br.com.economize.dto.analytics.IncomePatternResponse;
import br.com.economize.exception.ResourceNotFoundException;
import br.com.economize.model.BankTransaction;
import br.com.economize.model.IncomeSource;
import br.com.economize.model.User;
import br.com.economize.repository.BankTransactionRepository;
import br.com.economize.repository.IncomeSourceRepository;
import br.com.economize.repository.UserRepository;
import br.com.economize.service.recurrence.RecurringDebtResolver;
import br.com.economize.service.wish.IncomePatternService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Parcelas e compromissos dos próximos meses, contra a renda.
 *
 * <p>No Brasil o parcelado sem juros é perto de metade das compras no crédito,
 * e quase ninguém acompanha as parcelas. O Banco Central promete para 2027 um
 * Painel de Dívidas que avisa quando elas passam de 40% da capacidade de
 * pagamento. Este serviço responde a mesma pergunta com o que o app já mede —
 * <b>não recalcula nada</b>:
 * <ul>
 * <li><b>Parcelas</b> vêm da projeção por mês do
 * {@link InstallmentProjectionService} (que já respeita {@code countsInTotals}
 * e estornos de linha inteira).</li>
 * <li><b>Dívidas</b> (plano longo, financiamento, empréstimo, consórcio,
 * rotativo, parcelamento de fatura e prestação) vêm do
 * {@link RecurringDebtResolver}, que diz quanto cada uma cobra e quando vence. A
 * que a projeção já contou fica de fora — contá-la nas duas cobraria duas
 * vezes.</li>
 * </ul>
 *
 * <p><b>A fatura cheia não entra.</b> Ela já contém as parcelas, e o resto dela
 * é consumo do mês, que não se sabe de antemão. Somar a fatura prevista em cima
 * das parcelas contaria a mesma compra duas vezes. A parte da fatura que vira
 * dívida (rotativo e parcelamento de fatura) entra pelas recorrências.
 *
 * <p><b>Mês corrente é parcial:</b> conta o que ainda vai cair a partir de hoje e
 * a parcela numerada do mês que o extrato ainda não mostra.
 * O que já saiu este mês está no extrato, e somá-lo exigiria separar a parcela
 * já paga da projetada — os meses seguintes são cheios.
 */
@Service
public class CommitmentPanelService {

    static final int DEFAULT_MONTHS = 6;
    static final int MAX_MONTHS = 12;

    /** Vale-refeição e vale-alimentação não pagam parcela nem financiamento. */
    private static final Set<IncomeSource.Kind> VOUCHERS =
            Set.of(IncomeSource.Kind.MEAL_VOUCHER, IncomeSource.Kind.FOOD_VOUCHER);

    private static final BigDecimal CEM = BigDecimal.valueOf(100);

    /** Abaixo disto o limite é zero na prática, e o expoente estoura a conta. */
    private static final BigDecimal MIN_THRESHOLD = new BigDecimal("0.000001");

    private final InstallmentProjectionService installmentProjectionService;
    private final RecurringDebtResolver recurringDebtResolver;
    private final BankTransactionRepository bankTransactionRepository;
    private final IncomeSourceRepository incomeSourceRepository;
    private final IncomePatternService incomePatternService;
    private final UserRepository userRepository;
    // "Hoje" na zona financeira (FinancialClockConfig), não na do servidor
    private final Clock clock;
    /** Referência, não regra: o limite do aviso, em %. */
    private final BigDecimal defaultThresholdPct;

    public CommitmentPanelService(InstallmentProjectionService installmentProjectionService,
                                  RecurringDebtResolver recurringDebtResolver,
                                  BankTransactionRepository bankTransactionRepository,
                                  IncomeSourceRepository incomeSourceRepository,
                                  IncomePatternService incomePatternService,
                                  UserRepository userRepository,
                                  Clock clock,
                                  @Value("${economize.commitments.threshold-pct:40}") BigDecimal defaultThresholdPct) {
        this.installmentProjectionService = installmentProjectionService;
        this.recurringDebtResolver = recurringDebtResolver;
        this.bankTransactionRepository = bankTransactionRepository;
        this.incomeSourceRepository = incomeSourceRepository;
        this.incomePatternService = incomePatternService;
        this.userRepository = userRepository;
        this.clock = clock;
        this.defaultThresholdPct = defaultThresholdPct;
    }

    /**
     * @param months       quantos meses, do corrente em diante (1 a 12; nulo = 6)
     * @param thresholdPct limite do aviso em % (acima de 0 e até 100; nulo = o
     *                     configurado)
     */
    // Leitura numa sessão só, como os vizinhos (DebtInsightService,
    // CommittedIncomeService): WebFlux não mantém sessão aberta entre consultas
    @Transactional(readOnly = true)
    public CommitmentsResponse panel(String email, Integer months, BigDecimal thresholdPct) {
        int horizonte = months != null ? months : DEFAULT_MONTHS;
        if (horizonte < 1 || horizonte > MAX_MONTHS) {
            throw new IllegalArgumentException(String.format(
                    "Janela inválida: months deve estar entre 1 e %d (recebido: %d)",
                    MAX_MONTHS, horizonte));
        }
        BigDecimal limite = thresholdPct != null ? thresholdPct : defaultThresholdPct;
        if (limite.compareTo(MIN_THRESHOLD) < 0 || limite.compareTo(CEM) > 0) {
            throw new IllegalArgumentException(
                    "Limite inválido: thresholdPct deve ser maior que 0 e no máximo 100");
        }
        User user = userRepository.findByEmail(email)
                .orElseThrow(() -> new ResourceNotFoundException("Usuário não encontrado"));
        return panel(user, LocalDate.now(clock), horizonte, limite);
    }

    /** Sobrecarga com "hoje" explícito — é o que torna o recorte testável. */
    CommitmentsResponse panel(User user, LocalDate today, int horizonte, BigDecimal limite) {
        YearMonth atual = YearMonth.from(today);
        YearMonth ultimo = atual.plusMonths(horizonte - 1L);

        // O extrato é lido uma vez só: a projeção e o resolvedor olham o mesmo
        List<BankTransaction> despesas = bankTransactionRepository.findCountedExpenses(user.getId());

        // Os parcelamentos em aberto que a projeção conta: a mesma dívida, vista
        // pelo resolvedor, não pode entrar de novo
        List<InstallmentProjectionService.Series> projetadas =
                installmentProjectionService.overviewFor(user, atual, despesas).series().stream()
                        .filter(serie -> !serie.finished() && serie.remaining() > 0).toList();
        List<RecurringDebtResolver.RecurringDebt> devidas =
                recurringDebtResolver.debtsOf(user.getId(), despesas, today, ultimo.atEndOfMonth());

        Map<YearMonth, BigDecimal> parcelas = new HashMap<>();
        for (InstallmentProjectionService.Series serie : projetadas) {
            BigDecimal valor = valorDaParcela(serie, projetadas, devidas);
            // A última vista é `remaining` meses antes da última: daí em diante,
            // uma parcela por mês (a projeção é por mês, não por dia)
            YearMonth vista = YearMonth.parse(serie.lastMonth()).minusMonths(serie.remaining());
            for (int i = 1; i <= serie.remaining(); i++) {
                YearMonth mes = vista.plusMonths(i);
                // Mês já passado sem a parcela no extrato não é "a vencer":
                // provavelmente caiu e ainda não foi importada
                if (mes.isBefore(atual) || mes.isAfter(ultimo)) continue;
                parcelas.merge(mes, valor, BigDecimal::add);
            }
        }

        Map<YearMonth, BigDecimal> dividas = new HashMap<>();
        for (RecurringDebtResolver.RecurringDebt divida : devidas) {
            if (projetadas.stream().anyMatch(serie -> mesmaDivida(divida, serie))) continue;
            for (LocalDate vencimento : divida.dueDates()) {
                dividas.merge(YearMonth.from(vencimento), divida.amount(), BigDecimal::add);
            }
        }

        CommitmentsResponse.CommitmentIncome renda = income(user);
        BigDecimal valorRenda = renda.amount();

        List<CommitmentsResponse.CommitmentMonth> meses = new ArrayList<>();
        BigDecimal pico = null;
        boolean passou = false;
        for (YearMonth mes = atual; !mes.isAfter(ultimo); mes = mes.plusMonths(1)) {
            BigDecimal p = scale2(parcelas.getOrDefault(mes, BigDecimal.ZERO));
            BigDecimal d = scale2(dividas.getOrDefault(mes, BigDecimal.ZERO));
            BigDecimal total = p.add(d);
            BigDecimal share = valorRenda != null
                    ? total.multiply(CEM).divide(valorRenda, 1, RoundingMode.HALF_UP)
                    : null;
            // "Passar de" 40% é estritamente acima: exatamente no limite não avisa.
            // Compara sem dividir: 40,04% aparece como 40,0 e ainda assim passou
            boolean acima = valorRenda != null
                    && total.multiply(CEM).compareTo(valorRenda.multiply(limite)) > 0;
            if (share != null && (pico == null || share.compareTo(pico) > 0)) pico = share;
            passou |= acima;
            meses.add(new CommitmentsResponse.CommitmentMonth(
                    mes.toString(), mes.equals(atual), p, d, total, share, acima));
        }

        return new CommitmentsResponse(limite, renda, meses, pico, passou);
    }

    /**
     * Renda mensal considerada. Só fonte <b>confirmada</b>: confirmar quanto se
     * ganha é decisão de quem ganha, e sugestão do extrato não basta.
     *
     * <p>Primeiro o valor cadastrado. Fonte cadastrada sem valor usa o padrão
     * medido no extrato — e só então o {@link IncomePatternService}, que é
     * caro, é chamado. Sem nada disso a renda é nula e o percentual não sai:
     * dividir por um chute faria a pessoa confiar num número que ninguém mediu.
     */
    private CommitmentsResponse.CommitmentIncome income(User user) {
        List<IncomeSource> fontes = incomeSourceRepository.findAllByUserIdAndActiveTrue(user.getId())
                .stream()
                .filter(IncomeSource::isConfirmed)
                .filter(f -> !VOUCHERS.contains(f.getKind()))
                .toList();

        BigDecimal soma = BigDecimal.ZERO;
        int usadas = 0;
        List<UUID> semValor = new ArrayList<>();
        for (IncomeSource fonte : fontes) {
            if (fonte.getExpectedAmount() != null && fonte.getExpectedAmount().signum() > 0) {
                soma = soma.add(fonte.getExpectedAmount());
                usadas++;
            } else {
                semValor.add(fonte.getId());
            }
        }

        boolean medida = false;
        if (!semValor.isEmpty()) {
            Map<UUID, BigDecimal> medidos = new LinkedHashMap<>();
            for (IncomePatternResponse.SourcePattern sp :
                    incomePatternService.analyze(user.getEmail()).sources()) {
                if (sp.pattern() == null || sp.pattern().expectedAmount() == null) continue;
                medidos.put(sp.incomeSourceId(), sp.pattern().expectedAmount());
            }
            for (UUID id : semValor) {
                BigDecimal valor = medidos.get(id);
                if (valor == null || valor.signum() <= 0) continue;
                soma = soma.add(valor);
                usadas++;
                medida = true;
            }
        }

        // Valor abaixo de meio centavo arredonda para zero, e zero não é renda
        BigDecimal valor = scale2(soma);
        if (valor.signum() == 0) {
            return new CommitmentsResponse.CommitmentIncome(null, "NONE", 0, fontes.size());
        }
        return new CommitmentsResponse.CommitmentIncome(
                valor, medida ? "MEASURED" : "SOURCES", usadas, fontes.size() - usadas);
    }

    /**
     * O valor que a pessoa informou vence o do extrato, como nos planos longos.
     * Duas compras iguais na mesma loja têm uma identidade só, e aí o valor
     * informado contaria duas vezes: cada uma fica com o que cobra.
     */
    private static BigDecimal valorDaParcela(InstallmentProjectionService.Series serie,
                                             List<InstallmentProjectionService.Series> projetadas,
                                             List<RecurringDebtResolver.RecurringDebt> devidas) {
        return devidas.stream()
                .filter(RecurringDebtResolver.RecurringDebt::amountGiven)
                .filter(divida -> mesmaDivida(divida, serie))
                .filter(divida -> projetadas.stream().filter(p -> mesmaDivida(divida, p)).count() == 1)
                .map(RecurringDebtResolver.RecurringDebt::amount)
                .findFirst().orElse(serie.installmentAmount());
    }

    /** Decide a identidade do parcelamento, não o valor, que varia e pode ser editado. */
    private static boolean mesmaDivida(RecurringDebtResolver.RecurringDebt divida,
                                       InstallmentProjectionService.Series serie) {
        return divida.installmentKeys().contains(
                RecurringDebtResolver.installmentKey(serie.description(), serie.total()));
    }

    private static BigDecimal scale2(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }
}
