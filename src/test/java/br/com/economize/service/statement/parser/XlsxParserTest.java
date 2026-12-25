package br.com.economize.service.statement.parser;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/**
 * O parser de planilha (EC-155): a porta de entrada de todo extrato exportado
 * em XLSX.
 *
 * <p>Cada banco exporta a mesma coisa de um jeito: a data ora é célula de data,
 * ora é texto em três formatos diferentes; o valor ora é número, ora texto com
 * vírgula decimal. Um erro aqui não quebra nada visivelmente — ele importa a
 * transação no dia errado, ou não a importa.
 */
@DisplayName("XlsxParser — a planilha como os bancos exportam")
class XlsxParserTest {

    private final XlsxParser parser = new XlsxParser();

    /** Monta uma planilha de verdade em memória: nada de dublê de POI. */
    private InputStream planilha(String[] cabecalho, Object[][] linhas) throws IOException {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("Extrato");
            Row header = sheet.createRow(0);
            for (int i = 0; i < cabecalho.length; i++) {
                if (cabecalho[i] != null) header.createCell(i).setCellValue(cabecalho[i]);
            }
            CellStyle estiloData = wb.createCellStyle();
            estiloData.setDataFormat(wb.getCreationHelper().createDataFormat().getFormat("dd/mm/yyyy"));

            for (int r = 0; r < linhas.length; r++) {
                Row row = sheet.createRow(r + 1);
                for (int c = 0; c < linhas[r].length; c++) {
                    Object valor = linhas[r][c];
                    if (valor == null) continue;
                    Cell cell = row.createCell(c);
                    if (valor instanceof LocalDate data) {
                        cell.setCellValue(java.sql.Date.valueOf(data));
                        cell.setCellStyle(estiloData);
                    } else if (valor instanceof Number numero) {
                        cell.setCellValue(numero.doubleValue());
                    } else {
                        cell.setCellValue(valor.toString());
                    }
                }
            }
            wb.write(out);
            return new ByteArrayInputStream(out.toByteArray());
        }
    }

    @Test
    @DisplayName("Declara o formato que atende")
    void declaraOFormato() {
        assertThat(parser.format()).isEqualTo(StatementFormat.XLSX);
    }

    @Test
    @DisplayName("Lê data como célula de data, com o dia intacto")
    void leCelulaDeData() throws IOException {
        List<ParsedTransaction> lidas = parser.parse(planilha(
                new String[] { "Data", "Descrição", "Valor" },
                new Object[][] { { LocalDate.of(2026, 3, 1), "MERCADO", -150.75 } }));

        assertThat(lidas).hasSize(1);
        // O serial do Excel interpretado no fuso da JVM jogaria o dia 1º para o
        // último dia do mês anterior num container fora de UTC
        assertThat(lidas.get(0).getDate().toLocalDate()).isEqualTo(LocalDate.of(2026, 3, 1));
        assertThat(lidas.get(0).getDate().getOffset()).isEqualTo(ZoneOffset.UTC);
        assertThat(lidas.get(0).getAmount()).isEqualByComparingTo("-150.75");
        assertThat(lidas.get(0).getType()).isEqualTo("DEBIT");
        assertThat(lidas.get(0).getDescription()).isEqualTo("MERCADO");
    }

    @Test
    @DisplayName("Lê data em texto nos três formatos que os bancos usam")
    void leDataEmTexto() throws IOException {
        List<ParsedTransaction> lidas = parser.parse(planilha(
                new String[] { "Data", "Descrição", "Valor" },
                new Object[][] {
                        { "05/03/2026", "A", 10 },
                        { "2026-03-06", "B", 20 },
                        { "07-03-2026", "C", 30 },
                }));

        assertThat(lidas).extracting(tx -> tx.getDate().toLocalDate())
                .containsExactly(
                        LocalDate.of(2026, 3, 5),
                        LocalDate.of(2026, 3, 6),
                        LocalDate.of(2026, 3, 7));
    }

    @Test
    @DisplayName("Valor em texto com vírgula decimal vira número")
    void leValorEmTextoComVirgula() throws IOException {
        List<ParsedTransaction> lidas = parser.parse(planilha(
                new String[] { "Data", "Descrição", "Valor" },
                new Object[][] { { "05/03/2026", "SALARIO", "4400,00" } }));

        assertThat(lidas.get(0).getAmount()).isEqualByComparingTo("4400.00");
        assertThat(lidas.get(0).getType()).isEqualTo("CREDIT");
    }

    @Test
    @DisplayName("O sinal decide entrada e saída, como no resto do sistema")
    void sinalDecideOTipo() throws IOException {
        List<ParsedTransaction> lidas = parser.parse(planilha(
                new String[] { "Data", "Valor" },
                new Object[][] { { "05/03/2026", 100 }, { "06/03/2026", -100 }, { "07/03/2026", 0 } }));

        assertThat(lidas).extracting(ParsedTransaction::getType)
                .containsExactly("CREDIT", "DEBIT", "CREDIT");
    }

    @Test
    @DisplayName("Aceita cabeçalho em inglês e os sinônimos de descrição")
    void aceitaSinonimosDeCabecalho() throws IOException {
        assertThat(parser.parse(planilha(
                new String[] { "date", "description", "amount" },
                new Object[][] { { "05/03/2026", "MARKET", 10 } })))
                .singleElement()
                .extracting(ParsedTransaction::getDescription).isEqualTo("MARKET");

        assertThat(parser.parse(planilha(
                new String[] { "Data", "Histórico", "Valor" },
                new Object[][] { { "05/03/2026", "COMPRA", 10 } })))
                .singleElement()
                .extracting(ParsedTransaction::getDescription).isEqualTo("COMPRA");
    }

    @Test
    @DisplayName("Cabeçalho com espaço e caixa diferente ainda casa")
    void cabecalhoComEspacoECaixa() throws IOException {
        List<ParsedTransaction> lidas = parser.parse(planilha(
                new String[] { " DATA ", " Valor " },
                new Object[][] { { "05/03/2026", 10 } }));

        assertThat(lidas).hasSize(1);
    }

    @Test
    @DisplayName("Fatura de cartão em planilha: compra sai, pagamento entra, e o título é a descrição")
    void faturaDeCartao() throws IOException {
        List<ParsedTransaction> semCategoria = parser.parse(planilha(
                new String[] { "date", "title", "amount" },
                new Object[][] { { "2026-03-05", "CAFE", 8 }, { "2026-03-06", "Pagamento recebido", "-500,00" } }));
        List<ParsedTransaction> comCategoria = parser.parse(planilha(
                new String[] { "date", "category", "title", "amount" },
                new Object[][] { { "2026-03-05", "outros", "CAFE", 8 } }));

        assertThat(semCategoria).extracting(tx -> tx.getAmount().stripTrailingZeros().toPlainString())
                .containsExactly("-8", "500");
        assertThat(semCategoria).extracting(ParsedTransaction::getType).containsExactly("DEBIT", "CREDIT");
        assertThat(semCategoria).extracting(ParsedTransaction::getDescription)
                .containsExactly("CAFE", "Pagamento recebido");
        assertThat(comCategoria).singleElement()
                .extracting(ParsedTransaction::getType).isEqualTo("DEBIT");
    }

    @Test
    @DisplayName("Fatura em planilha: pagamento é interno, estorno é neutro, compra é despesa comum")
    void pagamentoDaFaturaNaoEReceita() throws IOException {
        assertThat(parser.parse(planilha(
                new String[] { "date", "title", "amount" },
                new Object[][] { { "2026-03-05", "CAFE", 8 }, { "2026-03-06", "Estorno CAFE", -8 },
                        { "2026-03-07", "Pagamento recebido", -500 } })))
                .extracting(ParsedTransaction::isInternalTransfer, ParsedTransaction::isRefunded)
                .containsExactly(tuple(false, false), tuple(false, true), tuple(true, false));
    }

    @Test
    @DisplayName("Planilha de conta: entrada com os mesmos textos continua entrada comum")
    void entradaDaContaNaoEMarcada() throws IOException {
        assertThat(parser.parse(planilha(
                new String[] { "Data", "Descrição", "Valor" },
                new Object[][] { { "06/03/2026", "Estorno CAFE", 8 }, { "07/03/2026", "Pagamento recebido", 500 } })))
                .hasSize(2).noneMatch(tx -> tx.isInternalTransfer() || tx.isRefunded());
    }

    @Test
    @DisplayName("Fatura em planilha com célula vazia formatada nas pontas do cabeçalho ainda é fatura")
    void faturaComCelulaVaziaNasPontas() throws IOException {
        assertThat(parser.parse(planilha(
                new String[] { "date", "title", "amount", "" },
                new Object[][] { { "2026-03-05", "CAFE", 8 } }))).singleElement()
                .extracting(ParsedTransaction::getType).isEqualTo("DEBIT");
        assertThat(parser.parse(planilha(
                new String[] { " ", "date", "title", "amount", "", "" },
                new Object[][] { { null, "2026-03-05", "CAFE", 8 } }))).singleElement()
                .extracting(ParsedTransaction::getType).isEqualTo("DEBIT");
    }

    @Test
    @DisplayName("Célula vazia no meio do cabeçalho não é fatura, nem com outra no fim")
    void celulaVaziaNoMeioNaoEFatura() throws IOException {
        assertThat(parser.parse(planilha(
                new String[] { "date", "", "title", "amount", "" },
                new Object[][] { { "2026-03-05", "x", "CAFE", -8 } }))).singleElement()
                .extracting(ParsedTransaction::getType).isEqualTo("DEBIT");
    }

    @Test
    @DisplayName("Célula que não existe no cabeçalho conta como nome vazio")
    void celulaInexistenteNoCabecalho() throws IOException {
        // células 0, 2 e 3: não é o cabeçalho da fatura, e o sinal é o da planilha
        assertThat(parser.parse(planilha(
                new String[] { "date", null, "title", "amount" },
                new Object[][] { { "2026-03-05", "x", "CAFE", -8 } }))).singleElement()
                .extracting(ParsedTransaction::getType).isEqualTo("DEBIT");
        // nas pontas ela não conta, como a célula vazia
        assertThat(parser.parse(planilha(
                new String[] { null, "date", "title", "amount" },
                new Object[][] { { null, "2026-03-05", "CAFE", 8 } }))).singleElement()
                .extracting(ParsedTransaction::getType).isEqualTo("DEBIT");
    }

    @Test
    @DisplayName("Número sem formato de data e sem valor ao lado é rodapé, e não recusa")
    void contagemNoRodapeEPulada() throws IOException {
        assertThat(parser.parse(planilha(
                new String[] { "Data", "Valor" },
                new Object[][] { { "05/03/2026", 10 }, { 1, null } }))).hasSize(1);
    }

    @Test
    @DisplayName("Data calculada por fórmula é lida: a linha não some")
    void dataDeFormula() throws IOException {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("Extrato");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("Data");
            header.createCell(1).setCellValue("Valor");
            CellStyle estiloData = wb.createCellStyle();
            estiloData.setDataFormat(wb.getCreationHelper().createDataFormat().getFormat("dd/mm/yyyy"));
            String[] formulas = { "DATE(2026,3,5)", "\"05/03/\"&\"2026\"" };
            for (int i = 0; i < formulas.length; i++) {
                Row row = sheet.createRow(i + 1);
                Cell data = row.createCell(0);
                data.setCellFormula(formulas[i]);
                data.setCellStyle(estiloData);
                row.createCell(1).setCellValue(-8);
            }
            wb.getCreationHelper().createFormulaEvaluator().evaluateAll();
            wb.write(out);

            assertThat(parser.parse(new ByteArrayInputStream(out.toByteArray())))
                    .extracting(tx -> tx.getDate().toLocalDate())
                    .containsExactly(LocalDate.of(2026, 3, 5), LocalDate.of(2026, 3, 5));
        }
    }

    @Test
    @DisplayName("Fatura em planilha: o id é o de quando o sinal e o título não eram lidos")
    void idDaFaturaNaoMuda() throws IOException {
        assertThat(parser.parse(planilha(
                new String[] { "date", "title", "amount" },
                new Object[][] { { "2026-03-05", "CAFE", 8 }, { "2026-03-05", "PADARIA", 8 },
                        { "2026-03-06", "Estorno CAFE", -8 }, { "2026-03-07", "Pagamento recebido", -500 } })))
                .extracting(ParsedTransaction::getExternalId)
                .containsExactly("XLSX-20260305-8-0-0", "XLSX-20260305-8-0-1",
                        "XLSX-20260306--8-0-0", "XLSX-20260307--500-0-0");
    }

    @Test
    @DisplayName("Cabeçalho parecido com o da fatura mantém o sinal da planilha")
    void cabecalhoParecidoNaoInverte() throws IOException {
        assertThat(parser.parse(planilha(
                new String[] { "date", "title", "amount", "balance" },
                new Object[][] { { "2026-03-05", "CAFE", -8, 100 } }))).singleElement()
                .extracting(ParsedTransaction::getType).isEqualTo("DEBIT");
    }

    @Test
    @DisplayName("Sem coluna de data ou de valor, recusa com mensagem que ensina")
    void recusaSemColunasObrigatorias() throws IOException {
        InputStream semValor = planilha(
                new String[] { "Data", "Descrição" },
                new Object[][] { { "05/03/2026", "X" } });

        assertThatThrownBy(() -> parser.parse(semValor))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Data e Valor");
    }

    @Test
    @DisplayName("Linha sem data ou com valor vazio é pulada, não derruba o arquivo")
    void linhaIncompletaEPulada() throws IOException {
        List<ParsedTransaction> lidas = parser.parse(planilha(
                new String[] { "Data", "Descrição", "Valor" },
                new Object[][] {
                        { "05/03/2026", "BOA", 10 },
                        { null, "SEM DATA", 20 },
                        { "07/03/2026", "SEM VALOR", null },
                        { "texto que não é data", "DATA RUIM", 30 },
                        { "08/03/2026", "VALOR EM BRANCO", "  " },
                        { null, "Total", "abc" },
                }));

        // Rodapé e linha de separação não são lançamento e não custam o extrato
        assertThat(lidas).extracting(ParsedTransaction::getDescription)
                .containsExactly("BOA");
    }

    @Test
    @DisplayName("Valor em texto como o banco escreve: milhar, cifrão e sinal")
    void leValorEmTextoBrasileiro() throws IOException {
        List<ParsedTransaction> lidas = parser.parse(planilha(
                new String[] { "Data", "Descrição", "Valor" },
                new Object[][] {
                        { "05/03/2026", "A", "1.234,56" },
                        { "05/03/2026", "B", "R$ 10,00" },
                        { "05/03/2026", "C", "-1.234,56" },
                        { "05/03/2026", "D", "-R$\u00A0609,79" },
                        { "05/03/2026", "E", "1.234" },
                        { "05/03/2026", "F", "-45.90" },
                }));

        assertThat(lidas).extracting(tx -> tx.getAmount().stripTrailingZeros().toPlainString())
                .containsExactly("1234.56", "10", "-1234.56", "-609.79", "1234", "-45.9");
    }

    @Test
    @DisplayName("Valor preenchido e ilegível recusa o arquivo e diz a linha")
    void valorIlegivelRecusaOArquivo() throws IOException {
        InputStream arquivo = planilha(
                new String[] { "Data", "Descrição", "Valor" },
                new Object[][] { { "05/03/2026", "BOA", 10 }, { "06/03/2026", "RUIM", "abc" } });

        assertThatThrownBy(() -> parser.parse(arquivo))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Linha 3")
                .hasMessageContaining("abc");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"1,234", "100,", "1.23.456,00", "100R$50", "1234567890123456"})
    @DisplayName("Texto fora da forma de um valor recusa como no CSV")
    void formaErradaRecusa(String escrito) throws IOException {
        InputStream arquivo = planilha(new String[] { "Data", "Valor" }, new Object[][] { { "05/03/2026", escrito } });

        assertThatThrownBy(() -> parser.parse(arquivo))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Linha 2")
                .hasMessageContaining(escrito);
    }

    @Test
    @DisplayName("Célula numérica maior que a coluna do banco recusa com a linha")
    void numeroMaiorQueAColuna() throws IOException {
        assertThat(parser.parse(planilha(new String[] { "Data", "Valor" },
                new Object[][] { { "05/03/2026", 123456789012345d } }))).hasSize(1);
        for (double grande : new double[] { 1e15, -1e15, 1e20 }) {
            InputStream arquivo = planilha(new String[] { "Data", "Valor" },
                    new Object[][] { { "05/03/2026", grande } });
            assertThatThrownBy(() -> parser.parse(arquivo))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Linha 2");
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"número", "data", "lógico", "fórmula", "fórmula sem resultado", "erro", "erro de fórmula"})
    @DisplayName("Primeira linha com célula que não é texto: a coluna fica sem nome, e nunca é erro 500")
    void cabecalhoQueNaoETexto(String tipo) throws IOException {
        // ao lado das colunas certas, a célula só não tem nome
        assertThat(parser.parse(cabecalhoCom(tipo, "Data", "Valor"))).singleElement()
                .satisfies(tx -> assertThat(tx.getAmount()).isEqualByComparingTo("-8"));
        // sem elas, o arquivo é recusado
        InputStream semColunas = cabecalhoCom(tipo, "Extrato", "Conta");
        assertThatThrownBy(() -> parser.parse(semColunas))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Data e Valor");
    }

    private InputStream cabecalhoCom(String tipo, String data, String valor) throws IOException {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("Extrato");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue(data);
            header.createCell(1).setCellValue(valor);
            Cell cell = header.createCell(2);
            switch (tipo) {
                case "número" -> cell.setCellValue(12.5);
                case "data" -> {
                    CellStyle style = wb.createCellStyle();
                    style.setDataFormat(wb.getCreationHelper().createDataFormat().getFormat("dd/mm/yyyy"));
                    cell.setCellStyle(style);
                    cell.setCellValue(LocalDate.of(2026, 3, 5));
                }
                case "lógico" -> cell.setCellValue(true);
                case "erro" -> cell.setCellErrorValue(FormulaError.DIV0.getCode());
                case "erro de fórmula" -> cell.setCellFormula("1/0");
                default -> cell.setCellFormula("2+3");
            }
            if (!tipo.equals("fórmula sem resultado")) {
                wb.getCreationHelper().createFormulaEvaluator().evaluateAll();
            }
            Row row = sheet.createRow(1);
            row.createCell(0).setCellValue("05/03/2026");
            row.createCell(1).setCellValue(-8);
            wb.write(out);
            return new ByteArrayInputStream(out.toByteArray());
        }
    }

    @Test
    @DisplayName("Valor calculado por fórmula entra; fórmula com erro recusa o arquivo")
    void valorDeFormula() throws IOException {
        assertThat(parser.parse(planilhaComFormula("-5*2.5", true))).singleElement()
                .satisfies(tx -> assertThat(tx.getAmount()).isEqualByComparingTo("-12.5"));

        InputStream comErro = planilhaComFormula("1/0", true);
        assertThatThrownBy(() -> parser.parse(comErro))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Linha 2");

        // salva sem o resultado: entraria como zero
        InputStream semResultado = planilhaComFormula("-5*2.5", false);
        assertThatThrownBy(() -> parser.parse(semResultado))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Linha 2");
    }

    private InputStream planilhaComFormula(String formula, boolean calculada) throws IOException {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("Extrato");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("Data");
            header.createCell(1).setCellValue("Valor");
            Row row = sheet.createRow(1);
            row.createCell(0).setCellValue("05/03/2026");
            row.createCell(1).setCellFormula(formula);
            if (calculada) wb.getCreationHelper().createFormulaEvaluator().evaluateAll();
            wb.write(out);
            return new ByteArrayInputStream(out.toByteArray());
        }
    }

    @Test
    @DisplayName("Descrição ausente vira vazio, nunca nulo")
    void descricaoAusenteViraVazio() throws IOException {
        List<ParsedTransaction> lidas = parser.parse(planilha(
                new String[] { "Data", "Valor" },
                new Object[][] { { "05/03/2026", 10 } }));

        assertThat(lidas.get(0).getDescription()).isEmpty();
    }

    @Test
    @DisplayName("Cada linha ganha id externo próprio: reimportar não duplica")
    void idExternoEEstavel() throws IOException {
        Object[][] linhas = { { "05/03/2026", "A", 10 }, { "05/03/2026", "B", 10 } };

        List<ParsedTransaction> primeira = parser.parse(
                planilha(new String[] { "Data", "Descrição", "Valor" }, linhas));
        List<ParsedTransaction> segunda = parser.parse(
                planilha(new String[] { "Data", "Descrição", "Valor" }, linhas));

        // Mesmo dia e mesmo valor em duas linhas: o id precisa distinguir as
        // duas, e precisa ser o MESMO na reimportação, senão a dedupe falha
        assertThat(primeira.get(0).getExternalId()).isNotEqualTo(primeira.get(1).getExternalId());
        assertThat(primeira).extracting(ParsedTransaction::getExternalId)
                .containsExactlyElementsOf(
                        segunda.stream().map(ParsedTransaction::getExternalId).toList());
    }

    @Test
    @DisplayName("Planilha .xls antiga recusa com a instrução do que fazer")
    void xlsAntigoRecusaComInstrucao() {
        // A mensagem crua do POI é indecifrável para quem exportou do banco
        byte[] ole2 = { (byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0,
                (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1 };

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(ole2)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(".xlsx");
    }

    @Test
    @DisplayName("Planilha só com cabeçalho devolve lista vazia, sem erro")
    void planilhaSemLinhasNaoEErro() throws IOException {
        assertThat(parser.parse(planilha(
                new String[] { "Data", "Descrição", "Valor" }, new Object[][] {})))
                .isEmpty();
    }
}
