package br.com.economize.service.statement.parser;

import java.math.BigDecimal;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * O valor de uma linha de extrato em texto e onde ele começa: o que vem antes
 * é a descrição.
 *
 * <p>Uma regra só, em três passos. A linha é percorrida da esquerda para a
 * direita e cada valor escrito é <b>listado</b>, com o sinal, o cifrão e a marca
 * de débito ou crédito dele. Cada um é <b>classificado</b> pelo que está escrito,
 * nunca pela posição ({@link Kind}). E o primeiro claro <b>decide</b>; sem
 * nenhum, vale o número solto se for um só. Na dúvida o arquivo é recusado: um
 * valor lido errado ficaria nas contas sem ninguém ver.
 */
record TextAmount(int start, BigDecimal value) {

    private enum Kind {
        /** Sinal, marca, cifrão ou duas casas decimais. */
        CLEAR,
        /** A pista é fraca ("- 12", "D 12", "2,5"): só vale sem outro número depois. */
        WEAK,
        /** Inteiro solto: valor ou parte da descrição. */
        BARE,
        /** Parece um valor dentro de um código: só passa se a linha tiver um claro. */
        DOUBT,
        /** É um valor e não dá para ler, ou tem duas leituras. */
        BROKEN,
        TEXT
    }

    private record Written(int start, int end, Kind kind, BigDecimal value) {
    }

    /** O traço solto e o cifrão, com o sinal de um lado ou do outro dele. */
    private static final Pattern LEAD = Pattern.compile(
            "(?:-[\\s\\h]++(?!-)|[+-](?=R\\$))?+(?:R\\$[\\s\\h]*+(?:[+-][\\s\\h]++)?+)?+");
    private static final Pattern TAB_AFTER_DASH = Pattern.compile("-[\\s\\h]*\\t");
    /**
     * "100,00 -": o sinal do valor. Antes de outro número pode ser do saldo, e
     * antes de uma palavra é descrição.
     */
    private static final Pattern DASH_AFTER = Pattern.compile(
            "[\\h&&[^\\t]]-(?:[\\s\\h]*+(?:[CD](?![^\\s\\h])|R\\$(?![\\h&&[^\\t]]*+[+-]?\\d)|$)"
                    + "|[\\s\\h]++(R\\$|[^\\p{L}]))");
    private static final Pattern BLANKS = Pattern.compile("[\\s\\h]+");

    private static final Pattern FIRST_GROUP = Pattern.compile("[+-]?[1-9]\\d{0,2}");
    private static final Pattern NEXT_GROUP = Pattern.compile("\\d{3}([.,]\\d{1,2})?([+-]?(?:R\\$)?[CD]?)");
    private static final int NEXT_GROUP_MAX = 10;
    private static final int MAX_GROUPS = 5;

    /** O ponto pede duas casas, e no fim do número: "1.0.2" e "05.03.2026" não são valor. */
    private static final Pattern DECIMALS = Pattern.compile("\\d(?:,\\d|\\.\\d{2}(?!\\.?\\d))");
    /** Começa num número com centavos, e não numa palavra, numa data ou num código. */
    private static final Pattern STARTS_WITH_CENTS = Pattern.compile(
            "[^\\p{L}\\d]*+(?:R\\$[^\\p{L}\\d]*+)?+(?:\\d{1,3}(?:[.,]\\d{3})++|\\d++)[.,]\\d{2}(?![.,/-]?\\d)");
    /** Número com sinal fora de forma, traço que não é o do teclado, "D100,00". */
    private static final Pattern MALFORMED = Pattern.compile(
            "[+-](?!\\d\\d\\.\\d\\d\\.\\d)\\d[\\d.,]*+[+-]?"
                    + "|[\\u2212\\u2013\\u2014]\\d[\\d.,]*+|[CD]\\d[\\d.,]*[.,]\\d{2}[+-]?");
    private static final Pattern GLUED_CURRENCY = Pattern.compile("R\\$[^\\p{L}\\d]*+\\d");
    /** "100,", "1.2345" e "D100". */
    private static final Pattern ALMOST_AMOUNT = Pattern.compile("\\d++[.,]\\d*+|[CD]\\d{1,15}+");
    private static final Pattern NUMBER_AHEAD = Pattern.compile("[+-]?[\\s\\h]*+\\d");
    private static final Pattern PHONE = Pattern.compile("\\+\\d{10,}+");

