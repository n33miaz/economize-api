package br.com.economize.service.statement.parser;

import br.com.economize.config.StatementImportProperties;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipInputStream;

@Slf4j
@Component
public class XlsxParser implements StatementParserStrategy {

    /** Usado pelos testes que montam o parser à mão; o Spring injeta o outro. */
    public XlsxParser() {
        this(new StatementImportProperties());
    }

    /**
     * Entradas por XLSX. Uma planilha real tem de 10 a 20 (XML da planilha,
     * estilos, strings, relações); o POI aceitaria até 1000.
     */
    private static final int MAX_ENTRIES = 100;

    /** Casas da coluna de valor no banco. */
    private static final int AMOUNT_SCALE = 4;

    private final StatementImportProperties limits;

    /**
     * XLSX é um ZIP de XML, e o XSSF monta a planilha inteira no heap: o que
     * custa memória é o tamanho EXPANDIDO. O POI já recusa razão de compressão
     * acima de 100:1 (padrão de {@code ZipSecureFile}), mas o teto por entrada
     * vinha em 4 GB — um arquivo de 10 MB comprimido "honestamente" a 1:90
     * viraria quase 1 GB de XML. O teto do POI é estático (vale para a JVM
     * inteira), por isso é aplicado uma vez aqui, no bean; a soma de todas as
     * entradas, que o POI não confere, é medida em {@link #checkExpansion}.
     */
    @Autowired
    public XlsxParser(StatementImportProperties limits) {
        this.limits = limits;
        ZipSecureFile.setMaxEntrySize(limits.getMaxXlsxEntrySize().toBytes());
    }

    @Override
    public StatementFormat format() {
        return StatementFormat.XLSX;
    }

    @Override
    public List<ParsedTransaction> parse(InputStream input) {
        List<ParsedTransaction> out = new ArrayList<>();
        byte[] bytes;
        try {
            bytes = input.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("Falha ao ler XLSX", e);
        }
        checkExpansion(bytes);
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            Sheet sheet = wb.getSheetAt(0);
            if (sheet == null) return out;
            Map<String, Integer> header = readHeader(sheet.getRow(sheet.getFirstRowNum()));
            // Layouts com cabeçalho próprio vêm ANTES do genérico: o relatório do
            // Mercado Pago não tem coluna "Data" nem "Valor" e cairia no erro de
            // "colunas obrigatórias" mesmo sendo um extrato perfeitamente legível
            MercadoPagoSettlementLayout mercadoPago = MercadoPagoSettlementLayout.detect(header);
            if (mercadoPago != null) {
                for (int i = sheet.getFirstRowNum() + 1; i <= sheet.getLastRowNum(); i++) {
                    Row row = sheet.getRow(i);
                    if (row == null) continue;
                    ParsedTransaction tx = mercadoPago.map(row, i + 1);
                    if (tx != null) out.add(tx);
                }
                return out;
            }
            int dateCol = pick(header, "data", "date");
            int descCol = pick(header, "descrição", "descricao", "description", "histórico", "historico",
                    "title");
            int amountCol = pick(header, "valor", "amount");
            if (dateCol < 0 || amountCol < 0) {
                throw new IllegalArgumentException("XLSX precisa ter colunas Data e Valor");
            }
            boolean card = CsvParser.isCardStatement(headerNames(sheet.getRow(sheet.getFirstRowNum())));
            Map<String, Integer> occurrences = new HashMap<>();
            for (int i = sheet.getFirstRowNum() + 1; i <= sheet.getLastRowNum(); i++) {
                Row row = sheet.getRow(i);
                if (row == null) continue;
                // sem data não é lançamento (rodapé, total): o valor nem é lido
                OffsetDateTime date = readDate(row.getCell(dateCol));
                if (date == null) continue;
                BigDecimal written = readNumber(row.getCell(amountCol), i + 1);
                if (written == null) continue;
                BigDecimal value = card ? written.negate() : written;
                String desc = descCol >= 0 ? readString(row.getCell(descCol)) : "";
                if (desc == null) desc = "";
                // Na fatura o id segue o de quando o sinal e o título não eram
                // lidos: a planilha já importada é reconhecida, e não duplica
                out.add(ParsedTransaction.builder()
                        .externalId(TxtParser.rowId("XLSX", date, written, card ? "" : desc, occurrences))
                        .type(value.signum() >= 0 ? "CREDIT" : "DEBIT")
                        .amount(value)
                        .description(desc)
                        .date(date)
                        .build());
            }
        } catch (org.apache.poi.UnsupportedFileFormatException e) {
            // .xls (formato OLE2 antigo) cai aqui — a mensagem crua do POI é indecifrável
            throw new IllegalArgumentException(
                    "Planilhas .xls antigas não são suportadas — exporte o extrato como .xlsx");
        } catch (IOException | RuntimeException e) {
            // As travas de ZIP do POI (razão de compressão, tamanho expandido)
            // chegam como IOException ou embrulhadas em runtime; sem esta
            // conversão a recusa sairia como 500 e mandaria procurar bug
            if (isZipLimit(e)) throw tooExpanded();
            if (e instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("Falha ao ler XLSX", e);
        }
        return out;
    }

