package br.com.economize.service.statement.parser;

import java.math.BigDecimal;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * O valor como os bancos brasileiros escrevem. A forma de um número é conferida
 * só aqui, para CSV, XLSX, TXT e o relatório do Mercado Pago.
 */
final class AmountReader {

    /** Dígitos antes dos decimais que a coluna do banco guarda, um {@code NUMERIC(19, 4)}. */
    private static final int MAX_WHOLE_DIGITS = 15;
    private static final int MAX_AMOUNT_LENGTH = 40;

    /**
     * Milhar em grupos de três, separado por ponto, vírgula ou um só branco, e no
     * máximo duas casas. "1,234" fica de fora: no extrato brasileiro a vírgula é
     * decimal, e três casas não existem. "0.500" não pode ser milhar, então as
     * casas são decimais, até as quatro que a coluna guarda.
     */
    private static final String NUMBER = "[1-9]\\d{0,2}(?:(?:\\.\\d{3}){1,4}(?:,\\d{1,2})?"
            + "|(?:,\\d{3}){1,4}\\.\\d{1,2}"
            + "|(?:[\\h&&[^\\t]]\\d{3}){1,4}(?:[.,]\\d{1,2})?)"
            + "|\\d{1," + MAX_WHOLE_DIGITS + "}(?:[.,]\\d{1,2})?"
            + "|0\\.\\d{3,4}|[.,]\\d{1,2}";

    /** Um sinal e um cifrão, cada um antes ou depois do número. */
    private static final Pattern WRITTEN = Pattern.compile(
            "([+-])?_(R\\$)?_([+-])?_(NUMBER)_([+-])?_(R\\$)?"
                    .replace("_", "[\\s\\h]*+").replace("NUMBER", NUMBER));

    private AmountReader() {
    }

    /**
     * Valor preenchido e ilegível recusa o arquivo: pular a linha deixava o
     * extrato incompleto sem ninguém saber.
     *
     * @return nulo só quando não há nada escrito, nem que seja espaço não-quebrável
     */
    static BigDecimal read(String raw, long lineNumber) {
        String text = raw.replace('\u00A0', ' ').strip();
        if (text.isEmpty()) return null;
        BigDecimal value = parse(text);
        if (value == null) throw unreadable(text, lineNumber);
        return value;
    }

    /** @return nulo quando o texto não é um valor */
    static BigDecimal parse(String text) {
        if (text.length() > MAX_AMOUNT_LENGTH) return null;
        Matcher written = WRITTEN.matcher(text);
        if (!written.matches() || written.group(2) != null && written.group(6) != null) return null;
        String sign = "";
        for (int group : new int[]{1, 3, 5}) {
            if (written.group(group) == null) continue;
            if (!sign.isEmpty()) return null;
            sign = written.group(group);
        }
        String number = written.group(4);
        // três dígitos depois do último separador são milhar, e não decimais
        int point = Math.max(number.lastIndexOf(','), number.lastIndexOf('.'));
        boolean decimals = point >= 0 && (number.length() - point <= 3 || number.startsWith("0."));
        String whole = (decimals ? number.substring(0, point) : number).replaceAll("\\D", "");
        BigDecimal value = new BigDecimal(decimals ? whole + "." + number.substring(point + 1) : whole);
        return sign.equals("-") ? value.negate() : value;
    }

    /** O número de uma célula numérica também precisa caber na coluna do banco. */
    static boolean fits(BigDecimal value) {
        return value.precision() - value.scale() <= MAX_WHOLE_DIGITS;
    }

    static IllegalArgumentException unreadable(String raw, long lineNumber) {
        return unreadable("o valor", raw, lineNumber);
    }

    /** @param what o que não foi lido, com o artigo: "o valor", "a data" */
    static IllegalArgumentException unreadable(String what, String raw, long lineNumber) {
        String shown = raw.length() > MAX_AMOUNT_LENGTH ? raw.substring(0, MAX_AMOUNT_LENGTH) + "..." : raw;
        return new IllegalArgumentException("Linha " + lineNumber + ": não foi possível ler " + what + " \""
                + shown + "\". Nada foi importado; corrija " + what + " e envie o arquivo de novo.");
    }
}
