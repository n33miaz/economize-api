package br.com.economize.service.recurrence;

import br.com.economize.model.BankTransaction;
import br.com.economize.model.RecurringSeries;
import br.com.economize.model.RecurringSeriesLink;
import br.com.economize.repository.BankTransactionRepository;
import br.com.economize.repository.RecurringSeriesLinkRepository;
import br.com.economize.repository.RecurringSeriesRepository;
import br.com.economize.service.statement.category.DebtClassifier;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Que dívidas há em cada despesa recorrente, quanto e quando elas ainda cobram.
 *
 * <p>A série não sabe responder sozinha: ela junta tudo que tem a mesma chave —
 * a parcela, a compra à vista na mesma loja, a fatura cheia e o pagamento
 * mínimo. Quem responde são as <b>linhas de dívida</b> vinculadas, todas elas:
 * nenhuma linha sozinha descreve a série, nem o {@code displayName}, que é o
 * descritivo da primeira detecção. O plano numerado não depende da série para
 * existir: a parcela já diz que há outras, e ele conta desde a primeira. Este é
 * o único lugar que diz que dívidas há, de quanto e em que meses.
 */
@Component
@RequiredArgsConstructor
public class RecurringDebtResolver {

    /** Quantas cobranças recentes dão o valor, como na varredura de recorrência. */
    private static final int RECENT_AMOUNTS = 6;

    /** Meses recentes que mostram se as cobranças sem número são mais de uma dívida. */
    private static final int SPLIT_MONTHS = 6;
    /** Em quantos deles as dívidas têm de aparecer juntas, todas. */
    private static final int MIN_SHARED_MONTHS = 3;
    /** Variação que ainda é o mesmo valor, como na varredura de recorrência. */
    private static final BigDecimal SAME_AMOUNT_RATIO = new BigDecimal("0.05");
    /** Folga com que a varredura concilia o agendamento à mão de valor fixo. */
    private static final BigDecimal SCHEDULED_BAND = new BigDecimal("0.15");

    private final RecurringSeriesRepository seriesRepository;
    private final RecurringSeriesLinkRepository linkRepository;
    private final BankTransactionRepository bankTransactionRepository;

    /**
     * @param installmentKeys a identidade dos parcelamentos da série, comparável
     *                        com {@link #installmentKey}; vazia sem "N/M"
     * @param amount          quanto a dívida cobra por vencimento
     * @param amountGiven     o valor é o que a pessoa informou, não o do extrato
     * @param dueDates        os vencimentos ainda devidos até o fim da janela; os
     *                        do plano numerado começam no mês da data inicial,
     *                        mesmo que o dia já tenha passado
     */
    public record RecurringDebt(Set<String> installmentKeys, BigDecimal amount, boolean amountGiven,
                                List<LocalDate> dueDates) {
    }

    /** Uma dívida que ainda cobra, antes de se saber de quem é o valor. */
    private record OpenDebt(List<Line> lines, Set<String> installmentKeys, List<LocalDate> dueDates) {
    }

    private record Line(BankTransaction tx, LocalDate day, Integer number, Integer total, boolean debt) {
        static Line of(BankTransaction tx) {
            DebtClassifier.DebtSignal signal = DebtClassifier.classify(tx.getDescription());
            return new Line(tx, tx.getDate().atZoneSameInstant(ZoneOffset.UTC).toLocalDate(),
                    signal.installment(), signal.total(), signal.isDebt());
        }
    }

    /** De quanto em quanto tempo a dívida cobra, em que dia e até quando. */
    private record Rhythm(RecurringSeries.Cadence cadence, Short anchorDay, LocalDate endsAt) {
        static Rhythm of(RecurringSeries series) {
            return new Rhythm(series.getCadence(), series.getAnchorDay(), series.getEndsAt());
        }

        LocalDate dueAfter(LocalDate previous) {
            return RecurringSeriesService.dueAfter(cadence, anchorDay, endsAt, previous);
        }
    }

