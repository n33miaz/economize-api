package br.com.economize.service.statement.parser;

import java.math.BigDecimal;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * O valor de uma linha de extrato em texto e onde ele começa: o que vem antes
 * é a descrição.
 *
 * <p>O valor é um pedaço inteiro da linha, de branco a branco, lido pelo
 * {@link AmountReader}. Vence o primeiro com centavos, com {@code R$} ou com
 * sinal de menos; um número inteiro solto só vale quando a linha não tem outro.
 *
 * <p>A linha é percorrida uma vez, da esquerda para a direita: o custo é linear
 * no tamanho dela.
 */
record TextAmount(int start, BigDecimal value) {

    /**
     * O cifrão com o que pode vir em volta. O menos separado do cifrão é o
     * sinal; o "+" separado não muda nada e segue na descrição.
     */
    private static final Pattern CURRENCY = Pattern.compile(
            "(?:-[\\s\\h]*+|\\+)?+R\\$[\\s\\h]*+(?:[+-][\\s\\h]++)?+");

    /**
     * As escritas aceitas, já sem os brancos. O teto de 15 dígitos é o que a
     * coluna do banco guarda: corrida maior (linha digitável) é descrição.
     */
    private static final Pattern WRITTEN = Pattern.compile("[+-]?(?:R\\$)?[+-]?(?:"
            + "\\d{1,3}(?:\\.\\d{3}){1,4}(?:,\\d{1,2})?"
            + "|\\d{1,3}(?:,\\d{3}){1,4}\\.\\d{1,2}"
            + "|\\d{0,15},\\d{1,2}"
            + "|\\d{0,15}\\.\\d{1,4}"
            + "|\\d{1,15})[+-]?");

    private static final Pattern BLANKS = Pattern.compile("[\\s\\h]+");
    private static final Pattern FIRST_GROUP = Pattern.compile("[+-]?[1-9]\\d{0,2}");
    private static final Pattern NEXT_GROUP = Pattern.compile("\\d{3}(?:[.,]\\d{1,2})?[+-]?");
    private static final Pattern DECIMAL_COMMA = Pattern.compile("\\d,\\d");

    /**
     * @param from onde a busca começa, logo depois da data
     * @return nulo quando a linha não tem valor nenhum
     * @throws IllegalArgumentException se há algo que é claramente um valor
     *                                  ({@code R$} ou vírgula decimal) e não dá para ler
     */
    static TextAmount find(String line, int from, long lineNumber) {
        Matcher currency = CURRENCY.matcher(line);
        Candidate whole = null;
        String doubt = null;
        int previousStart = from;
        int previousEnd = from;
        for (int start = skipBlanks(line, from); start < line.length(); start = skipBlanks(line, previousEnd)) {
            boolean money = currency.region(start, line.length()).lookingAt();
            int number = money ? currency.end() : start;
            int tokenEnd = tokenEnd(line, number);
            int end = joinThousands(line, number, tokenEnd);
            String written = line.substring(start, end);
            BigDecimal value = read(written);

            if (value != null) {
                boolean first = previousEnd == from;
                boolean column = money || first || line.charAt(start) == '-'
                        || start - previousEnd > 1 || line.charAt(previousEnd) == '\t';
                // o traço numa coluna e o número na outra: sinal ou coluna vazia
                if (hasTab(line, previousEnd, start) && line.substring(previousStart, previousEnd).equals("-")) {
                    throw AmountReader.unreadable(line.substring(previousStart, end), lineNumber);
                }
                if (money && line.charAt(start) == '-' && hasTab(line, start, line.indexOf("R$", start))) {
                    throw AmountReader.unreadable(written, lineNumber);
                }
                // "LOJA 12 345,00": 345 depois de "LOJA 12", ou 12.345
                if (!column && value.scale() > 0 && line.substring(tokenEnd, end).indexOf(' ') >= 0) {
                    throw AmountReader.unreadable(written, lineNumber);
                }
                // "1<tab>234,00": 1, 234 ou 1234
                String split = column && end == tokenEnd ? groupsAcrossTab(line, number, end) : null;
                if (split != null) {
                    if (split.indexOf(',') >= 0 || split.indexOf('.') >= 0) {
                        throw AmountReader.unreadable(line.substring(start, number) + split, lineNumber);
                    }
                    doubt = split;
                }
                Candidate candidate = new Candidate(start, end, value);
                if (money || value.scale() > 0 || line.charAt(start) == '-') {
                    return candidate.withMarker(line, lineNumber);
                }
                if (whole == null) whole = candidate;
            } else if (money || isBrokenNumber(written)) {
                throw AmountReader.unreadable(written, lineNumber);
            } else if (written.contains("R$") || hasDecimalComma(written)) {
                // colado em letras ("MERCADO100,00"): só passa se houver outro valor
                doubt = written;
            }
            previousStart = start;
            previousEnd = end;
        }
        if (doubt != null) throw AmountReader.unreadable(doubt, lineNumber);
        return whole == null ? null : whole.withMarker(line, lineNumber);
    }

