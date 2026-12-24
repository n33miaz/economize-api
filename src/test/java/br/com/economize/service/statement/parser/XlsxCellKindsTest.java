package br.com.economize.service.statement.parser;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Todo tipo de célula em cada coluna que decide o lançamento, nos dois layouts
 * de planilha: a linha entra certa ou o arquivo é recusado. Só a célula sem nada
 * escrito pula a linha, como a de total e a pendente.
 */
@DisplayName("XLSX — todo tipo de célula é lido certo, recusado ou está vazio")
class XlsxCellKindsTest {

    private static final String[] BANK = {"Data", "Valor"};
    private static final String[] MERCADO_PAGO = {"DATA DE APROVAÇÃO", "VALOR LÍQUIDO DA TRANSAÇÃO",
            "ID DA TRANSAÇÃO NO MERCADO PAGO", "TIPO DE TRANSAÇÃO", "TIPO DE MEIO DE PAGAMENTO"};

    @ParameterizedTest(name = "{0}, {1}: {2} -> {3}")
    @CsvSource({
            "banco, valor, TEXT, lida",
            "banco, valor, NUMBER, lida",
            "banco, valor, DATE, recusada",
            "banco, valor, BLANK, pulada",
            "banco, valor, MISSING, pulada",
            "banco, valor, FORMULA, lida",
            "banco, valor, FORMULA_WITHOUT_RESULT, recusada",
            "banco, valor, FORMULA_ERROR, recusada",
            "banco, data, TEXT, lida",
            "banco, data, NUMBER, recusada",
            "banco, data, DATE, lida",
            "banco, data, BLANK, pulada",
            "banco, data, MISSING, pulada",
            "banco, data, FORMULA, lida",
            "banco, data, FORMULA_WITHOUT_RESULT, recusada",
            "banco, data, FORMULA_ERROR, recusada",
            "mercado pago, valor, TEXT, lida",
            "mercado pago, valor, NUMBER, lida",
            "mercado pago, valor, DATE, recusada",
            "mercado pago, valor, BLANK, pulada",
            "mercado pago, valor, MISSING, pulada",
            "mercado pago, valor, FORMULA, lida",
            "mercado pago, valor, FORMULA_WITHOUT_RESULT, recusada",
            "mercado pago, valor, FORMULA_ERROR, recusada",
            "mercado pago, data, TEXT, lida",
            "mercado pago, data, NUMBER, recusada",
            "mercado pago, data, DATE, lida",
            "mercado pago, data, BLANK, pulada",
            "mercado pago, data, MISSING, pulada",
            "mercado pago, data, FORMULA, lida",
            "mercado pago, data, FORMULA_WITHOUT_RESULT, recusada",
            "mercado pago, data, FORMULA_ERROR, recusada",
            "mercado pago, id, TEXT, lida",
            "mercado pago, id, NUMBER, lida",
            "mercado pago, id, DATE, recusada",
            "mercado pago, id, BLANK, pulada",
            "mercado pago, id, MISSING, pulada",
            "mercado pago, id, FORMULA, lida",
            "mercado pago, id, FORMULA_WITHOUT_RESULT, recusada",
            "mercado pago, id, FORMULA_ERROR, recusada"
    })
    @DisplayName("Valor, data e id em cada tipo de célula")
    void todoTipoDeCelula(String layout, String column, Kind kind, String expected) throws IOException {
        boolean bank = layout.equals("banco");
        assertThat(outcome(bank ? BANK : MERCADO_PAGO, List.of("data", "valor", "id").indexOf(column), kind))
                .isEqualTo(expected);
    }

    private enum Kind { TEXT, NUMBER, DATE, BLANK, MISSING, FORMULA, FORMULA_WITHOUT_RESULT, FORMULA_ERROR }

    /** O que cada coluna tem escrito: data, valor, id e tipo. */
    private static final String[] TEXTS = {"05/03/2026", "-12,50", "777", "Pagamento", "Pix"};
    private static final double[] NUMBERS = {46086, -12.5, 777};
    private static final String[] FORMULAS = {"DATE(2026,3,5)", "-5*2.5", "700+77"};

    private static String outcome(String[] header, int column, Kind kind) throws IOException {
        byte[] file;
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            CellStyle date = wb.createCellStyle();
            date.setDataFormat(wb.getCreationHelper().createDataFormat().getFormat("dd/mm/yyyy"));
            Sheet sheet = wb.createSheet("Extrato");
            Row names = sheet.createRow(0);
            Row row = sheet.createRow(1);
            for (int i = 0; i < header.length; i++) {
                names.createCell(i).setCellValue(header[i]);
                if (i != column) row.createCell(i).setCellValue(TEXTS[i]);
            }
            if (kind != Kind.MISSING) {
                Cell cell = row.createCell(column);
                if (kind == Kind.DATE || column == 0 && kind.name().startsWith("FORMULA")) cell.setCellStyle(date);
                switch (kind) {
                    case TEXT -> cell.setCellValue(TEXTS[column]);
                    case NUMBER -> cell.setCellValue(NUMBERS[column]);
                    case DATE -> cell.setCellValue(LocalDate.of(2026, 3, 5));
                    case FORMULA, FORMULA_WITHOUT_RESULT -> cell.setCellFormula(FORMULAS[column]);
                    case FORMULA_ERROR -> cell.setCellFormula("1/0");
                    default -> { }
                }
                if (kind == Kind.FORMULA || kind == Kind.FORMULA_ERROR) {
                    wb.getCreationHelper().createFormulaEvaluator().evaluateAll();
                }
            }
            wb.write(out);
            file = out.toByteArray();
        }
        List<ParsedTransaction> lidas;
        try {
            lidas = new XlsxParser().parse(new ByteArrayInputStream(file));
        } catch (IllegalArgumentException e) {
            return e.getMessage().startsWith("Linha 2:") ? "recusada" : e.getMessage();
        }
        if (lidas.isEmpty()) return "pulada";
        ParsedTransaction tx = lidas.get(0);
        boolean right = tx.getAmount().doubleValue() == -12.5
                && tx.getDate().toLocalDate().equals(LocalDate.of(2026, 3, 5))
                && (header == BANK || tx.getExternalId().equals("MP-777"));
        return right ? "lida" : "lida errada: " + tx;
    }
}