    /**
     * As dívidas que ainda cobram entre as duas datas: as das séries de despesa
     * em uso e os planos numerados que ainda não têm série.
     */
    public List<RecurringDebt> debtsOf(UUID userId, LocalDate from, LocalDate to) {
        List<RecurringSeries> series = seriesRepository.findAllByUserId(userId).stream()
                .filter(s -> s.getFlow() == RecurringSeries.Flow.EXPENSE)
                .toList();
        List<BankTransaction> statement = bankTransactionRepository.findAllByUserIdOrderByDateDesc(userId);
        Map<UUID, List<BankTransaction>> linked = linkedTransactions(series, statement);
        List<Line> expenses = statement.stream()
                .filter(tx -> tx.countsInTotals() && tx.getAmount().signum() < 0).map(Line::of).toList();
        Map<String, List<Line>> loose = adoptPlans(series, linked, expenses);

        Stream<RecurringDebt> ofSeries = series.stream()
                .filter(s -> s.isActive() && !s.isDismissed())
                .filter(s -> s.getExpectedAmount() != null)
                .flatMap(s -> resolve(s, linked.getOrDefault(s.getId(), List.of()), from, to).stream());
        Stream<RecurringDebt> ofPlans = loose.values().stream()
                .filter(lines -> !leftBehind(planRhythm(null, lines), lines, expenses))
                .flatMap(lines -> openPlan(lines, owedInstallments(planRhythm(null, lines), lines),
                        Set.of(), from).stream())
                .map(debt -> new RecurringDebt(debt.installmentKeys(), latestInstallment(debt.lines()), false,
                        until(debt.dueDates(), to)));
        return Stream.concat(ofSeries, ofPlans).toList();
    }

    /**
     * Entrega a cada série as parcelas que são dela e que a varredura ainda não
     * vinculou: as do plano que ela já tem e as do agendamento à mão que ainda
     * não conciliou nada. Devolve os planos que ficaram sem série.
     */
    private static Map<String, List<Line>> adoptPlans(List<RecurringSeries> series,
                                                      Map<UUID, List<BankTransaction>> linked,
                                                      List<Line> expenses) {
        Map<String, UUID> owners = new HashMap<>();
        Set<UUID> taken = new HashSet<>();
        linked.forEach((id, transactions) -> transactions.forEach(tx -> {
            taken.add(tx.getId());
            Line line = Line.of(tx);
            if (line.number() != null) owners.put(installmentKey(tx.getDescription(), line.total()), id);
        }));
        Map<String, List<Line>> loose = expenses.stream()
                .filter(l -> l.number() != null && !taken.contains(l.tx().getId()))
                .collect(Collectors.groupingBy(l -> installmentKey(l.tx().getDescription(), l.total()),
                        TreeMap::new, Collectors.toList()));
        Set<UUID> reconciled = Set.copyOf(linked.keySet());
        loose.entrySet().removeIf(plan -> {
            UUID owner = owners.containsKey(plan.getKey()) ? owners.get(plan.getKey()) : series.stream()
                    .filter(s -> !reconciled.contains(s.getId()) && schedules(s, plan.getValue()))
                    .map(RecurringSeries::getId).findFirst().orElse(null);
            if (owner == null) return false;
            plan.getValue().forEach(l -> linked.computeIfAbsent(owner, id -> new ArrayList<>()).add(l.tx()));
            return true;
        });
        return loose;
    }

    /** Os dois sinais com que a varredura conciliará o agendamento: a chave e o valor. */
    private static boolean schedules(RecurringSeries series, List<Line> plan) {
        if (!series.isActive() || series.isDismissed() || series.getExpectedAmount() == null) return false;
        BigDecimal scheduled = series.getExpectedAmount().abs();
        return series.getMerchantKey().equals(MerchantKeyExtractor.deriveKey(plan.get(0).tx().getDescription()))
                && latestInstallment(plan).subtract(scheduled).abs()
                        .compareTo(scheduled.multiply(SCHEDULED_BAND)) <= 0;
    }

    /**
     * Identidade de um parcelamento: estabelecimento + total de parcelas, a mesma
     * que a projeção de parcelas usa para agrupar o extrato.
     */
    public static String installmentKey(String description, int total) {
        return MerchantKeyExtractor.deriveKey(description) + "#" + total;
    }