    /**
     * @param from       onde a busca começa, logo depois da data
     * @param amountCell onde começa a célula da coluna de valor, quando o
     *                   cabeçalho do arquivo a nomeia, ou -1
     * @return nulo quando a linha não tem valor nenhum
     * @throws IllegalArgumentException se não dá para saber qual é o valor
     */
    static TextAmount find(String line, int from, int amountCell, long lineNumber) {
        Written chosen = null;
        String doubt = null;
        String conflict = null;
        int lastDigit = line.length() - 1;
        while (lastDigit >= from && !Character.isDigit(line.charAt(lastDigit))) lastDigit--;
        Written previous = new Written(from, from, Kind.TEXT, null);
        for (int start = skipBlanks(line, from); start <= lastDigit; start = skipBlanks(line, previous.end)) {
            Written next = read(line, from, previous, start, amountCell, lastDigit);
            boolean afterWeak = chosen != null && chosen.kind == Kind.WEAK;
            switch (next.kind) {
                case BROKEN -> throw AmountReader.unreadable(line.substring(next.start, next.end), lineNumber);
                case CLEAR -> {
                    if (!afterWeak) return new TextAmount(next.start, next.value);
                    throw AmountReader.unreadable(line.substring(chosen.start, next.end), lineNumber);
                }
                case WEAK, BARE -> {
                    if (chosen == null || next.kind == Kind.WEAK && !afterWeak) {
                        chosen = next;
                        conflict = null;
                    } else if (conflict == null) {
                        conflict = line.substring(chosen.start, next.end);
                    }
                }
                case DOUBT -> doubt = doubt == null ? line.substring(next.start, next.end) : doubt;
                case TEXT -> { }
            }
            previous = next;
        }
        if (doubt != null || conflict != null) {
            throw AmountReader.unreadable(doubt != null ? doubt : conflict, lineNumber);
        }
        return chosen == null ? null : new TextAmount(chosen.start, chosen.value);
    }

    private static Written read(String line, int from, Written previous, int start, int amountCell, int lastDigit) {
        Matcher matcher = LEAD.matcher(line).region(start, line.length());
        int number = matcher.lookingAt() ? matcher.end() : start;
        String lead = BLANKS.matcher(line.substring(start, number)).replaceAll("");
        int end = tokenEnd(line, number);
        String before = line.substring(previous.start, previous.end);
        boolean currencyBefore = before.endsWith("R$")
                && (before.length() == 2 || !Character.isLetter(before.charAt(before.length() - 3)));
        boolean money = lead.contains("$") || currencyBefore;
        boolean debitBefore = before.equals("D");
        char first = line.charAt(number);
        boolean signed = first == '-' || first == '+';

        int groups = groupsEnd(line, number, end, amountCell < 0);
        if (start == amountCell) {
            end = groups;
        } else if (groups > end) {
            String tail = line.substring(lastBlank(line, groups) + 1, groups);
            Matcher group = NEXT_GROUP.matcher(tail);
            boolean decimals = group.matches() && group.group(1) != null;
            boolean currency = money || currencyEnd(line, groups) >= 0;
            boolean clue = currency || signed || !lead.isEmpty() || debitBefore;
            // a pista escrita antes do número diz que ele começa ali
            boolean column = !lead.isEmpty() || signed || currencyBefore || previous.end == from
                    || start - previous.end > 1 || line.charAt(previous.end) == '\t';
            boolean tab = line.substring(end, groups).indexOf('\t') >= 0;
            // "LOJA 12<tab>345,00" são duas colunas; sem pista nenhuma, são inteiros soltos
            boolean apart = tab && !column
                    || !clue && !decimals && group.group(2).isEmpty() && markAt(line, groups) == 0;
            if (!apart) {
                // "-500 900,00" é -500 e o saldo, ou -500.900,00
                if (tab || !column || !currency && (clue || !decimals)) return broken(start, groups);
                end = groups;
            }
        }

        String text = line.substring(number, end);
        char attached = text.charAt(text.length() - 1);
        if (text.length() > 1 && (attached == 'C' || attached == 'D')) text = text.substring(0, text.length() - 1);
        else attached = 0;
        BigDecimal value = PHONE.matcher(text).matches() ? null : AmountReader.parse(lead + text);
        if (value == null) return unreadable(line, start, number, end, lead, text, money, lastDigit);

        int markEnd = end;
        char separate = markAt(line, end);
        if (separate != 0) markEnd = skipBlanks(line, end) + 1;
        int after = skipBlanks(line, markEnd);
        int currencyEnd = currencyEnd(line, markEnd);
        if (currencyEnd >= 0) {
            money = true;
            markEnd = currencyEnd;
            after = skipBlanks(line, currencyEnd);
        }
        // "2,50 %" é taxa
        if (after < line.length() && line.charAt(after) == '%') return new Written(start, end, Kind.TEXT, null);
        boolean cents = value.scale() == 2;
        boolean credit = attached == 'C' || separate == 'C';
        boolean debit = attached == 'D' || separate == 'D' || debitBefore;
        boolean plus = (lead + text).indexOf('+') >= 0;
        boolean foreign = before.endsWith("$") && !currencyBefore;
        // "100D" também é bloco, apartamento, modelo
        if (foreign || attached != 0 && !cents || credit && (debit || value.signum() < 0) || debit && plus
                || TAB_AFTER_DASH.matcher(line).region(start, number).find()) {
            return broken(start, markEnd);
        }
        boolean marked = signed || separate != 0 || text.endsWith("-") || text.endsWith("+");
        // "LOJA 12 D PEDRO": a letra, ou o sinal, seguida de palavra pode ser da descrição
        boolean wordAfter = after < line.length() && Character.isLetter(line.charAt(after))
                && !line.startsWith("R$", after);
        Kind kind;
        if (money || cents || text.endsWith("$") || start == amountCell || marked && !wordAfter) kind = Kind.CLEAR;
        else if (marked || !lead.isEmpty() || debitBefore || value.scale() > 0) kind = Kind.WEAK;
        else kind = Kind.BARE;
        Matcher dash = DASH_AFTER.matcher(line).region(markEnd, line.length());
        if (dash.lookingAt() && (dash.group(1) == null || kind == Kind.CLEAR)) return broken(start, dash.end());
        return new Written(start, markEnd, kind, debit && value.signum() > 0 ? value.negate() : value);
    }

