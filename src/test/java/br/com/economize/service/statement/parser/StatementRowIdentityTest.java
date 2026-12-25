package br.com.economize.service.statement.parser;

import br.com.economize.config.StatementImportProperties;
import br.com.economize.model.BankTransaction;
import br.com.economize.model.StatementUpload;
import br.com.economize.model.User;
import br.com.economize.repository.BankTransactionRepository;
import br.com.economize.repository.CategoryRepository;
import br.com.economize.repository.StatementUploadRepository;
import br.com.economize.repository.UserRepository;
import br.com.economize.service.BankStatementService;
import br.com.economize.service.ConnectorAccountService;
import br.com.economize.service.StatementImportWriter;
import br.com.economize.service.event.DomainEventPublisher;
import br.com.economize.service.statement.category.AiCategorySuggester;
import br.com.economize.service.statement.category.CategorizationEngine;
import br.com.economize.service.statement.category.DescriptionNormalizer;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.codec.multipart.FilePart;
import reactor.core.publisher.Flux;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A identidade da linha importada, do arquivo até a gravação: parsers e
 * reconciliação de verdade, com uma lista no lugar do banco.
 *
 * <p>O hash do arquivo nunca é encontrado aqui, de propósito: é o caso do
 * extrato exportado de novo, em que só a identidade da linha evita duplicar.
 */
@DisplayName("Identidade da linha — nada se perde, nada duplica")
class StatementRowIdentityTest {

    private static final String EMAIL = "teste@economize.app";

    private final List<BankTransaction> gravadas = new ArrayList<>();
    private BankStatementService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        User user = User.builder().id(UUID.randomUUID()).email(EMAIL).name("Teste").password("x").build();
        UserRepository users = mock(UserRepository.class);
        when(users.findByEmail(EMAIL)).thenReturn(Optional.of(user));

        CategorizationEngine engine = mock(CategorizationEngine.class);
        when(engine.contextFor(any())).thenReturn(mock(CategorizationEngine.Context.class));
        when(engine.categorize(any(), anyString(), anyString(), anyBoolean()))
                .thenAnswer(inv -> new CategorizationEngine.Result(
                        null, null, null, DescriptionNormalizer.normalize(inv.getArgument(1))));

        StatementImportWriter writer = mock(StatementImportWriter.class);
        when(writer.write(any(StatementUpload.class), anyList(), anyCollection())).thenAnswer(inv -> {
            List<BankTransaction> novas = inv.getArgument(1);
            novas.forEach(this::gravar);
            StatementUpload upload = inv.getArgument(0);
            upload.setId(UUID.randomUUID());
            return upload;
        });

        BankTransactionRepository transactions = mock(BankTransactionRepository.class);
        when(transactions.findAllByUserIdAndDateGreaterThanEqualAndDateLessThanOrderByDateDesc(
                any(), any(), any())).thenAnswer(inv -> List.copyOf(gravadas));