    private static List<RecurringDebt> resolve(RecurringSeries series, List<BankTransaction> linked,
                                               LocalDate from, LocalDate to) {
        if (linked.isEmpty()) {
            return scheduledIsDebt(series)
                    ? List.of(new RecurringDebt(Set.of(), series.getExpectedAmount().abs(), true,
                            dueDates(Rhythm.of(series), RecurringSeriesService.nextDueDate(series), from, to)))
                    : List.of();
        }

        // Linha descartada, estornada ou interna não é parcela paga
        List<Line> counted = linked.stream().filter(BankTransaction::countsInTotals).map(Line::of).toList();
        if (counted.isEmpty()) return List.of();
        List<Line> debtLines = counted.stream().filter(Line::debt).toList();
        // A varredura mede a série com as linhas que não contam também: a compra
        // estornada na mesma loja já mudou o ritmo e o valor dela
        boolean mixed = series.getSource() != RecurringSeries.Source.USER && linked.stream()
                .anyMatch(tx -> !tx.countsInTotals() && !Line.of(tx).debt());
        // O extrato não diz o que é ("Deb Aut 0001"): vale o nome dado à série
        if (debtLines.isEmpty() && nameIsDebt(series, linked)) {
            debtLines = counted;
            mixed = false;
        }
        // A dívida que tem todas as linhas da série é descrita por ela
        int whole = mixed ? -1 : counted.size();

        List<Line> unnumbered = debtLines.stream().filter(l -> l.number() == null).toList();
        List<List<Line>> plans = debtLines.stream().filter(l -> l.number() != null)
                .collect(Collectors.groupingBy(l -> installmentKey(l.tx().getDescription(), l.total()),
                        TreeMap::new, Collectors.toList()))
                .values().stream().sorted(Comparator.comparing(lines -> lines.get(0).total())).toList();

        List<OpenDebt> debts = new ArrayList<>();
        for (List<Line> lines : plans) {
            Rhythm rhythm = planRhythm(series, lines);
            // A cobrança que veio sem número também mostra que o plano segue vivo
            if (leftBehind(rhythm, Stream.concat(lines.stream(), unnumbered.stream()).toList(), counted)) continue;
            List<LocalDate> owed = owedInstallments(rhythm, lines);
            openPlan(lines, owed, monthsOf(unnumbered), from).ifPresent(debts::add);
            YearMonth end = YearMonth.from(owed.isEmpty() ? lastDay(lines) : owed.get(owed.size() - 1));
            // Sem número, só é outra dívida o que veio depois do fim do plano
            unnumbered = unnumbered.stream().filter(l -> YearMonth.from(l.day()).isAfter(end)).toList();
        }
        Set<String> keys = plans.stream().flatMap(lines -> keysOf(lines).stream())
                .collect(Collectors.toUnmodifiableSet());
        for (List<Line> lines : separateDebts(series, unnumbered)) {
            Rhythm rhythm = rhythmOf(series, lines, lines.size() == whole);
            if (leftBehind(rhythm, lines, counted)) continue;
            debts.add(new OpenDebt(lines, keys, dueDates(rhythm, rhythm.dueAfter(lastDay(lines)), from, to)));
        }
        return debts.stream().map(debt -> {
            boolean given = debts.size() == 1 && amountIsGiven(series, debt.lines(), linked);
            return new RecurringDebt(debt.installmentKeys(),
                    given ? series.getExpectedAmount().abs() : amountOf(series, debt.lines(), whole),
                    given, until(debt.dueDates(), to));
        }).toList();
    }

    /**
     * O plano numerado, se ainda deve parcela do mês de {@code from} em diante. A
     * cobrança que veio sem número paga a parcela do mês dela.
     */
    private static Optional<OpenDebt> openPlan(List<Line> lines, List<LocalDate> owed,
                                               Set<YearMonth> paidWithoutNumber, LocalDate from) {
        List<LocalDate> open = owed.stream()
                .filter(due -> !YearMonth.from(due).isBefore(YearMonth.from(from)))
                .filter(due -> !paidWithoutNumber.contains(YearMonth.from(due)))
                .toList();
        return open.isEmpty() ? Optional.empty() : Optional.of(new OpenDebt(lines, keysOf(lines), open));
    }

    /** O apelido entra ao lado do descritivo porque é ele que a projeção mostra. */
    private static Set<String> keysOf(List<Line> plan) {
        return plan.stream()
                .flatMap(l -> Stream.of(l.tx().getDescription(), l.tx().displayDescription())
                        .map(d -> installmentKey(d, l.total())))
                .collect(Collectors.toUnmodifiableSet());
    }

