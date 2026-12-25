package br.com.economize.service.statement.parser;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Linhas montadas de partes: data, descrição, valor em toda escrita, saldo e os
 * três tipos de branco. A resposta é o valor que foi posto, com o sinal, ou a
 * recusa do arquivo; nunca outro número, e nunca uma linha que some.
 *
 * <p>Uma linha fica de fora porque nada nela diz a resposta: o inteiro solto ao
 * lado de um saldo com centavos ("LOJA 500 900,00"), que é igual a um número da
 * descrição ao lado do valor. Com o cabeçalho das colunas ele entra no teste.
 */
@DisplayName("Linhas geradas — o valor posto ou a recusa, nunca outro número")
class GeneratedAmountsTest {

    private static final int LINES = 60_000;
    private static final String[] BLANKS = {" ", "   ", "\t", "\u00A0"};
    private static final String[] DESCRIPTIONS = {"", "MERCADO", "LOJA 12", "LOJA 7 CENTRO", "RUA 15 NOVEMBRO",
            "POSTO R12", "CONTA 1234-5", "PARCELA 1/3", "PIX   000123", "JUROS 2,5%", "PEDIDO 123456", "SALA 3D",
            "BLOCO D CENTRO", "LOJA\u00A012", "AGENCIA 1.234", "LOJA - CENTRO", "CODIGO 3.1.01", "TV 4K 50"};

    /** @param cell a mesma escrita sem a marca, que só existe no texto; nulo quando a marca é o único sinal */
    private record Amount(BigDecimal value, String text, String cell, boolean bare, boolean currency) {
    }

    private static <T> T pick(Random random, T[] options) {
        return options[random.nextInt(options.length)];
    }

    private static Amount amount(Random random) {
        long whole = 1 + (long) Math.pow(10, random.nextDouble() * 8);
        int decimals = random.nextInt(4) == 0 ? 1 : random.nextInt(3) == 0 ? 0 : 2;
        int fraction = decimals == 0 ? 0 : random.nextInt(decimals == 1 ? 10 : 100);
        char point = random.nextInt(3) == 0 ? '.' : ',';
        String[] separators = {"", point == ',' ? "." : ",", " ", "\u00A0"};
        // "1,234" sem decimais não é escrita do extrato brasileiro
        String separator = decimals == 0 && point == '.' ? "" : pick(random, separators);
        String digits = String.valueOf(whole).replaceAll("(?<=\\d)(?=(?:\\d{3})+$)", separator);
        String fractionText = decimals == 0 ? "" : String.format("%0" + decimals + "d", fraction);
        String number = decimals == 0 ? digits : digits + point + fractionText;
        BigDecimal value = new BigDecimal(decimals == 0 ? whole + "" : whole + "." + fractionText);

        String currency = random.nextInt(3) > 0 ? "" : pick(random, new String[]{"R$", "R$ ", "R$\u00A0", "R$\t"});
        String sign = pick(random, new String[]{"", "", "+", "-", "- ", "x-", "x -", "x+", "R$-"});
        // "500 - 900,00" é o inteiro solto de novo: igual a "LOJA 12 - 900,00"
        if (sign.equals("x -") && decimals == 0 && currency.isEmpty()) sign = "x-";
        boolean minus = sign.contains("-");
        String cell = switch (sign) {
            case "x-", "x -", "x+" -> currency + number + sign.substring(1);
            case "R$-" -> "R$-" + number;
            default -> sign + currency + number;
        };
        if (currency.isEmpty() && !sign.startsWith("R$") && random.nextInt(8) == 0) {
            currency = "R$";
            cell += random.nextBoolean() ? "R$" : " R$";
        }
        String mark = random.nextInt(3) > 0 ? "" : minus ? "D"
                : sign.contains("+") ? "C" : pick(random, new String[]{"C", "D"});
        boolean currencyAtTheEnd = cell.endsWith("$");
        String text = mark.isEmpty() || currencyAtTheEnd ? cell
                : cell + pick(random, new String[]{"", " ", "\t", "\u00A0"}) + mark;
        boolean debit = !currencyAtTheEnd && mark.equals("D");
        return new Amount(minus || debit ? value.negate() : value, text, debit && !minus ? null : cell,
                sign.isEmpty() && text.equals(cell) && decimals == 0 && (currency.isEmpty() || cell.endsWith(" R$")),
                !currency.isEmpty() || sign.startsWith("R$"));
    }

    /** O saldo, na mesma escrita do valor quanto ao cifrão. */
    private static String balance(Random random, Amount amount) {
        long whole = random.nextInt(random.nextBoolean() ? 1000 : 100_000);
        String cents = amount.bare || random.nextInt(4) == 0 ? "" : ",%02d".formatted(random.nextInt(100));
        return (amount.currency ? "R$ " : "") + whole + cents;
    }

