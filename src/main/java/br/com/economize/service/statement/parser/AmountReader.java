package br.com.economize.service.statement.parser;

import java.math.BigDecimal;
import java.util.regex.Pattern;

/** O valor em texto como os bancos brasileiros escrevem, para CSV, XLSX e TXT. */
final class AmountReader {

    /** "1.234" e "1.234.567": ponto de milhar, sem centavos. */
    private static final Pattern THOUSANDS_ONLY = Pattern.compile("[+-]?[1-9]\\d{0,2}(?:\\.\\d{3})++");
    /** Só dígitos: o BigDecimal aceitaria também "1e999999999". */
    private static final Pattern PLAIN_NUMBER = Pattern.compile("[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)");
    private static final int MAX_AMOUNT_LENGTH = 40;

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
        String number = normalize(text);
        return PLAIN_NUMBER.matcher(number).matches() ? new BigDecimal(number) : null;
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

    private static String normalize(String raw) {
        // `\s` NÃO casa com espaço não-quebrável, e é justamente ele que alguns
        // extratos põem entre "R$" e o número; `\h` cobre os dois.
        String value = raw.replace("R$", "").replaceAll("[\\s\\h]+", "");
        // "100,00-", "100,00+": alguns extratos põem o sinal depois do número
        if (value.endsWith("-") && !value.startsWith("-") && !value.startsWith("+")) {
            value = "-" + value.substring(0, value.length() - 1);
        } else if (value.endsWith("+") && !value.startsWith("-") && !value.startsWith("+")) {
            value = value.substring(0, value.length() - 1);
        }
        if (THOUSANDS_ONLY.matcher(value).matches()) return value.replace(".", "");
        int lastComma = value.lastIndexOf(',');
        int lastDot = value.lastIndexOf('.');
        if (lastComma > lastDot) {
            // Vírgula como decimal (PT-BR)
            value = value.replace(".", "").replace(",", ".");
        } else if (lastDot > lastComma) {
            // Ponto como decimal (EN)
            value = value.replace(",", "");
        }
        return value;
    }
}