    /** Uma parcela por mês, sempre; da série vêm só o dia que a pessoa escolheu e o fim. */
    private static Rhythm planRhythm(RecurringSeries series, List<Line> lines) {
        boolean chosen = series != null && series.getSource() == RecurringSeries.Source.USER
                && series.getAnchorDay() != null;
        return new Rhythm(RecurringSeries.Cadence.MONTHLY, chosen ? series.getAnchorDay()
                : (short) RecurrenceDetectionService.circularAnchor(distinctDays(lines)),
                series != null ? series.getEndsAt() : null);
    }

    /**
     * O ritmo da dívida sem número. O da série serve quando ela é só esta dívida
     * ou quando a pessoa a agendou. Misturada, o ritmo sai das linhas da dívida:
     * outro contrato ou as compras na mesma loja não mudam quando ela cobra.
     * IRREGULAR não é ritmo a manter.
     */
    private static Rhythm rhythmOf(RecurringSeries series, List<Line> lines, boolean whole) {
        RecurringSeries.Cadence ofSeries = series.getCadence();
        if (ofSeries != RecurringSeries.Cadence.IRREGULAR
                && (series.getSource() == RecurringSeries.Source.USER || whole)) {
            return Rhythm.of(series);
        }
        List<LocalDate> days = distinctDays(lines);
        RecurringSeries.Cadence cadence = unnumberedCadence(ofSeries, days);
        boolean anchored = cadence == RecurringSeries.Cadence.MONTHLY
                || cadence == RecurringSeries.Cadence.QUARTERLY;
        return new Rhythm(cadence, anchored ? (short) RecurrenceDetectionService.circularAnchor(days) : null,
                series.getEndsAt());
    }

    private static List<LocalDate> distinctDays(List<Line> lines) {
        return RecurrenceDetectionService.recentDays(lines.stream().map(Line::day).distinct().sorted().toList());
    }

    /**
     * Com menos cobranças do que a varredura exige não há ritmo próprio provado:
     * vale o da série, se for de dívida, ou o mensal.
     */
    private static RecurringSeries.Cadence unnumberedCadence(RecurringSeries.Cadence ofSeries,
                                                             List<LocalDate> days) {
        boolean proven = days.size() >= RecurrenceDetectionService.MIN_OCCURRENCES;
        RecurringSeries.Cadence own = proven
                ? RecurrenceDetectionService.cadenceOf(days) : RecurringSeries.Cadence.IRREGULAR;
        if (own != RecurringSeries.Cadence.IRREGULAR) return own;
        if (ofSeries == RecurringSeries.Cadence.MONTHLY || ofSeries == RecurringSeries.Cadence.QUARTERLY) {
            return ofSeries;
        }
        return proven ? RecurringSeries.Cadence.IRREGULAR : RecurringSeries.Cadence.MONTHLY;
    }

    /**
     * As dívidas sem número da série, separadas pelo texto e depois pelo valor.
     * Série curada pela pessoa é uma só: o valor que ela deu vale para o todo.
     */
    private static List<List<Line>> separateDebts(RecurringSeries series, List<Line> unnumbered) {
        if (unnumbered.isEmpty()) return List.of();
        if (series.getSource() == RecurringSeries.Source.USER) return List.of(unnumbered);
        return split(unnumbered, RecurringDebtResolver::byText).stream()
                .flatMap(lines -> split(lines, RecurringDebtResolver::byAmount).stream())
                .toList();
    }

    /**
     * Só separa o que o extrato prova: nos meses recentes, todos os grupos
     * aparecem juntos em pelo menos três. Reajuste, cobrança avulsa e troca de
     * texto não passam, e a dívida continua sendo uma.
     */
    private static List<List<Line>> split(List<Line> lines, Function<List<Line>, List<List<Line>>> criterion) {
        YearMonth first = YearMonth.from(lastDay(lines)).minusMonths(SPLIT_MONTHS - 1L);
        List<Line> recent = lines.stream().filter(l -> !YearMonth.from(l.day()).isBefore(first)).toList();
        List<List<Line>> groups = criterion.apply(recent);
        if (groups.size() < 2) return List.of(lines);
        Set<YearMonth> shared = monthsOf(recent);
        groups.forEach(group -> shared.retainAll(monthsOf(group)));
        return shared.size() >= MIN_SHARED_MONTHS ? groups : List.of(lines);
    }