    @Test
    @DisplayName("Texto: sinal, cifrão, milhar, decimais, marca, saldo e brancos")
    void texto() {
        Random random = new Random(20260305);
        List<String> wrong = new ArrayList<>();
        int read = 0;
        for (int i = 0; i < LINES; i++) {
            Amount amount = amount(random);
            String description = pick(random, DESCRIPTIONS);
            String line = "05/03/2026" + pick(random, BLANKS) + description
                    + (description.isEmpty() ? "" : pick(random, BLANKS)) + amount.text
                    + (random.nextBoolean() ? "" : pick(random, BLANKS) + balance(random, amount));
            if (check(line, line, amount.value, wrong)) read++;
        }
        assertThat(wrong).isEmpty();
        // recusar tudo também passaria na conta acima
        assertThat(read).isGreaterThan(LINES * 55 / 100);
    }

    @Test
    @DisplayName("Texto com cabeçalho: o inteiro solto ao lado do saldo é o da coluna do valor")
    void textoComCabecalho() {
        Random random = new Random(20260306);
        List<String> wrong = new ArrayList<>();
        for (int i = 0; i < LINES; i++) {
            Amount amount = amount(random);
            String description = pick(random, DESCRIPTIONS);
            String line = "05/03/2026\t" + description + "\t" + amount.text.replace('\t', ' ')
                    + "\t" + random.nextInt(100_000) + pick(random, new String[]{"", ",00", ",57"});
            boolean read = check("Data\tHistórico\tValor\tSaldo\n" + line, line, amount.value, wrong);
            // só "3D", que pode ser 3 de débito, deixa dúvida ao lado de um inteiro na coluna do valor
            if (!read && amount.text.matches("\\d+") && !description.equals("SALA 3D")) wrong.add(line + " -> recusada à toa");
        }
        assertThat(wrong).isEmpty();
    }

    /** @return se foi lida; o que não é o valor posto nem a recusa com a linha vai para a lista */
    private static boolean check(String file, String line, BigDecimal expected, List<String> wrong) {
        try {
            List<ParsedTransaction> read = new TxtParser().parse(
                    new ByteArrayInputStream(file.getBytes(StandardCharsets.UTF_8)));
            boolean right = read.size() == 1 && read.get(0).getAmount().compareTo(expected) == 0;
            if (!right) {
                wrong.add(line + " -> " + read.stream().map(ParsedTransaction::getAmount).toList()
                        + ", e não " + expected);
            }
            return true;
        } catch (IllegalArgumentException e) {
            if (!e.getMessage().startsWith("Linha " + file.lines().count() + ":")) {
                wrong.add(line + " -> " + e.getMessage());
            }
            return false;
        }
    }

    @Test
    @DisplayName("CSV e planilha: a mesma escrita dá o mesmo valor nos dois")
    void csvEPlanilha() throws IOException {
        Random random = new Random(20260307);
        List<Amount> amounts = new ArrayList<>();
        while (amounts.size() < 20_000) {
            Amount amount = amount(random);
            if (amount.cell != null) amounts.add(amount);
        }
        StringBuilder csv = new StringBuilder("Data;Descrição;Valor\n");
        byte[] xlsx;
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("Extrato");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("Data");
            header.createCell(1).setCellValue("Valor");
            for (Amount amount : amounts) {
                csv.append("05/03/2026;LOJA 12;\"").append(amount.cell).append("\"\n");
                Row row = sheet.createRow(sheet.getLastRowNum() + 1);
                row.createCell(0).setCellValue("05/03/2026");
                row.createCell(1).setCellValue(amount.cell);
            }
            wb.write(out);
            xlsx = out.toByteArray();
        }
        List<String> expected = amounts.stream().map(a -> a.value.toPlainString()).toList();
        assertThat(new CsvParser().parse(new ByteArrayInputStream(csv.toString().getBytes(StandardCharsets.UTF_8))))
                .extracting(tx -> tx.getAmount().toPlainString()).isEqualTo(expected);
        assertThat(new XlsxParser().parse(new ByteArrayInputStream(xlsx)))
                .extracting(tx -> tx.getAmount().toPlainString()).isEqualTo(expected);
    }

    @Test
    @DisplayName("Célula com um pedaço trocado de lugar é recusada, nunca lida como outro número")
    void celulaQuebrada() {
        Random random = new Random(20260308);
        for (int i = 0; i < 20_000; i++) {
            String[] number = {String.valueOf(1 + random.nextInt(999)), "%03d".formatted(random.nextInt(1000)),
                    "%02d".formatted(random.nextInt(100))};
            String broken = switch (random.nextInt(6)) {
                case 0 -> number[0] + "," + number[1];
                case 1 -> number[0] + ",";
                case 2 -> number[0] + "." + number[2] + "." + number[1] + "," + number[2];
                case 3 -> number[0] + "R$" + number[2];
                case 4 -> "1" + number[1].repeat(5) + "," + number[2];
                default -> "-" + number[0] + "," + number[2] + "-";
            };
            assertThatThrownBy(() -> AmountReader.read(broken, 7)).as(broken)
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Linha 7");
        }
    }
}
