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
 * <p>É claramente um valor ({@link #looksLikeAmount}) o que tem vírgula decimal
 * ou duas casas depois do ponto, e não é percentual. O que é claramente um valor
 * e não dá para ler recusa o arquivo.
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
    private static final Pattern NEXT_GROUP = Pattern.compile("\\d{3}(?:[.,]\\d{1,2})?[+-]?[CD]?");
    private static final int NEXT_GROUP_MAX = 8;

    /** O ponto pede duas casas, e no fim do número: "1.0.2" e "05.03.2026" não são valor. */
    private static final Pattern DECIMALS = Pattern.compile("\\d(?:,\\d|\\.\\d{2}(?!\\.?\\d))");
    private static final Pattern CENTS_AT_THE_END = Pattern.compile("[.,]\\d{2}[+-]?\\z");

    /**
     * O pedaço que começa num número com centavos, e não numa palavra. Uma data
     * ou um código ("05.03.26", "12.34-5") não casam.
     */
    private static final Pattern STARTS_WITH_CENTS = Pattern.compile(
            "[^\\p{L}\\d]*+(?:R\\$[^\\p{L}\\d]*+)?+(?:\\d{1,3}(?:[.,]\\d{3})++|\\d++)[.,]\\d{2}(?![.,/-]?\\d)");
    private static final Pattern MARKED_WHOLE = Pattern.compile("[+-]?\\d[\\d.,\\s\\h]*+[+-]?[CD]");

    /**
     * @param from onde a busca começa, logo depois da data
     * @return nulo quando a linha não tem valor nenhum
     * @throws IllegalArgumentException se há algo que é claramente um valor
     *                                  e não dá para ler, ou que tem duas leituras
     */
    static TextAmount find(String line, int from, long lineNumber) {
        Matcher currency = CURRENCY.matcher(line);
        int lastDigit = lastDigit(line, from);
        Candidate whole = null;
        boolean wholeIsClear = false;
        String doubt = null;
        int previousStart = from;
        int previousEnd = from;
        // depois do último dígito não há valor nem marca que ainda não tenha sido vista
        for (int start = skipBlanks(line, from); start <= lastDigit; start = skipBlanks(line, previousEnd)) {
            boolean money = currency.region(start, line.length()).lookingAt();
            int number = money ? currency.end() : skipLooseDash(line, start);
            int tokenEnd = tokenEnd(line, number);
            int end = joinThousands(line, number, tokenEnd);
            Candidate candidate = read(line, start, end);

            if (candidate == null && !money && number > start) {
                // traço sem número depois é descrição
                previousStart = start;
                previousEnd = start + 1;
                continue;
            }
            if (candidate != null) {
                // "- +100,00", "- 100,00-", e o traço numa coluna com o número na outra
                boolean afterDash = line.substring(previousStart, previousEnd).equals("-");
                if (afterDash && (line.charAt(start) != '-' || hasTab(line, previousEnd, start))) {
                    throw AmountReader.unreadable(line.substring(previousStart, end), lineNumber);
                }
                if (hasTabAfterDash(line, start, number)) {
                    throw AmountReader.unreadable(line.substring(start, end), lineNumber);
                }
                boolean cents = candidate.value.scale() > 0;
                boolean signed = line.charAt(start) == '-' || line.charAt(start) == '+';
                boolean column = money || previousEnd == from || signed
                        || start - previousEnd > 1 || line.charAt(previousEnd) == '\t';
                // "LOJA 12 345,00": 345 depois de "LOJA 12", ou 12.345
                if (!column && line.substring(tokenEnd, end).indexOf(' ') >= 0) {
                    doubt = line.substring(start, end);
                    if (cents) throw AmountReader.unreadable(doubt, lineNumber);
                }
                // "1<tab>234,00": 1, 234 ou 1234
                String split = column && end == tokenEnd ? groupsAcrossTab(line, number, end) : null;
                if (split != null) {
                    if (split.indexOf(',') >= 0 || split.indexOf('.') >= 0) {
                        throw AmountReader.unreadable(line.substring(start, number) + split, lineNumber);
                    }
                    doubt = split;
                }
                if (money || cents || line.charAt(start) == '-') return candidate.withMarker(line, lineNumber);
                if (whole == null) {
                    whole = candidate;
                    wholeIsClear = column || !Character.isDigit(line.charAt(end - 1));
                } else if (!wholeIsClear && previousStart == whole.start) {
                    // "LOJA 12 1500": 12 ou 1500
                    doubt = line.substring(whole.start, end);
                }
            } else if (money) {
                String after = line.substring(number, tokenEnd);
                if (hasDigit(after) || tokenEnd <= lastDigit && isPlaceholder(line, number, after)) {
                    throw AmountReader.unreadable(line.substring(start, end), lineNumber);
                }
                // "valores em R$": sem número depois, o cifrão é texto
                end = tokenEnd(line, start);
            } else {
                String written = line.substring(start, end);
                if (isBrokenAmount(written)) throw AmountReader.unreadable(written, lineNumber);
                // dentro de uma palavra ("MERCADO100,00", "BLOCO 12D"): só passa se houver outro valor
                if (looksLikeAmount(written) || MARKED_WHOLE.matcher(written).matches()
                        || hasCurrencyOfNumber(line, start, end)) {
                    doubt = written;
                }
            }
            previousStart = start;
            previousEnd = end;
        }
        if (doubt != null) throw AmountReader.unreadable(doubt, lineNumber);
        return whole == null ? null : whole.withMarker(line, lineNumber);
    }

    /** @param attached o "C" ou "D" colado no número, ou zero */
    private record Candidate(int start, int end, BigDecimal value, char attached) {

        /** "C" ou "D" logo depois do valor diz o sentido; se contradiz o sinal, não dá para saber. */
        TextAmount withMarker(String line, long lineNumber) {
            int next = skipBlanks(line, end);
            char separate = next < line.length() && tokenEnd(line, next) == next + 1 ? line.charAt(next) : 0;
            boolean marked = separate == 'C' || separate == 'D';
            char letter = attached == 0 ? separate : attached;
            boolean contradicts = letter == 'C' && value.signum() < 0
                    || letter == 'D' && line.substring(start, end).indexOf('+') >= 0
                    || marked && separate != letter;
            if (contradicts) {
                throw AmountReader.unreadable(line.substring(start, marked ? next + 1 : end), lineNumber);
            }
            return new TextAmount(start, letter == 'D' && value.signum() > 0 ? value.negate() : value);
        }
    }

    /** @return nulo quando o pedaço da linha não é um valor */
    private static Candidate read(String line, int start, int end) {
        char first = line.charAt(start);
        if (Character.isLetter(first) && first != 'R') return null;
        String written = line.substring(start, end);
        String text = written.chars().anyMatch(i -> isBlank((char) i)) ? BLANKS.matcher(written).replaceAll("") : written;
        char last = text.charAt(text.length() - 1);
        char attached = 0;
        if (last == 'C' || last == 'D') {
            text = text.substring(0, text.length() - 1);
            // "100D" também é bloco, apartamento, modelo
            if (!CENTS_AT_THE_END.matcher(text).find()) return null;
            attached = last;
        }
        BigDecimal value = WRITTEN.matcher(text).matches() ? AmountReader.parse(text) : null;
        return value == null ? null : new Candidate(start, end, value, attached);
    }

    /** Percentual não é dinheiro: "TAXA 2,5%" é descrição. */
    private static boolean looksLikeAmount(String written) {
        return written.indexOf('%') < 0 && DECIMALS.matcher(written).find();
    }

    /** O valor malformado que não é parte de uma palavra nem um código. */
    private static boolean isBrokenAmount(String written) {
        if (!looksLikeAmount(written)) return false;
        char last = written.charAt(written.length() - 1);
        int end = last == 'C' || last == 'D' ? written.length() - 1 : written.length();
        return STARTS_WITH_CENTS.matcher(written).lookingAt()
                || written.indexOf(',') >= 0 && written.chars().limit(end).noneMatch(Character::isLetter);
    }

    /** "(R$100)", "SALDO:R$ 100": o cifrão no meio do pedaço, com o número nele ou no seguinte. */
    private static boolean hasCurrencyOfNumber(String line, int start, int end) {
        int sign = line.substring(start, end).lastIndexOf("R$");
        if (sign < 0) return false;
        int after = start + sign + 2;
        if (after < end) return hasDigit(line.substring(after, end));
        int next = skipBlanks(line, end);
        return hasDigit(line.substring(next, tokenEnd(line, next)));
    }

    /** "R$ -- 900,00": o valor ficou em branco, e o número adiante é de outra coluna. */
    private static boolean isPlaceholder(String line, int number, String after) {
        return (isBlank(line.charAt(number - 1)) || after.startsWith("-"))
                && after.chars().noneMatch(Character::isLetter);
    }

    /** O traço sozinho é o sinal do que vem depois dos brancos. */
    private static int skipLooseDash(String line, int start) {
        if (line.charAt(start) != '-' || start + 1 >= line.length() || !isBlank(line.charAt(start + 1))) return start;
        int next = skipBlanks(line, start + 1);
        return next < line.length() ? next : start;
    }

    /** O traço numa coluna e o número, ou o cifrão, na outra: sinal ou coluna vazia. */
    private static boolean hasTabAfterDash(String line, int start, int number) {
        for (int i = start; i < number; i++) {
            if (line.charAt(i) == '-' && hasTab(line, i + 1, skipBlanks(line, i + 1))) return true;
        }
        return false;
    }

    private static boolean hasDigit(String text) {
        return text.chars().anyMatch(Character::isDigit);
    }

    private static int lastDigit(String line, int from) {
        int i = line.length() - 1;
        while (i >= from && !Character.isDigit(line.charAt(i))) i--;
        return i >= from ? i : -1;
    }

    /** "1 234 567,89": o milhar separado por um só espaço, que nunca é tabulação. */
    private static int joinThousands(String line, int start, int firstEnd) {
        if (firstEnd - start > 4 || !FIRST_GROUP.matcher(line.substring(start, firstEnd)).matches()) return firstEnd;
        int end = firstEnd;
        while (end < line.length() && line.charAt(end) != '\t') {
            int next = tokenEnd(line, end + 1);
            if (next - end - 1 > NEXT_GROUP_MAX || !NEXT_GROUP.matcher(line.substring(end + 1, next)).matches()) break;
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
