package br.com.economize.service.recurrence;

import br.com.economize.model.BankTransaction;
import br.com.economize.model.RecurringSeries;
import br.com.economize.model.RecurringSeriesLink;
import br.com.economize.repository.BankTransactionRepository;
import br.com.economize.repository.RecurringSeriesLinkRepository;
import br.com.economize.repository.RecurringSeriesRepository;
import br.com.economize.service.statement.category.DebtClassifier;
import br.com.economize.service.statement.category.DebtClassifier.DebtKind;
import br.com.economize.service.statement.category.DebtClassifier.DebtSignal;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Que dívida é cada despesa recorrente, e até quando ela vai.
 *
 * <p>A série não sabe responder sozinha: o {@code displayName} é o descritivo da
 * primeira detecção (ou o nome que a pessoa escolheu), e o
 * {@code expectedAmount} pode ser uma mediana. Quem sabe é a <b>última
 * transação vinculada</b> — é ela que diz "parcela 10/12". Este é o único lugar
 * que faz essa ligação; quem precisa saber se uma recorrência é dívida, quando
 * acaba ou se já foi contada por outro caminho pergunta aqui, em vez de comparar
 * nome e valor.
 */
@Component
@RequiredArgsConstructor
public class RecurringDebtResolver {

    private final RecurringSeriesRepository seriesRepository;
    private final RecurringSeriesLinkRepository linkRepository;
    private final BankTransactionRepository bankTransactionRepository;

    /**
     * @param kind            o tipo de dívida; NONE quando a despesa não é dívida
     * @param merchantKey     a chave da série
     * @param linked          há transação vinculada; falso no agendamento à mão
     *                        que ainda não conciliou nada
     * @param installmentKeys a identidade do parcelamento, comparável com
     *                        {@link #installmentKey}; vazia sem "N/M"
     * @param remaining       parcelas que faltam; nulo quando o extrato não diz
     * @param lastDue         o vencimento da última parcela; nulo sem fim conhecido
     */
    public record RecurringDebt(DebtKind kind, String merchantKey, boolean linked,
                                Set<String> installmentKeys, Integer remaining, LocalDate lastDue) {

        /** O vencimento ainda pertence à dívida, ou já passou da última parcela? */
        public boolean owes(LocalDate dueDate) {
            return lastDue == null || !dueDate.isAfter(lastDue);
        }
    }

    /** As séries de despesa em uso que são dívida, pelo id da série. */
    public Map<UUID, RecurringDebt> debtsOf(UUID userId) {
        List<RecurringSeries> series = seriesRepository.findAllByUserId(userId).stream()
                .filter(s -> s.getFlow() == RecurringSeries.Flow.EXPENSE)
                .filter(s -> s.isActive() && !s.isDismissed())
                .toList();
        if (series.isEmpty()) return Map.of();

        Map<UUID, List<BankTransaction>> linked = linkedTransactions(userId, series);
        Map<UUID, RecurringDebt> debts = new HashMap<>();
        for (RecurringSeries s : series) {
            RecurringDebt debt = resolve(s, linked.getOrDefault(s.getId(), List.of()));
            if (debt.kind() != DebtKind.NONE) debts.put(s.getId(), debt);
        }
        return debts;
    }

    /**
     * Identidade de um parcelamento: estabelecimento + total de parcelas, a mesma
     * que a projeção de parcelas usa para agrupar o extrato.
     */
    public static String installmentKey(String description, int total) {
        return MerchantKeyExtractor.deriveKey(description) + "#" + total;
    }

    private RecurringDebt resolve(RecurringSeries series, List<BankTransaction> linked) {
        // Linha descartada, estornada ou interna não é parcela paga
        BankTransaction latest = linked.stream()
                .filter(BankTransaction::countsInTotals)
                .max(Comparator.comparing(BankTransaction::getDate))
                .orElse(null);
        if (latest == null) {
            // Vínculos só com linhas que não contam: nada foi cobrado de fato
            DebtKind kind = linked.isEmpty() ? kindOf(null, series) : DebtKind.NONE;
            return new RecurringDebt(kind, series.getMerchantKey(), !linked.isEmpty(), Set.of(), null, null);
        }

        DebtSignal signal = DebtClassifier.classify(latest.getDescription());
        Integer remaining = signal.remaining();
        // O apelido entra ao lado do descritivo porque é ele que a projeção mostra
        Set<String> keys = remaining == null ? Set.of()
                : Stream.of(latest.getDescription(), latest.displayDescription())
                .map(d -> installmentKey(d, signal.total()))
                .collect(Collectors.toUnmodifiableSet());
        return new RecurringDebt(kindOf(signal, series), series.getMerchantKey(), true,
                keys, remaining, lastDue(series, latest, remaining));
    }

    /**
     * O extrato manda; o nome e a chave da série cobrem o descritivo que não diz
     * o que é ("Deb Aut 0001", renomeado para "Financiamento").
     */
    private static DebtKind kindOf(DebtSignal latest, RecurringSeries series) {
        if (latest != null && latest.isDebt()) return latest.kind();
        DebtSignal name = DebtClassifier.classify(series.getDisplayName());
        return name.isDebt() ? name.kind() : DebtClassifier.classify(series.getMerchantKey()).kind();
    }

    /** Anda pela mesma corrente de vencimentos da listagem, uma vez por parcela. */
    private static LocalDate lastDue(RecurringSeries series, BankTransaction latest, Integer remaining) {
        if (remaining == null) return null;
        LocalDate due = latest.getDate().atZoneSameInstant(ZoneOffset.UTC).toLocalDate();
        for (int i = 0; i < remaining && due != null; i++) {
            due = RecurringSeriesService.dueAfter(series, due);
        }
        return due;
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