    private static List<List<Line>> byText(List<Line> lines) {
        return List.copyOf(lines.stream().collect(Collectors.groupingBy(
                l -> MerchantKeyExtractor.lightNormalize(l.tx().getDescription()),
                TreeMap::new, Collectors.toList())).values());
    }

    /** Um degrau maior que a variação tolerada entre valores vizinhos abre outro grupo. */
    private static List<List<Line>> byAmount(List<Line> lines) {
        List<List<Line>> groups = new ArrayList<>();
        BigDecimal previous = null;
        for (Line line : lines.stream().sorted(Comparator.comparing(RecurringDebtResolver::charged)).toList()) {
            BigDecimal amount = charged(line);
            if (previous == null
                    || amount.subtract(previous).compareTo(amount.multiply(SAME_AMOUNT_RATIO)) > 0) {
                groups.add(new ArrayList<>());
            }
            groups.get(groups.size() - 1).add(line);
            previous = amount;
        }
        return groups;
    }

    private static Set<YearMonth> monthsOf(List<Line> lines) {
        return lines.stream().map(l -> YearMonth.from(l.day())).collect(Collectors.toCollection(HashSet::new));
    }

    private static BigDecimal charged(Line line) {
        return line.tx().getAmount().abs();
    }

    /**
     * Agendamento à mão sem lançamento: o nome diz o que é. A chave só acrescenta
     * quando veio de outro texto; tirada do nome, ela é um pedaço dele e perde o
     * contexto ("prestacao", de "Prestação de serviços").
     */
    private static boolean scheduledIsDebt(RecurringSeries series) {
        String name = series.getDisplayName();
        String key = series.getMerchantKey();
        return DebtClassifier.classify(name).isDebt()
                || (!key.equals(MerchantKeyExtractor.deriveKey(name)) && DebtClassifier.classify(key).isDebt());
    }

    /** Nome que é só uma linha antiga do extrato não prova nada sobre hoje. */
    private static boolean nameIsDebt(RecurringSeries series, List<BankTransaction> linked) {
        DebtClassifier.DebtSignal name = DebtClassifier.classify(series.getDisplayName());
        return name.isDebt() && name.installment() == null
                && linked.stream().noneMatch(tx -> MerchantKeyExtractor.lightNormalize(tx.getDescription())
                        .equals(MerchantKeyExtractor.lightNormalize(series.getDisplayName())));
    }

    /**
     * A série seguiu por dois vencimentos sem nenhuma linha desta dívida: o
     * mínimo que voltou a ser fatura cheia, o contrato trocado por outro. É a
     * régua com que a varredura desativa uma série parada.
     */
    private static boolean leftBehind(Rhythm rhythm, List<Line> lines, List<Line> counted) {
        LocalDate due = rhythm.dueAfter(lastDay(lines));
        if (due != null) due = rhythm.dueAfter(due);
        return due != null && !due.isAfter(lastDay(counted));
    }

    /**
     * Os vencimentos das parcelas que o extrato não mostra pagas. O extrato pode
     * começar no meio, então as anteriores à menor vista estão pagas. O plano
     * está na última parcela paga no prazo, e o buraco antes dela é falha do
     * extrato; a parcela adiantada não quita as do meio.
     */
    private static List<LocalDate> owedInstallments(Rhythm rhythm, List<Line> lines) {
        Set<Integer> seen = lines.stream().map(Line::number).collect(Collectors.toSet());
        TreeMap<Integer, LocalDate> onSchedule = onSchedule(lines);
        int reached = onSchedule.lastKey();
        YearMonth last = InstallmentCalendar.monthOf(onSchedule, reached);
        List<LocalDate> owed = new ArrayList<>();
        for (int number = reached + 1; number <= lines.get(0).total(); number++) {
            LocalDate due = InstallmentCalendar.dayIn(last.plusMonths(number - reached), rhythm.anchorDay());
            if (rhythm.endsAt() != null && due.isAfter(rhythm.endsAt())) break;
            if (!seen.contains(number)) owed.add(due);
        }
        return owed;
    }

