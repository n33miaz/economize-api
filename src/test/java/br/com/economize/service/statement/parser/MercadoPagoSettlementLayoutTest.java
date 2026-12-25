package br.com.economize.service.statement.parser;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * O relatório de liberações do Mercado Pago (settlement_v2) entrando pelo
 * leitor de XLSX.
 *
 * <p>As linhas de exemplo seguem o formato do relatório, com ids de exemplo:
 * uma transferência recebida, uma compra no cartão de crédito com canal
 * "Mercado Livre" e um cashback pago em saldo.
 */
@DisplayName("XlsxParser — relatório de liberações do Mercado Pago")
class MercadoPagoSettlementLayoutTest {

    private static final String[] CABECALHO = {
            "ID DA TRANSAÇÃO NO MERCADO PAGO", "TIPO DE MEIO DE PAGAMENTO", "TIPO DE TRANSAÇÃO",
            "VALOR DA COMPRA", "DATA DE ORIGEM", "TARIFAS", "DATA DE APROVAÇÃO",
            "VALOR LÍQUIDO DA TRANSAÇÃO", "IMPOSTOS COBRADOS POR RETENÇÕES DE IIBB",
            "DATA DE LIBERAÇÃO DO DINHEIRO", "CANAL DE VENDA", "PLATAFORMA DE PAGAMENTO"};

    private static final String[][] LINHAS = {
            {"100000000009", "Transferência bancária", "Pagamento aprovado", "325.41",
                    "2026-09-05T19:32:10.000-03:00", "0.00", "2026-09-05T19:32:10.000-03:00", "325.41",
                    "0.00", "2026-09-05T19:32:10.000-03:00", "", ""},
            {"100000000010", "Cartão de crédito", "Pagamento aprovado", "-641.14",
                    "2026-08-13T20:04:32.000-03:00", "0.00", "2026-08-13T20:04:35.000-03:00", "-641.14",
                    "0.00", "2026-08-13T20:04:35.000-03:00", "Mercado Livre", ""},
            {"100000000011", "available_money", "Cashback", "169.98",
                    "2026-08-08T12:24:32.000-03:00", "0.00", "2026-08-13T10:13:46.000-03:00", "169.98",
                    "0.00", "2026-08-13T10:13:46.000-03:00", "", ""}};

    private final XlsxParser parser = new XlsxParser();

