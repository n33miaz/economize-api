package br.com.economize.service.recurrence;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * De que mês é cada parcela numerada. O plano cobra uma por mês, e o extrato
 * mostra o dia em que ela caiu: a de novembro pode sair em 31 de outubro. A
 * projeção de parcelas e as dívidas do painel perguntam aqui, para darem o
 * mesmo mês ao mesmo plano.
 */
public final class InstallmentCalendar {

    private InstallmentCalendar() {
    }

    /**
     * O mês da parcela {@code number}: aquele em que ela caiu, a não ser que ela
     * tenha deslizado. Deslizou quando o vencimento mais perto do pagamento, pelo
     * dia de costume das outras parcelas, é o do mês que a sequência esperava.
     * Paga tarde, mas no próprio mês, ou adiantada, vale o mês em que caiu.
     *
     * @param paidOn o dia em que cada parcela vista caiu, com {@code number} entre elas
     */
    public static YearMonth monthOf(Map<Integer, LocalDate> paidOn, int number) {
        Integer previous = null;
        YearMonth month = null;
        for (Map.Entry<Integer, LocalDate> seen : new TreeMap<>(paidOn).headMap(number, true).entrySet()) {
            YearMonth paid = YearMonth.from(seen.getValue());
            YearMonth expected = previous == null ? paid : month.plusMonths(seen.getKey() - previous);
            month = expected.equals(nearestDueMonth(paidOn, seen.getKey())) ? expected : paid;
            previous = seen.getKey();
        }
        return month;
    }

    private static YearMonth nearestDueMonth(Map<Integer, LocalDate> paidOn, int number) {
        LocalDate day = paidOn.get(number);
        YearMonth nearest = YearMonth.from(day);
        List<LocalDate> others = paidOn.entrySet().stream()
                .filter(e -> e.getKey() != number).map(Map.Entry::getValue).distinct().sorted().toList();
        if (others.isEmpty()) return nearest;
        int usualDay = RecurrenceDetectionService.circularAnchor(RecurrenceDetectionService.recentDays(others));
        for (YearMonth month : List.of(nearest.minusMonths(1), nearest.plusMonths(1))) {
            if (distance(day, month, usualDay) < distance(day, nearest, usualDay)) nearest = month;
        }
        return nearest;
    }

    private static long distance(LocalDate day, YearMonth month, int usualDay) {
        return Math.abs(ChronoUnit.DAYS.between(day, dayIn(month, usualDay)));
    }

    /** O dia no mês, ou o último dele quando o mês é mais curto. */
    static LocalDate dayIn(YearMonth month, int day) {
        return month.atDay(Math.min(day, month.lengthOfMonth()));
    }
}