    /**
     * As parcelas até onde o plano chegou, com o dia de cada uma. Depois de um
     * buraco, a que caiu antes do mês que a sequência esperava foi adiantada e
     * fica de fora.
     */
    private static TreeMap<Integer, LocalDate> onSchedule(List<Line> lines) {
        TreeMap<Integer, LocalDate> paidOn = lines.stream().collect(Collectors.toMap(Line::number, Line::day,
                (a, b) -> a.isAfter(b) ? a : b, TreeMap::new));
        int reached = paidOn.firstKey();
        for (int number : List.copyOf(paidOn.tailMap(reached, false).keySet())) {
            YearMonth expected = InstallmentCalendar.monthOf(paidOn, reached).plusMonths(number - reached);
            if (number > reached + 1 && InstallmentCalendar.monthOf(paidOn, number).isBefore(expected)) {
                paidOn.remove(number);
            } else {
                reached = number;
            }
        }
        return paidOn;
    }

    /** Dívida sem número de parcela: vence a cada ciclo, até o fim da janela. */
    private static List<LocalDate> dueDates(Rhythm rhythm, LocalDate first, LocalDate from, LocalDate to) {
        List<LocalDate> dates = new ArrayList<>();
        for (LocalDate due = first; due != null && !due.isAfter(to);
             due = rhythm.dueAfter(due)) {
            if (!due.isBefore(from)) dates.add(due);
        }
        return dates;
    }

    private static List<LocalDate> until(List<LocalDate> dates, LocalDate to) {
        return dates.stream().filter(d -> !d.isAfter(to)).toList();
    }

    /**
     * O valor da série é o que a pessoa informou para esta dívida? Editar só o
     * dia também passa a série para ela, com o valor que a varredura tinha
     * posto, e esse é sempre o de uma cobrança: o de outra linha não é o desta
     * dívida, e o de uma parcela antiga não é o da próxima.
     */
    private static boolean amountIsGiven(RecurringSeries series, List<Line> lines, List<BankTransaction> linked) {
        if (series.getSource() != RecurringSeries.Source.USER) return false;
        Set<UUID> own = lines.get(0).number() != null ? Set.of()
                : lines.stream().map(l -> l.tx().getId()).collect(Collectors.toSet());
        return linked.stream().filter(tx -> !own.contains(tx.getId()))
                .noneMatch(tx -> tx.getAmount().abs().compareTo(series.getExpectedAmount().abs()) == 0);
    }

    /**
     * O valor pelo extrato. O plano numerado segue a última parcela, como na
     * projeção. Sem número, o valor da série serve quando ela é só esta dívida;
     * misturada, vale a mediana das cobranças recentes da dívida.
     */
    private static BigDecimal amountOf(RecurringSeries series, List<Line> lines, int whole) {
        if (lines.get(0).number() != null) return latestInstallment(lines);
        if (lines.size() == whole) return series.getExpectedAmount().abs();
        List<BigDecimal> recent = lines.stream()
                .sorted(Comparator.comparing(Line::day).reversed()
                        .thenComparing(l -> l.tx().getAmount()))
                .limit(RECENT_AMOUNTS)
                .map(RecurringDebtResolver::charged).sorted().toList();
        return recent.get(recent.size() / 2);
    }

    private static BigDecimal latestInstallment(List<Line> lines) {
        int reached = onSchedule(lines).lastKey();
        return lines.stream().filter(l -> l.number() == reached)
                .max(Comparator.comparing(Line::day)).map(RecurringDebtResolver::charged).orElseThrow();
    }

    private static LocalDate lastDay(List<Line> lines) {
        return lines.stream().map(Line::day).max(Comparator.naturalOrder()).orElseThrow();
    }

    private Map<UUID, List<BankTransaction>> linkedTransactions(List<RecurringSeries> series,
                                                                List<BankTransaction> statement) {
        Map<UUID, List<BankTransaction>> linked = new HashMap<>();
        if (series.isEmpty()) return linked;
        Map<UUID, BankTransaction> byId = statement.stream()
                .collect(Collectors.toMap(BankTransaction::getId, Function.identity()));
        for (RecurringSeriesLink link : linkRepository.findAllBySeriesIdIn(
                series.stream().map(RecurringSeries::getId).toList())) {
            BankTransaction tx = byId.get(link.getBankTransactionId());
            if (tx != null) linked.computeIfAbsent(link.getSeriesId(), id -> new ArrayList<>()).add(tx);
        }
        return linked;
    }
}