        service = new BankStatementService(transactions, mock(StatementUploadRepository.class), users,
                new StatementParserFactory(List.of(new TxtParser(), new XlsxParser(), new CsvParser())),
                engine, mock(CategoryRepository.class), writer, mock(ConnectorAccountService.class),
                mock(DomainEventPublisher.class), mock(ObjectProvider.class), new StatementImportProperties());
    }

    /** A coluna guarda quatro casas: o valor volta do banco arredondado. */
    private void gravar(BankTransaction tx) {
        tx.setAmount(tx.getAmount().setScale(4, RoundingMode.HALF_UP));
        gravadas.add(tx);
    }

    private void gravarComIdAntigo(String id, String valor, String descricao) {
        gravar(BankTransaction.builder()
                .id(UUID.randomUUID())
                .transactionId(id)
                .type(valor.startsWith("-") ? "DEBIT" : "CREDIT")
                .amount(new BigDecimal(valor))
                .description(descricao)
                .normalizedDescription(DescriptionNormalizer.normalize(descricao))
                .date(LocalDate.of(2026, 3, 5).atStartOfDay().atOffset(ZoneOffset.UTC))
                .build());
    }

    private BankStatementService.ImportResult importar(String nome, byte[] conteudo) {
        FilePart part = mock(FilePart.class);
        when(part.filename()).thenReturn(nome);
        when(part.content()).thenReturn(Flux.just(new DefaultDataBufferFactory().wrap(conteudo)));
        return service.processFile(EMAIL, part).block();
    }

    private BankStatementService.ImportResult importarTxt(String conteudo) {
        return importar("extrato.txt", conteudo.getBytes(StandardCharsets.UTF_8));
    }

    private BankStatementService.ImportResult importarXlsx(Object[]... linhas) throws IOException {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("Extrato");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("Data");
            header.createCell(1).setCellValue("Descrição");
            header.createCell(2).setCellValue("Valor");
            for (int i = 0; i < linhas.length; i++) {
                Row row = sheet.createRow(i + 1);
                row.createCell(0).setCellValue((String) linhas[i][0]);
                row.createCell(1).setCellValue((String) linhas[i][1]);
                if (linhas[i][2] instanceof Number numero) {
                    row.createCell(2).setCellValue(numero.doubleValue());
                } else {
                    row.createCell(2).setCellValue((String) linhas[i][2]);
                }
            }
            wb.write(out);
            return importar("extrato.xlsx", out.toByteArray());
        }
    }

    @Test
    @DisplayName("Duas planilhas, mesma linha e data, valores diferentes: as duas compras entram")
    void xlsxMesmaLinhaEDataComOutroValor() throws IOException {
        importarXlsx(new Object[] { "05/03/2026", "MERCADO", -10.5 });
        importarXlsx(new Object[] { "05/03/2026", "FARMACIA", -32.9 });

        assertThat(gravadas).extracting(BankTransaction::getDescription)
                .containsExactly("MERCADO", "FARMACIA");
    }

    @Test
    @DisplayName("Dois TXT, mesma linha e data, valores diferentes: as duas compras entram")
    void txtMesmaLinhaEDataComOutroValor() {
        importarTxt("05/03/2026   MERCADO   -10,50");
        importarTxt("05/03/2026   FARMACIA   -32,90");

        assertThat(gravadas).extracting(BankTransaction::getDescription)
                .containsExactly("MERCADO", "FARMACIA");
    }

    @Test
    @DisplayName("A mesma planilha duas vezes não traz nada novo, nem com compras idênticas")
    void xlsxRepetidoNaoDuplica() throws IOException {
        Object[][] linhas = { { "05/03/2026", "CAFE", -8 }, { "05/03/2026", "CAFE", -8 },
                { "05/03/2026", "MERCADO", "-1.234,56" } };
        importarXlsx(linhas);
        BankStatementService.ImportResult segunda = importarXlsx(linhas);

        assertThat(segunda.transactionsImported()).isZero();
        assertThat(gravadas).hasSize(3);
    }

    @Test
    @DisplayName("O mesmo TXT com linhas a mais no topo não traz nada novo")
    void txtRepetidoNaoDuplica() {
        String linhas = """
                05/03/2026   CAFE   -8,00
                05/03/2026   CAFE   -8,00
                05/03/2026   MERCADO   -45,90
                """;
        importarTxt(linhas);
        BankStatementService.ImportResult segunda = importarTxt("EXTRATO\n\n" + linhas);

        assertThat(segunda.transactionsImported()).isZero();
        assertThat(gravadas).hasSize(3);
    }

    @Test
    @DisplayName("Planilha gravada com o id antigo e reenviada: a reconciliação absorve")
    void xlsxComIdAntigoNaoDuplica() throws IOException {
        gravarComIdAntigo("XLSX-1-2026-03-05T00:00Z", "-8", "CAFE");
        gravarComIdAntigo("XLSX-2-2026-03-05T00:00Z", "-8", "CAFE");
        // resultado de fórmula: a coluna arredondou, o arquivo não
        gravarComIdAntigo("XLSX-3-2026-03-05T00:00Z", "-33.333333333", "RATEIO");

        BankStatementService.ImportResult reenvio = importarXlsx(
                new Object[] { "05/03/2026", "CAFE", -8 },
                new Object[] { "05/03/2026", "CAFE", -8 },
                new Object[] { "05/03/2026", "RATEIO", -33.333333333 });

        assertThat(reenvio.transactionsImported()).isZero();
        assertThat(reenvio.reconciled()).isEqualTo(3);
        assertThat(gravadas).hasSize(3);
    }

    @Test
    @DisplayName("TXT gravado com o id antigo e reenviado: só entra a linha que faltava")
    void txtComIdAntigoNaoDuplica() {
        gravarComIdAntigo("TXT-0-05/03/2026", "-8.00", "CAFE");
        gravarComIdAntigo("TXT-1-05/03/2026", "-45.90", "MERCADO");

        BankStatementService.ImportResult reenvio = importarTxt("""
                05/03/2026   CAFE   -8,00
                05/03/2026   MERCADO   -45,90
                05/03/2026   PADARIA   -12,00
                """);

        assertThat(reenvio.transactionsImported()).isEqualTo(1);
        assertThat(gravadas).extracting(BankTransaction::getDescription)
                .containsExactly("CAFE", "MERCADO", "PADARIA");
    }

    @Test
    @DisplayName("TXT que tinha entrado com o sinal errado e é reenviado: a linha certa entra e a antiga fica")
    void txtLidoErradoEReenviado() {
        // "100,00-" entrava como 100,00
        gravarComIdAntigo("TXT-20260305-100-38d5a243-0", "100.00", "MERCADO");

        BankStatementService.ImportResult reenvio = importarTxt("05/03/2026   MERCADO   100,00-");

        assertThat(reenvio.transactionsImported()).isEqualTo(1);
        assertThat(gravadas).extracting(BankTransaction::getAmount)
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("100"), new BigDecimal("-100"));
    }

    @Test
    @DisplayName("O mesmo CSV de conta duas vezes não traz nada novo")
    void csvRepetidoNaoDuplica() {
        String linhas = """
                Data;Descrição;Valor
                05/03/2026;CAFE;-8,00
                05/03/2026;CAFE;-8,00
                05/03/2026;MERCADO;-1.234,56
                """;
        importarCsv(linhas);
        BankStatementService.ImportResult segunda = importarCsv("Extrato\n\n" + linhas);

        assertThat(segunda.transactionsImported()).isZero();
        assertThat(gravadas).hasSize(3);
    }

    @Test
    @DisplayName("Fatura gravada com o sinal antigo e reenviada: só entra a linha nova, com o sinal certo")
    void faturaComSinalAntigoNaoDuplica() {
        // a mesma linha, como era gravada antes: positiva, com este id
        gravarComIdAntigo("CSV-20260305-8.00-2e799d-0", "8.00", "CAFE");

        BankStatementService.ImportResult reenvio = importarCsv("""
                date,title,amount
                2026-03-05,CAFE,8.00
                2026-03-06,PADARIA,12.00
                """);

        assertThat(reenvio.transactionsImported()).isEqualTo(1);
        assertThat(gravadas).extracting(BankTransaction::getAmount)
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("8"), new BigDecimal("-12"));
    }

    private BankStatementService.ImportResult importarCsv(String conteudo) {
        return importar("extrato.csv", conteudo.getBytes(StandardCharsets.UTF_8));
    }
}
