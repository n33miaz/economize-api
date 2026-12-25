package br.com.economize.service.statement.parser;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Todas as escritas do valor num extrato em texto, combinadas. Cada linha entra
 * com o sinal e o valor de quem a escreveu, ou recusa o arquivo: nunca some e
 * nunca entra com outro valor.
 */
@DisplayName("TextAmount — toda escrita do valor é lida certa ou recusada")
class TextAmountFormsTest {

    /** O sinal: o que vai antes do número e o que vai depois. */
    private enum Sign {
        NONE("", ""), MINUS("-", ""), LOOSE_MINUS("- ", ""), PLUS("+", ""),
        MINUS_AFTER("", "-"), PLUS_AFTER("", "+");

        final String before;
        final String after;

        Sign(String before, String after) {
            this.before = before;
            this.after = after;
        }

        boolean minus() {
            return this == MINUS || this == LOOSE_MINUS || this == MINUS_AFTER;
        }
    }

    private static final String[] CURRENCIES = {"", "R$", "R$ "};
    private static final String[][] NUMBERS = {
            {"100,00", "100"}, {"100.00", "100"}, {"1.234,56", "1234.56"}, {"1,234.56", "1234.56"},
            {"1 234,56", "1234.56"}, {"0,50", "0.5"}, {"100", "100"}};
    private static final String[] MARKERS = {"", "C", "D", " C", " D"};
    private static final String[] BEFORE = {"", "LOJA ", "LOJA 12 ", "LOJA\t"};

    /**
     * As combinações que a regra recusa, escritas à mão: o que vem antes, o
     * sinal, o cifrão, o número e a marca. {@code .*} é qualquer um.
     */
    private static final List<Pattern> REFUSED = List.of(
            // o sinal diz uma coisa e a marca diz outra
            combination(".*", "MINUS|LOOSE_MINUS|MINUS_AFTER", ".*", ".*", " ?C"),
            combination(".*", "PLUS|PLUS_AFTER", ".*", ".*", " ?D"),
            // "100D" também é bloco, apartamento, modelo
            combination(".*", ".*", ".*", "100", "[CD]"),
            // "LOJA 1 234,56": 234,56 na "LOJA 1", ou 1.234,56
            combination("LOJA |LOJA 12 ", "NONE|MINUS_AFTER|PLUS_AFTER", "", "1 234,56", ".*"),
            // "LOJA 12 100,00": 100,00 na "LOJA 12", ou 12.100,00
            combination("LOJA 12 ", "NONE|MINUS_AFTER|PLUS_AFTER", "", "100,00|100\\.00|100", ".*"),
            // "-1 234,56": -1 e o saldo, ou -1.234,56
            combination(".*", "MINUS|LOOSE_MINUS|PLUS", "", "1 234,56", ".*"));

    private static Pattern combination(String before, String sign, String currency, String number, String marker) {
        return Pattern.compile("(?:" + before + ")\\|(?:" + sign + ")\\|(?:" + currency.replace("$", "\\$")
                + ")\\|(?:" + number + ")\\|(?:" + marker + ")");
    }

    @Test
    @DisplayName("Sinal, cifrão, número, marca e o que vem antes, em todas as combinações")
    void todaCombinacaoELidaCertaOuRecusada() {
        List<String> wrong = new ArrayList<>();
        int read = 0;
        int refused = 0;
        for (String before : BEFORE) {
            for (Sign sign : Sign.values()) {
                for (String currency : CURRENCIES) {
                    for (String[] number : NUMBERS) {
                        for (String marker : MARKERS) {
                            String key = String.join("|", before, sign.name(), currency, number[0], marker);
                            boolean refuses = REFUSED.stream().anyMatch(p -> p.matcher(key).matches());
                            boolean negative = sign.minus() || marker.endsWith("D");
                            String expected = refuses ? "recusada"
                                    : (negative ? "-" : "") + number[1] + " [" + before.strip() + "]";
                            String line = "05/03/2026 " + before + sign.before + currency + number[0]
                                    + sign.after + marker;
                            String actual = outcome(line);
                            if (!actual.equals(expected)) wrong.add(line + " -> " + actual + ", e não " + expected);
                            if (refuses) refused++;
                            else read++;
                        }
                    }
                }
            }
        }
        assertThat(wrong).isEmpty();
        // os números que a descrição da mudança cita
        assertThat(List.of(read, refused)).containsExactly(1509, 1011);
    }

    private static String outcome(String line) {
        List<ParsedTransaction> lidas;
        try {
            lidas = new TxtParser().parse(new ByteArrayInputStream(line.getBytes(StandardCharsets.UTF_8)));
        } catch (IllegalArgumentException e) {
            return e.getMessage().startsWith("Linha 1:") ? "recusada" : "recusada sem a linha";
        }
        if (lidas.size() != 1) return "sumiu";
        BigDecimal amount = lidas.get(0).getAmount();
        return amount.stripTrailingZeros().toPlainString() + " [" + lidas.get(0).getDescription() + "]";
    }
}