    /** Planilha de verdade, como o export: tudo em célula de TEXTO. */
    private static InputStream planilha(String[] cabecalho, String[][] linhas) throws IOException {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("sheet0");
            Row header = sheet.createRow(0);
            for (int i = 0; i < cabecalho.length; i++) header.createCell(i).setCellValue(cabecalho[i]);
            for (int r = 0; r < linhas.length; r++) {
                Row row = sheet.createRow(r + 1);
                for (int c = 0; c < linhas[r].length; c++) row.createCell(c).setCellValue(linhas[r][c]);
            }
            wb.write(out);
            return new ByteArrayInputStream(out.toByteArray());
        }
    }

    @Test
    @DisplayName("reconhece o cabeçalho do relatório e lê as três linhas")
    void leORelatorioInteiro() throws IOException {
        List<ParsedTransaction> txs = parser.parse(planilha(CABECALHO, LINHAS));

        assertThat(txs).hasSize(3);
        assertThat(txs).extracting(ParsedTransaction::getExternalId)
                .containsExactly("MP-100000000009", "MP-100000000010", "MP-100000000011");
    }

    @Test
    @DisplayName("o id do Mercado Pago vira o id externo — reexportar não duplica")
    void idExternoVemDoProvedor() throws IOException {
        List<ParsedTransaction> txs = parser.parse(planilha(CABECALHO, LINHAS));

        assertThat(txs.get(0).getExternalId()).isEqualTo("MP-100000000009");
    }

    @Test
    @DisplayName("data é o dia civil da APROVAÇÃO no fuso do relatório, à meia-noite UTC")
    void dataEDiaDaAprovacao() throws IOException {
        List<ParsedTransaction> txs = parser.parse(planilha(CABECALHO, LINHAS));

        // o cashback teve origem em 08/08 e aprovação em 13/08: vale a aprovação,
        // que é quando o dinheiro passou a existir para o usuário
        assertThat(txs.get(2).getDate())
                .isEqualTo(LocalDate.of(2026, 8, 13).atStartOfDay().atOffset(ZoneOffset.UTC));
        assertThat(txs.get(0).getDate().toLocalDate()).isEqualTo(LocalDate.of(2026, 9, 5));
    }

    @Test
    @DisplayName("valor líquido e sinal decidem o tipo")
    void valorESinal() throws IOException {
        List<ParsedTransaction> txs = parser.parse(planilha(CABECALHO, LINHAS));

        assertThat(txs.get(0).getAmount()).isEqualByComparingTo(new BigDecimal("325.41"));
        assertThat(txs.get(0).getType()).isEqualTo("CREDIT");
        assertThat(txs.get(1).getAmount()).isEqualByComparingTo(new BigDecimal("-641.14"));
        assertThat(txs.get(1).getType()).isEqualTo("DEBIT");
    }

    @Test
    @DisplayName("a descrição junta tipo, meio de pagamento e canal — e traduz o token de saldo")
    void descricaoLegivel() throws IOException {
        List<ParsedTransaction> txs = parser.parse(planilha(CABECALHO, LINHAS));

        assertThat(txs.get(0).getDescription()).isEqualTo("Pagamento aprovado · Transferência bancária");
        assertThat(txs.get(1).getDescription())
                .isEqualTo("Pagamento aprovado · Cartão de crédito · Mercado Livre");
        // "available_money" é token interno do provedor, não descrição
        assertThat(txs.get(2).getDescription()).isEqualTo("Cashback · saldo em conta");
    }

    @Test
    @DisplayName("cabeçalho com a codificação quebrada do export ainda é reconhecido")
    void cabecalhoComCodificacaoQuebrada() throws IOException {
        String[] quebrado = CABECALHO.clone();
        quebrado[0] = "ID DA TRANSA��O NO MERCADO PAGO";
        quebrado[2] = "TIPO DE TRANSA��O";
        quebrado[6] = "DATA DE APROVA��O";
        quebrado[7] = "VALOR L�QUIDO DA TRANSA��O";

        List<ParsedTransaction> txs = parser.parse(planilha(quebrado, LINHAS));

        assertThat(txs).hasSize(3);
    }

    @Test
    @DisplayName("sem a coluna de aprovação, vale a data de origem")
    void semAprovacaoUsaOrigem() throws IOException {
        String[] semAprovacao = {"ID DA TRANSAÇÃO NO MERCADO PAGO", "TIPO DE MEIO DE PAGAMENTO",
                "TIPO DE TRANSAÇÃO", "VALOR DA COMPRA", "DATA DE ORIGEM"};
        String[][] linhas = {{"1", "Pix", "Pagamento aprovado", "10.00", "2026-08-08T12:24:32.000-03:00"}};

        List<ParsedTransaction> txs = parser.parse(planilha(semAprovacao, linhas));

        assertThat(txs).hasSize(1);
        assertThat(txs.get(0).getDate().toLocalDate()).isEqualTo(LocalDate.of(2026, 8, 8));
        assertThat(txs.get(0).getAmount()).isEqualByComparingTo(new BigDecimal("10.00"));
    }

    @Test
    @DisplayName("linha sem id ou sem valor é pulada, não derruba o arquivo")
    void linhaIncompletaEPulada() throws IOException {
        String[][] linhas = {LINHAS[0],
                {"", "Pix", "Pagamento aprovado", "5.00", "2026-08-08T12:24:32.000-03:00", "0.00",
                        "2026-08-08T12:24:32.000-03:00", "5.00", "0.00", "", "", ""},
                {"999", "Pix", "Pagamento aprovado", "", "2026-08-08T12:24:32.000-03:00", "0.00",
                        "2026-08-08T12:24:32.000-03:00", "", "0.00", "", "", ""}};

        List<ParsedTransaction> txs = parser.parse(planilha(CABECALHO, linhas));

        assertThat(txs).hasSize(1);
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "1.234,56     | 1234.56",
            "-1.234,56    | -1234.56",
            "R$ -1.234,56 | -1234.56",
            "325.41       | 325.41",
            "10,5         | 10.5"
    })
    @DisplayName("valor em texto é lido como nos outros formatos")
    void valorEmTexto(String escrito, String esperado) throws IOException {
        assertThat(parser.parse(planilha(CABECALHO, linhaCom(7, escrito)))).singleElement()
                .satisfies(tx -> assertThat(tx.getAmount()).isEqualByComparingTo(esperado));
    }

    @ParameterizedTest(name = "coluna {0}: {1}")
    @CsvSource({"7, abc", "6, ontem", "7, 100.", "7, 100R$50", "7, 1.23.45", "7, 1234567890123456"})
    @DisplayName("valor ou data preenchidos e ilegíveis recusam o arquivo e dizem a linha")
    void preenchidoEIlegivelRecusa(int coluna, String escrito) throws IOException {
        InputStream arquivo = planilha(CABECALHO, linhaCom(coluna, escrito));

        assertThatThrownBy(() -> parser.parse(arquivo))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Linha 2")
                .hasMessageContaining(escrito);
    }

    @Test
    @DisplayName("valor e id calculados por fórmula entram")
    void formula() throws IOException {
        try (XSSFWorkbook wb = new XSSFWorkbook(planilha(CABECALHO, linhaCom(7, "")));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Row row = wb.getSheetAt(0).getRow(1);
            row.getCell(0).setCellFormula("\"1000\"&\"0009\"");
            row.getCell(7).setCellFormula("-5*2.5");
            wb.getCreationHelper().createFormulaEvaluator().evaluateAll();
            wb.write(out);

            assertThat(parser.parse(new ByteArrayInputStream(out.toByteArray()))).singleElement()
                    .satisfies(tx -> {
                        assertThat(tx.getAmount()).isEqualByComparingTo("-12.5");
                        assertThat(tx.getExternalId()).isEqualTo("MP-10000009");
                    });
        }
    }

    @ParameterizedTest(name = "coluna {0}, calculada: {1}")
    @CsvSource({"0, false", "6, false", "7, false", "0, true", "6, true", "7, true"})
    @DisplayName("fórmula sem resultado ou com erro no id, na data ou no valor recusa e diz a linha")
    void formulaIlegivelRecusa(int coluna, boolean calculada) throws IOException {
        try (XSSFWorkbook wb = new XSSFWorkbook(planilha(CABECALHO, LINHAS));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            wb.getSheetAt(0).getRow(2).createCell(coluna).setCellFormula(calculada ? "1/0" : "1+1");
            if (calculada) wb.getCreationHelper().createFormulaEvaluator().evaluateAll();
            wb.write(out);

            assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(out.toByteArray())))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Linha 3")
                    .hasMessageContaining(coluna == 0 ? "o id" : coluna == 6 ? "a data" : "o valor");
        }
    }

    @Test
    @DisplayName("fórmula sem resultado na descrição não recusa nem vira \"0\"")
    void formulaSemResultadoNaDescricao() throws IOException {
        try (XSSFWorkbook wb = new XSSFWorkbook(planilha(CABECALHO, linhaCom(7, "5.00")));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            wb.getSheetAt(0).getRow(1).createCell(1).setCellFormula("\"Pix\"");
            wb.write(out);

            assertThat(parser.parse(new ByteArrayInputStream(out.toByteArray()))).singleElement()
                    .extracting(ParsedTransaction::getDescription).isEqualTo("Pagamento aprovado");
        }
    }

    private static String[][] linhaCom(int coluna, String escrito) {
        String[] linha = LINHAS[0].clone();
        linha[coluna] = escrito;
        return new String[][] {linha};
    }

    @Test
    @DisplayName("planilha comum de banco continua caindo no leitor genérico")
    void naoSequestraOLeitorGenerico() throws IOException {
        String[] generico = {"Data", "Descrição", "Valor"};
        String[][] linhas = {{"05/09/2026", "Pix recebido", "100,00"}};

        List<ParsedTransaction> txs = parser.parse(planilha(generico, linhas));

        assertThat(txs).hasSize(1);
        assertThat(txs.get(0).getExternalId()).startsWith("XLSX-");
    }
}