    /**
     * Descomprime o ZIP inteiro num buffer descartável, só contando bytes, antes
     * de o POI montar qualquer coisa. O POI confere razão e tamanho POR
     * ENTRADA; um arquivo com dezenas de entradas, cada uma logo abaixo dos
     * tetos, passaria por ele e somaria centenas de MB. A conta usa o que foi
     * de fato descomprimido, nunca o tamanho declarado no ZIP, que é texto do
     * cliente. Um .xls (OLE2) não é ZIP: não tem entradas e segue para o POI,
     * que dá a mensagem própria de formato antigo.
     */
    private void checkExpansion(byte[] bytes) {
        long max = limits.getMaxXlsxExpandedSize().toBytes();
        long total = 0;
        int entries = 0;
        byte[] scratch = new byte[8192];
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            while (zip.getNextEntry() != null) {
                if (++entries > MAX_ENTRIES) throw tooExpanded();
                int n;
                while ((n = zip.read(scratch)) > 0) {
                    total += n;
                    if (total > max) throw tooExpanded();
                }
            }
        } catch (IOException e) {
            // ZIP corrompido: o POI vai recusar com a mensagem dele
            log.debug("XLSX: pré-checagem do ZIP falhou, seguindo para o POI: {}", e.getMessage());
        }
    }

    private static IllegalArgumentException tooExpanded() {
        return new IllegalArgumentException(
                "A planilha se expande além do limite aceito para um extrato. "
                        + "Exporte um período menor ou use OFX/CSV.");
    }

    private static boolean isZipLimit(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String msg = t.getMessage();
            if (msg != null && (msg.contains("Zip bomb") || msg.contains("ZipSecureFile"))) return true;
        }
        return false;
    }

    private Map<String, Integer> readHeader(Row row) {
        Map<String, Integer> map = new HashMap<>();
        if (row == null) return map;
        for (int i = 0; i < row.getLastCellNum(); i++) {
            Cell cell = row.getCell(i);
            if (cell == null) continue;
            map.put(headerName(cell), i);
        }
        return map;
    }

    /** Todos os nomes na ordem; no mapa as células vazias se juntam numa só. */
    private static List<String> headerNames(Row row) {
        List<String> names = new ArrayList<>();
        for (Cell cell : row) names.add(headerName(cell));
        return names;
    }

    private static String headerName(Cell cell) {
        return cell.getStringCellValue().toLowerCase().trim();
    }

    private int pick(Map<String, Integer> header, String... keys) {
        for (String key : keys) {
            Integer idx = header.get(key);
            if (idx != null) return idx;
        }
        return -1;
    }

    // bancos exportam a coluna de data ora como célula de data, ora como texto
    private static final List<DateTimeFormatter> TEXT_DATE_FORMATS = List.of(
            DateTimeFormatter.ofPattern("dd/MM/yyyy"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd"),
            DateTimeFormatter.ofPattern("dd-MM-yyyy"));

    private OffsetDateTime readDate(Cell cell) {
        if (cell == null) return null;
        CellType type = contentType(cell);
        if (type == CellType.NUMERIC
                && DateUtil.isCellDateFormatted(cell)) {
            // getDateCellValue() interpreta o serial do Excel no fuso da JVM: num
            // container fora de UTC o dia 01 viraria o último dia do mês anterior
            // e a transação cairia no mês errado da análise
            return cell.getLocalDateTimeCellValue().toLocalDate().atStartOfDay().atOffset(ZoneOffset.UTC);
        }
        if (type == CellType.STRING) {
            String raw = cell.getStringCellValue().trim();
            for (DateTimeFormatter format : TEXT_DATE_FORMATS) {
                try {
                    return LocalDate.parse(raw, format).atStartOfDay().atOffset(ZoneOffset.UTC);
                } catch (Exception ignored) {
                    // tenta o próximo formato
                }
            }
        }
        return null;
    }

    /** O tipo do que a célula mostra: na fórmula, o do resultado salvo. */
    static CellType contentType(Cell cell) {
        return cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
    }

    /** Nulo só quando a célula está vazia; preenchida e ilegível recusa o arquivo. */
    static BigDecimal readNumber(Cell cell, int lineNumber) {
        if (cell == null) return null;
        CellType type = contentType(cell);
        // Fórmula salva sem o resultado: o POI responderia zero
        if (cell instanceof XSSFCell xssf && cell.getCellType() == CellType.FORMULA && xssf.getRawValue() == null) {
            throw AmountReader.unreadable(cell.toString(), lineNumber);
        }
        BigDecimal value = switch (type) {
            case BLANK -> null;
            case NUMERIC -> BigDecimal.valueOf(cell.getNumericCellValue());
            case STRING -> AmountReader.read(cell.getStringCellValue(), lineNumber);
            default -> throw AmountReader.unreadable(cell.toString(), lineNumber);
        };
        // A conta em ponto flutuante traz mais casas do que o banco guarda; sem
        // arredondar igual, o reenvio não casaria com a linha já gravada
        return value == null || value.scale() <= AMOUNT_SCALE
                ? value : value.setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
    }

    private String readString(Cell cell) {
        if (cell == null) return "";
        cell.setCellType(org.apache.poi.ss.usermodel.CellType.STRING);
        return cell.getStringCellValue();
    }
}
