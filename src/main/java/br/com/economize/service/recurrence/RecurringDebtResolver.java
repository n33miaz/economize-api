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
        BigDecimal seriesAmount = series.getExpectedAmount().abs();
        if (linked.isEmpty()) {
            return scheduledIsDebt(series)
                    ? List.of(new RecurringDebt(series.getMerchantKey(), false, Set.of(), seriesAmount,
                            dueDates(series, RecurringSeriesService.nextDueDate(series), from, to)))
                    : List.of();
        }

        // Linha descartada, estornada ou interna não é parcela paga
        List<Line> counted = linked.stream().filter(BankTransaction::countsInTotals).map(Line::of).toList();
        if (counted.isEmpty()) return List.of();
        List<Line> debtLines = counted.stream().filter(Line::debt).toList();
        // O extrato não diz o que é ("Deb Aut 0001"): vale o nome dado à série
        if (debtLines.isEmpty() && nameIsDebt(series, linked)) debtLines = counted;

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
            // A cobrança que veio sem número também mostra que o plano segue vivo
            if (leftBehind(series, Stream.concat(lines.stream(), unnumbered.stream()).toList(), counted)) continue;
            List<LocalDate> owed = owedInstallments(series, lines, plan.getKey());
            YearMonth end = YearMonth.from(owed.isEmpty() ? lastDay(lines) : owed.get(owed.size() - 1));
            // Sem número, só é outra dívida o que veio depois do fim do plano
            unnumbered = unnumbered.stream().filter(l -> YearMonth.from(l.day()).isAfter(end)).toList();
            Set<String> own = keys.stream().filter(k -> k.endsWith("#" + plan.getKey()))
                    .collect(Collectors.toUnmodifiableSet());
            debts.add(new RecurringDebt(series.getMerchantKey(), true, own,
                    amountOf(lines, counted, seriesAmount),
                    owed.stream().filter(d -> !d.isBefore(from) && !d.isAfter(to)).toList()));
        }
        if (!unnumbered.isEmpty() && !leftBehind(series, unnumbered, counted)) {
            debts.add(new RecurringDebt(series.getMerchantKey(), true, keys,
                    amountOf(unnumbered, counted, seriesAmount),
                    dueDates(series, RecurringSeriesService.dueAfter(series, lastDay(unnumbered)), from, to)));
        }
        return debts;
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
    private static boolean leftBehind(RecurringSeries series, List<Line> lines, List<Line> counted) {
        LocalDate due = RecurringSeriesService.dueAfter(series, lastDay(lines));
        if (due != null) due = RecurringSeriesService.dueAfter(series, due);
        return due != null && !due.isAfter(lastDay(counted));
    }

    /**
     * Os vencimentos das parcelas que o extrato não mostra pagas. O extrato pode
     * começar no meio, então as anteriores à menor vista estão pagas. O plano
     * está no fim da sequência que parte dela; a parcela vista além de um buraco
     * foi adiantada, e não quita as do meio.
     */
    private static List<LocalDate> owedInstallments(RecurringSeries series, List<Line> lines, int total) {
        Set<Integer> seen = lines.stream().map(Line::number).collect(Collectors.toSet());
        int current = lines.stream().mapToInt(Line::number).min().orElseThrow();
        while (seen.contains(current + 1)) current++;
        int reached = current;
        LocalDate due = lastDay(lines.stream().filter(l -> l.number() <= reached).toList());
        List<LocalDate> owed = new ArrayList<>();
        for (int number = reached + 1; number <= total; number++) {
            due = RecurringSeriesService.dueAfter(series, due);
            if (due == null) break;
            if (!seen.contains(number)) owed.add(due);
        }
        return owed;
    }

    /** Dívida sem número de parcela: vence a cada ciclo, até o fim da janela. */
    private static List<LocalDate> dueDates(RecurringSeries series, LocalDate first, LocalDate from, LocalDate to) {
        List<LocalDate> dates = new ArrayList<>();
        for (LocalDate due = first; due != null && !due.isAfter(to);
             due = RecurringSeriesService.dueAfter(series, due)) {
            if (!due.isBefore(from)) dates.add(due);
        }
        return dates;
    }

    /**
     * O valor da série serve quando ela é só esta dívida (e respeita o que a
     * pessoa editou); misturada, vale a mediana das cobranças recentes da dívida.
     */
    private static BigDecimal amountOf(List<Line> lines, List<Line> counted, BigDecimal seriesAmount) {
        if (lines.size() == counted.size()) return seriesAmount;
        List<BigDecimal> recent = lines.stream()
                .sorted(Comparator.comparing(Line::day).reversed()
                        .thenComparing(l -> l.tx().getAmount()))
                .limit(RECENT_AMOUNTS)
                .map(l -> l.tx().getAmount().abs()).sorted().toList();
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
