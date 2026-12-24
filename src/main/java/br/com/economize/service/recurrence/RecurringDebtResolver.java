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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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
 * descritivo da primeira detecção. Este é o único lugar que faz essa ligação.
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

    private final RecurringSeriesRepository seriesRepository;
    private final RecurringSeriesLinkRepository linkRepository;
    private final BankTransactionRepository bankTransactionRepository;

    /**
     * @param merchantKey     a chave da série
     * @param linked          há transação vinculada; falso no agendamento à mão
     *                        que ainda não conciliou nada
     * @param installmentKeys a identidade dos parcelamentos da série, comparável
     *                        com {@link #installmentKey}; vazia sem "N/M"
     * @param amount          quanto a dívida cobra por vencimento
     * @param dueDates        os vencimentos ainda devidos dentro da janela pedida
     */
    public record RecurringDebt(String merchantKey, boolean linked, Set<String> installmentKeys,
                                BigDecimal amount, List<LocalDate> dueDates) {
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

    /** As dívidas das séries de despesa em uso, com o que vence entre as duas datas. */
    public List<RecurringDebt> debtsOf(UUID userId, LocalDate from, LocalDate to) {
        List<RecurringSeries> series = seriesRepository.findAllByUserId(userId).stream()
                .filter(s -> s.getFlow() == RecurringSeries.Flow.EXPENSE)
                .filter(s -> s.isActive() && !s.isDismissed())
                .filter(s -> s.getExpectedAmount() != null)
                .toList();
        if (series.isEmpty()) return List.of();

        Map<UUID, List<BankTransaction>> linked = linkedTransactions(userId, series);
        return series.stream()
                .flatMap(s -> resolve(s, linked.getOrDefault(s.getId(), List.of()), from, to).stream())
                .toList();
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
                    ? List.of(new RecurringDebt(series.getMerchantKey(), false, Set.of(),
                            series.getExpectedAmount().abs(),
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
        Map<Integer, List<Line>> plans = debtLines.stream().filter(l -> l.number() != null)
                .collect(Collectors.groupingBy(Line::total, TreeMap::new, Collectors.toList()));
        // O apelido entra ao lado do descritivo porque é ele que a projeção mostra
        Set<String> keys = plans.values().stream().flatMap(List::stream)
                .flatMap(l -> Stream.of(l.tx().getDescription(), l.tx().displayDescription())
                        .map(d -> installmentKey(d, l.total())))
                .collect(Collectors.toUnmodifiableSet());

        List<RecurringDebt> debts = new ArrayList<>();
        for (Map.Entry<Integer, List<Line>> plan : plans.entrySet()) {
            List<Line> lines = plan.getValue();
            Rhythm rhythm = rhythmOf(series, lines, lines.size() == whole);
            // A cobrança que veio sem número também mostra que o plano segue vivo
            if (leftBehind(rhythm, Stream.concat(lines.stream(), unnumbered.stream()).toList(), counted)) continue;
            List<LocalDate> owed = owedInstallments(rhythm, lines, plan.getKey());
            YearMonth end = YearMonth.from(owed.isEmpty() ? lastDay(lines) : owed.get(owed.size() - 1));
            // Sem número, só é outra dívida o que veio depois do fim do plano
            unnumbered = unnumbered.stream().filter(l -> YearMonth.from(l.day()).isAfter(end)).toList();
            Set<String> own = keys.stream().filter(k -> k.endsWith("#" + plan.getKey()))
                    .collect(Collectors.toUnmodifiableSet());
            debts.add(new RecurringDebt(series.getMerchantKey(), true, own,
                    amountOf(series, lines, lines.size() == whole),
                    owed.stream().filter(d -> !d.isBefore(from) && !d.isAfter(to)).toList()));
        }
        for (List<Line> lines : separateDebts(series, unnumbered)) {
            Rhythm rhythm = rhythmOf(series, lines, lines.size() == whole);
            if (leftBehind(rhythm, lines, counted)) continue;
            debts.add(new RecurringDebt(series.getMerchantKey(), true, keys,
                    amountOf(series, lines, lines.size() == whole),
                    dueDates(rhythm, rhythm.dueAfter(lastDay(lines)), from, to)));
        }
        return debts;
    }

    /**
     * O ritmo da série serve quando ela é só esta dívida ou quando a pessoa a
     * agendou. Misturada, o ritmo sai das linhas da dívida: outro contrato ou as
     * compras na mesma loja não mudam quando ela cobra. IRREGULAR não é ritmo a
     * manter. Plano numerado cobra uma parcela por mês, como na projeção.
     */
    private static Rhythm rhythmOf(RecurringSeries series, List<Line> lines, boolean whole) {
        RecurringSeries.Cadence ofSeries = series.getCadence();
        if (ofSeries != RecurringSeries.Cadence.IRREGULAR
                && (series.getSource() == RecurringSeries.Source.USER || whole)) {
            return Rhythm.of(series);
        }
        List<LocalDate> days = RecurrenceDetectionService.recentDays(
                lines.stream().map(Line::day).distinct().sorted().toList());
        RecurringSeries.Cadence cadence = lines.get(0).number() != null
                ? RecurringSeries.Cadence.MONTHLY
                : unnumberedCadence(ofSeries, days);
        boolean anchored = cadence == RecurringSeries.Cadence.MONTHLY
                || cadence == RecurringSeries.Cadence.QUARTERLY;
        return new Rhythm(cadence, anchored ? (short) RecurrenceDetectionService.circularAnchor(days) : null,
                series.getEndsAt());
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
     * está no fim da sequência que parte dela; a parcela vista além de um buraco
     * foi adiantada, e não quita as do meio.
     */
    private static List<LocalDate> owedInstallments(Rhythm rhythm, List<Line> lines, int total) {
        Set<Integer> seen = lines.stream().map(Line::number).collect(Collectors.toSet());
        int current = lines.stream().mapToInt(Line::number).min().orElseThrow();
        while (seen.contains(current + 1)) current++;
        int reached = current;
        LocalDate due = lastDay(lines.stream().filter(l -> l.number() <= reached).toList());
        List<LocalDate> owed = new ArrayList<>();
        for (int number = reached + 1; number <= total; number++) {
            due = rhythm.dueAfter(due);
            if (due == null) break;
            if (!seen.contains(number)) owed.add(due);
        }
        return owed;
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

    /**
     * O valor da série serve quando ela é só esta dívida (e respeita o que a
     * pessoa editou); misturada, vale a mediana das cobranças recentes da dívida.
     */
    private static BigDecimal amountOf(RecurringSeries series, List<Line> lines, boolean whole) {
        if (whole) return series.getExpectedAmount().abs();
        List<BigDecimal> recent = lines.stream()
                .sorted(Comparator.comparing(Line::day).reversed()
                        .thenComparing(l -> l.tx().getAmount()))
                .limit(RECENT_AMOUNTS)
                .map(RecurringDebtResolver::charged).sorted().toList();
        return recent.get(recent.size() / 2);
    }

    private static LocalDate lastDay(List<Line> lines) {
        return lines.stream().map(Line::day).max(Comparator.naturalOrder()).orElseThrow();
    }

    private Map<UUID, List<BankTransaction>> linkedTransactions(UUID userId, List<RecurringSeries> series) {
        List<RecurringSeriesLink> links = linkRepository.findAllBySeriesIdIn(
                series.stream().map(RecurringSeries::getId).toList());
        if (links.isEmpty()) return Map.of();
        Map<UUID, BankTransaction> byId = bankTransactionRepository.findAllByUserIdAndIdIn(userId,
                        links.stream().map(RecurringSeriesLink::getBankTransactionId).toList()).stream()
                .collect(Collectors.toMap(BankTransaction::getId, Function.identity()));
        return links.stream()
                .filter(link -> byId.containsKey(link.getBankTransactionId()))
                .collect(Collectors.groupingBy(RecurringSeriesLink::getSeriesId,
                        Collectors.mapping(link -> byId.get(link.getBankTransactionId()), Collectors.toList())));
    }
}