    /** O que está escrito não é um valor inteiro: valor malformado, código ou palavra. */
    private static Written unreadable(String line, int start, int number, int end, String lead, String text,
                                      boolean money, int lastDigit) {
        if (lead.equals("-")) {
            // "- +100,00" e "- 100,00-" têm dois sinais; "- CENTRO" é descrição
            return AmountReader.parse(text) != null
                    ? broken(start, end) : new Written(start, start + 1, Kind.TEXT, null);
        }
        String written = line.substring(number, end);
        if (money && written.chars().anyMatch(Character::isDigit)) return broken(start, end);
        if (!lead.isEmpty()) {
            // "R$ -- 900,00": o valor ficou em branco, e o número adiante é de outra coluna
            boolean placeholder = end <= lastDigit && written.chars().noneMatch(Character::isLetter)
                    && (isBlank(line.charAt(number - 1)) || written.startsWith("-"));
            if (placeholder) return broken(start, end);
            // "valores em R$": sem número depois, o cifrão é texto
            return new Written(start, tokenEnd(line, start), Kind.TEXT, null);
        }
        boolean phone = PHONE.matcher(written).matches();
        boolean percent = written.indexOf('%') >= 0;
        boolean decimals = !percent && DECIMALS.matcher(written).find();
        if (decimals && (STARTS_WITH_CENTS.matcher(written).lookingAt()
                || written.indexOf(',') >= 0 && text.chars().noneMatch(Character::isLetter))
                || !phone && MALFORMED.matcher(written).matches() || GLUED_CURRENCY.matcher(written).find()) {
            return broken(start, end);
        }
        boolean doubt = decimals || ALMOST_AMOUNT.matcher(written).matches() || phone;
        return new Written(start, end, doubt ? Kind.DOUBT : Kind.TEXT, null);
    }

    private static Written broken(int start, int end) {
        return new Written(start, end, Kind.BROKEN, null);
    }

    /** Onde terminam os pedaços, separados por um só branco, que poderiam ser um número só. */
    private static int groupsEnd(String line, int start, int firstEnd, boolean acrossTab) {
        if (firstEnd - start > 4 || !FIRST_GROUP.matcher(line.substring(start, firstEnd)).matches()) return firstEnd;
        int end = firstEnd;
        for (int i = 0; i < MAX_GROUPS && end < line.length() && (acrossTab || line.charAt(end) != '\t'); i++) {
            int next = tokenEnd(line, end + 1);
            if (next - end - 1 > NEXT_GROUP_MAX || !NEXT_GROUP.matcher(line.substring(end + 1, next)).matches()) break;
            boolean last = next - end > 4;
            end = next;
            if (last) break;
        }
        return end;
    }

    /** O "C" ou "D" sozinho logo depois do valor, ou zero. */
    private static char markAt(String line, int end) {
        int next = skipBlanks(line, end);
        if (next >= line.length() || tokenEnd(line, next) != next + 1) return 0;
        char mark = line.charAt(next);
        return mark == 'C' || mark == 'D' ? mark : 0;
    }

    /** "500 R$": onde termina o cifrão, que só é deste valor sem um número logo depois, ou -1. */
    private static int currencyEnd(String line, int end) {
        int next = skipBlanks(line, end);
        if (!line.startsWith("R$", next) || tokenEnd(line, next) != next + 2) return -1;
        int after = skipBlanks(line, next + 2);
        return NUMBER_AHEAD.matcher(line).region(after, line.length()).lookingAt() ? -1 : next + 2;
    }

    private static int lastBlank(String line, int end) {
        int i = end - 1;
        while (!isBlank(line.charAt(i))) i--;
        return i;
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