    private record Candidate(int start, int end, BigDecimal value) {

        /** "C" ou "D" sozinho logo depois do valor diz o sentido; se contradiz o sinal, não dá para saber. */
        TextAmount withMarker(String line, long lineNumber) {
            int marker = skipBlanks(line, end);
            if (marker >= line.length() || tokenEnd(line, marker) != marker + 1) return new TextAmount(start, value);
            char letter = line.charAt(marker);
            boolean contradicts = letter == 'C' && value.signum() < 0
                    || letter == 'D' && line.substring(start, end).indexOf('+') >= 0;
            if (contradicts) throw AmountReader.unreadable(line.substring(start, marker + 1), lineNumber);
            return new TextAmount(start, letter == 'D' && value.signum() > 0 ? value.negate() : value);
        }
    }

    private static BigDecimal read(String written) {
        char c = written.charAt(0);
        if (Character.isLetter(c) && c != 'R') return null;
        String text = written.chars().anyMatch(i -> isBlank((char) i)) ? BLANKS.matcher(written).replaceAll("") : written;
        return WRITTEN.matcher(text).matches() ? AmountReader.parse(text) : null;
    }

    /** Vírgula decimal sem letra em volta é número, ainda que malformado; "100,00D" também. */
    private static boolean isBrokenNumber(String written) {
        if (!hasDecimalComma(written)) return false;
        char last = written.charAt(written.length() - 1);
        int end = last == 'C' || last == 'D' ? written.length() - 1 : written.length();
        return written.chars().limit(end).noneMatch(Character::isLetter);
    }

    /** Percentual não é dinheiro: "TAXA 2,5%" é descrição. */
    private static boolean hasDecimalComma(String written) {
        return written.indexOf('%') < 0 && DECIMAL_COMMA.matcher(written).find();
    }

    /** "1 234 567,89": o milhar separado por um só espaço, que nunca é tabulação. */
    private static int joinThousands(String line, int start, int firstEnd) {
        if (firstEnd - start > 4 || !FIRST_GROUP.matcher(line.substring(start, firstEnd)).matches()) return firstEnd;
        int end = firstEnd;
        while (end < line.length() && line.charAt(end) != '\t') {
            int next = tokenEnd(line, end + 1);
            if (next - end > 8 || !NEXT_GROUP.matcher(line.substring(end + 1, next)).matches()) break;
            boolean last = next - end > 4;
            end = next;
            if (last) break;
        }
        return end;
    }

    /** Os dois lados de uma tabulação que poderiam ser um número só, ou nulo. */
    private static String groupsAcrossTab(String line, int start, int end) {
        if (end - start > 4 || end >= line.length() || line.charAt(end) != '\t'
                || !FIRST_GROUP.matcher(line.substring(start, end)).matches()) return null;
        int next = tokenEnd(line, end + 1);
        return NEXT_GROUP.matcher(line.substring(end + 1, next)).matches() ? line.substring(start, next) : null;
    }

    private static boolean hasTab(String line, int start, int end) {
        for (int i = start; i < end; i++) {
            if (line.charAt(i) == '\t') return true;
        }
        return false;
    }

    private static int skipBlanks(String line, int from) {
        int i = from;
        while (i < line.length() && isBlank(line.charAt(i))) i++;
        return i;
    }

    private static int tokenEnd(String line, int from) {
        int i = from;
        while (i < line.length() && !isBlank(line.charAt(i))) i++;
        return i;
    }

    /** Inclui o espaço não-quebrável, que alguns extratos põem depois do "R$". */
    private static boolean isBlank(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }
}
