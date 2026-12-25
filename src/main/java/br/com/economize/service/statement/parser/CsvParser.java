package br.com.economize.service.statement.parser;

import br.com.economize.config.StatementImportProperties;
import br.com.economize.service.RefundReconciliationService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * CSVs de banco brasileiro não são uniformes: o Inter põe 4 linhas de resumo
 * antes do cabeçalho e separa a operação (Histórico) da contraparte
 * (Descrição); o Nubank traz uma coluna Identificador com o mesmo UUID do
 * FITID do OFX. Este parser localiza o cabeçalho onde estiver, resolve as
 * colunas por nome flexível e usa o ID do banco quando ele existe.
 */
@Slf4j
@Component
public class CsvParser implements StatementParserStrategy {

    private static final DateTimeFormatter DAY_FIRST = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final DateTimeFormatter MONTH_FIRST = DateTimeFormatter.ofPattern("MM/dd/yyyy");

    /** Na ordem de preferência: o arquivo que cabe nas duas é lido com o dia primeiro. */
    private static final List<DateTimeFormatter> SLASH_FORMATS = List.of(DAY_FIRST, MONTH_FIRST);

    /** Estes não se confundem com nenhum outro, e valem ao lado de qualquer ordem com barra. */
    private static final List<DateTimeFormatter> UNAMBIGUOUS_FORMATS = List.of(
            DateTimeFormatter.ofPattern("yyyy-MM-dd"),
            DateTimeFormatter.ofPattern("dd-MM-yyyy"));

    private static final int HEADER_SEARCH_LIMIT = 20;
    private static final Pattern ACCENTS = Pattern.compile("\\p{M}+");

    /**
     * Cabeçalhos da exportação de fatura de cartão, comparados inteiros. Só
     * neles o sinal é o contrário do extrato: compra positiva, pagamento e
     * estorno negativos. Quem decide é o cabeçalho, nunca os valores.
     */
    private static final Set<List<String>> CARD_HEADERS = Set.of(
            List.of("date", "title", "amount"),
            List.of("date", "category", "title", "amount"));

    /**
     * Vale para CSV e XLSX; os nomes vêm em minúsculas, na ordem do arquivo.
     * Célula vazia nas pontas não conta: é o delimitador que sobra no fim da
     * linha, ou a célula só formatada da planilha.
     */
    static boolean isCardStatement(List<String> names) {
        int from = 0;
        int to = names.size();
        while (from < to && names.get(from).isBlank()) from++;
        while (to > from && names.get(to - 1).isBlank()) to--;
        return CARD_HEADERS.contains(names.subList(from, to));
    }

    private final StatementImportProperties limits;

    /** Usado pelos testes que montam o parser à mão; o Spring injeta o outro. */
    public CsvParser() {
        this(new StatementImportProperties());
    }

    @Autowired
    public CsvParser(StatementImportProperties limits) {
        this.limits = limits;
    }

    @Override
    public StatementFormat format() {
        return StatementFormat.CSV;
    }

    @Override
    public List<ParsedTransaction> parse(InputStream input) {
        String content = decode(input);
        // Conta as linhas ANTES de materializar a lista: daqui para baixo o
        // conteúdo é copiado algumas vezes (lista, junção do corpo, registros), e
        // um arquivo com centenas de milhares de linhas multiplicaria o custo. O
        // serviço confere o teto de novo depois do parse, para todos os formatos;
        // a folga aqui é a do preâmbulo que alguns bancos põem antes do cabeçalho.
        long lineCount = content.lines().count();
        if (lineCount > (long) limits.getMaxRows() + HEADER_SEARCH_LIMIT) {
            throw new IllegalArgumentException("O arquivo tem mais de " + limits.getMaxRows()
                    + " lançamentos. Exporte um período menor do extrato.");
        }
        List<String> lines = content.lines().toList();

        HeaderInfo header = findHeader(lines);
        if (header == null) {
            throw new IllegalArgumentException(
                    "CSV sem cabeçalho reconhecível — esperado colunas de Data e Valor");
        }

        List<Line> rows = new ArrayList<>();
        String body = String.join("\n", lines.subList(header.lineIndex + 1, lines.size()));

        try (CSVParser parser = new CSVParser(new StringReader(body), format(header.delimiter))) {
            Iterator<CSVRecord> records = parser.iterator();
            while (true) {
                // onde o próximo registro começa: é a linha da aspa solta, e não
                // aquela em que o leitor desistiu de achar o par dela
                int firstLine = header.lineIndex + 1 + (int) parser.getCurrentLineNumber();
                while (firstLine < lines.size() && lines.get(firstLine).isEmpty()) firstLine++;
                CSVRecord rec;
                try {
                    if (!records.hasNext()) break;
                    rec = records.next();
                } catch (UncheckedIOException e) {
                    throw strayQuote(firstLine + 1);
                }
                int quote = swallowingQuote(rec, header, lines, firstLine);
                if (quote >= 0) throw strayQuote(quote + 1);
                rows.add(new Line(rec, header.lineIndex + 1 + parser.getCurrentLineNumber()));
            }
        } catch (IOException e) {
            throw new IllegalStateException("Falha ao ler CSV", e);
        }

        DateTimeFormatter slashFormat = slashFormat(rows, header);
        // n-ésima ocorrência do mesmo (data, valor, descrição) dentro do arquivo:
        // torna o id posicional estável entre exportações de janelas diferentes
        Map<String, Integer> occurrences = new HashMap<>();
        List<ParsedTransaction> result = new ArrayList<>();
        for (Line row : rows) {
            ParsedTransaction tx = mapRow(row, header, slashFormat, occurrences);
            if (tx != null) result.add(tx);
        }
        return result;
    }

    /**
     * A ordem de dia e mês é uma só no arquivo: a primeira que lê todas as
     * datas dele. Escolhida linha a linha, 03/04 e 03/15 do mesmo mês iam para
     * meses diferentes. Texto que não é data em formato nenhum (rodapé, total)
     * não opina: a linha dele é pulada.
     */
    private DateTimeFormatter slashFormat(List<Line> rows, HeaderInfo header) {
        List<Line> dated = rows.stream()
                .filter(row -> cell(row.rec, header.amountIdx) != null)
                .filter(row -> {
                    String raw = cell(row.rec, header.dateIdx);
                    return raw != null && parseDate(raw) != null;
                })
                .toList();
        for (DateTimeFormatter format : SLASH_FORMATS) {
            if (dated.stream().allMatch(row -> parseDate(cell(row.rec, header.dateIdx), format) != null)) {
                return format;
            }
        }
        Line first = dated.stream()
                .filter(row -> parseDate(cell(row.rec, header.dateIdx), DAY_FIRST) == null)
                .findFirst().orElseThrow();
        throw AmountReader.unreadable("a data", cell(first.rec, header.dateIdx), first.number);
    }

    /**
     * Uma aspa solta pode achar par numa linha de baixo, e os lançamentos entre
     * as duas viram texto da descrição. Quebra de linha dentro de aspas é aceita;
     * outra linha com data no lugar da data, não, nem quando cada linha do
     * arquivo por onde a célula passa tem, sozinha, todas as colunas. Linha vazia
     * não conta: ela não diz nada sobre as outras.
     *
     * @return a linha onde a aspa abre, contada do zero, ou -1
     */
    private int swallowingQuote(CSVRecord rec, HeaderInfo header, List<String> lines, int firstLine) {
        int open = firstLine;
        for (int column = 0; column < rec.size(); column++) {
            String cell = rec.get(column);
            int breaks = (int) cell.chars().filter(c -> c == '\n').count();
            if (breaks == 0) continue;
            if (hasDatedLine(cell, column, header) || lines.subList(open, open + breaks + 1).stream()
                    .filter(line -> !line.isBlank())
                    .allMatch(line -> line.chars().filter(c -> c == header.delimiter).count() >= header.columns - 1)) {
                return open;
            }
            open += breaks;
        }
        return -1;
    }

    private boolean hasDatedLine(String cell, int column, HeaderInfo header) {
        // a primeira linha da célula começa na coluna dela; as outras, na primeira do arquivo
        int dateIdx = header.dateIdx - column;
        for (String line : cell.lines().toList()) {
            if (dateIdx >= 0) {
                String[] cells = line.split(Pattern.quote(String.valueOf(header.delimiter)), dateIdx + 2);
                // a data sozinha na linha é texto; com outra célula ao lado, é lançamento
                if (cells.length > Math.max(dateIdx, 1) && parseDate(cells[dateIdx].trim()) != null) return true;
            }
            dateIdx = header.dateIdx;
        }
        return false;
    }

    private static IllegalArgumentException strayQuote(long lineNumber) {
        return new IllegalArgumentException("Linha " + lineNumber + ": há aspas sem par. "
                + "Nada foi importado; corrija as aspas e envie o arquivo de novo.");
    }

    /** O mesmo leitor para o cabeçalho e para as linhas. */
    private static CSVFormat format(char delimiter) {
        return CSVFormat.DEFAULT.builder()
                .setDelimiter(delimiter)
                .setIgnoreEmptyLines(true)
                .setIgnoreSurroundingSpaces(true)
                .build();
    }

    private ParsedTransaction mapRow(Line row, HeaderInfo header, DateTimeFormatter slashFormat,
                                     Map<String, Integer> occurrences) {
        CSVRecord rec = row.rec;
        String rawDate = cell(rec, header.dateIdx);
        String rawAmount = cell(rec, header.amountIdx);
        if (rawDate == null || rawAmount == null) return null;

        OffsetDateTime date = parseDate(rawDate, slashFormat);
        if (date == null) {
            log.warn("Data CSV inválida '{}', ignorando linha", rawDate);
            return null;
        }
        BigDecimal written = AmountReader.read(rawAmount, row.number);
        if (written == null) return null;
        BigDecimal value = header.card ? written.negate() : written;

        // Inter: Histórico ("Pix enviado") + Descrição ("Fulano") juntos formam a
        // mesma identidade que o app de notificação/OFX enxerga
        StringBuilder desc = new StringBuilder();
        for (int idx : header.descIdxs) {
            String part = cell(rec, idx);
            if (part != null) {
                if (desc.length() > 0) desc.append(' ');
                desc.append(part);
            }
        }
        String description = desc.toString().trim();

        String bankId = header.idIdx >= 0 ? cell(rec, header.idIdx) : null;
        // O id usa o valor como está no arquivo: a fatura importada antes de o
        // sinal ser lido certo é reconhecida, e o reenvio não a duplica. A
        // data do id também é a da leitura linha a linha, pelo mesmo motivo
        String externalId = bankId != null ? bankId
                : positionalId(parseDate(rawDate), written, description, occurrences);

        // A mesma regra da conexão bancária: dinheiro que entra no cartão nunca é
        // receita. Estorno anunciado é neutro; o resto é o pagamento da fatura
        boolean cardCredit = header.card && value.signum() > 0;
        boolean refund = cardCredit && RefundReconciliationService.anunciaEstorno(description);

        return ParsedTransaction.builder()
                .externalId(externalId)
                .type(value.signum() >= 0 ? "CREDIT" : "DEBIT")
                .amount(value)
                .description(description)
                .date(date)
                .internalTransfer(cardCredit && !refund)
                .refunded(refund)
                .build();
    }

    private String positionalId(OffsetDateTime date, BigDecimal value, String description,
                                Map<String, Integer> occurrences) {
        String day = date.toLocalDate().format(DateTimeFormatter.BASIC_ISO_DATE);
        String amount = value.toPlainString();
        // String.hashCode é estável por especificação — a chave sobrevive a reexports
        String descHash = Integer.toHexString(description.toLowerCase(Locale.ROOT).hashCode());
        String key = day + "|" + amount + "|" + descHash;
        int occurrence = occurrences.merge(key, 1, Integer::sum) - 1;
        return "CSV-" + day + "-" + amount + "-" + descHash + "-" + occurrence;
    }

    // --- Localização do cabeçalho ---

    private HeaderInfo findHeader(List<String> lines) {
        int limit = Math.min(lines.size(), HEADER_SEARCH_LIMIT);
        for (int i = 0; i < limit; i++) {
            String line = lines.get(i);
            if (line == null || line.isBlank()) continue;
            for (char delimiter : new char[]{';', ','}) {
                HeaderInfo info = tryHeader(line, i, delimiter);
                if (info != null) return info;
            }
        }
        return null;
    }

    /** @return nulo quando a linha não nomeia as colunas de data e de valor */
    static HeaderInfo tryHeader(String line, int lineIndex, char delimiter) {
        List<String> names = headerNames(line, delimiter);
        if (names.size() < 2) return null;

        int dateIdx = -1;
        int amountIdx = -1;
        int idIdx = -1;
        int historicoIdx = -1;
        int descricaoIdx = -1;

        for (int i = 0; i < names.size(); i++) {
            String name = names.get(i);
            if (name.isEmpty()) continue;
            if (dateIdx < 0 && (name.equals("data") || name.equals("date") || name.startsWith("data "))) {
                dateIdx = i;
            } else if (amountIdx < 0 && (name.equals("valor") || name.equals("amount") || name.startsWith("valor "))) {
                amountIdx = i;
            } else if (idIdx < 0 && (name.equals("identificador") || name.equals("id") || name.equals("identifier"))) {
                idIdx = i;
            } else if (historicoIdx < 0 && name.startsWith("historico")) {
                historicoIdx = i;
            } else if (descricaoIdx < 0 && (name.startsWith("descricao") || name.equals("description")
                    || name.equals("title") || name.startsWith("lancamento") || name.startsWith("estabelecimento")
                    // "Movimentacao" e como o Flash (vale refeicao) chama a
                    // coluna. Sem ela, o cabecalho AINDA era aceito — data e
                    // valor bastam — e as 15 linhas entravam com descricao
                    // VAZIA: nada para categorizar, nada para reconhecer, um
                    // extrato importado que nao diz o que foi comprado
                    || name.startsWith("movimentacao"))) {
                descricaoIdx = i;
            }
        }

        if (dateIdx < 0 || amountIdx < 0) return null;

        List<Integer> descIdxs = new ArrayList<>();
        if (historicoIdx >= 0) descIdxs.add(historicoIdx);
        if (descricaoIdx >= 0) descIdxs.add(descricaoIdx);

        // o delimitador que sobra no fim do cabeçalho não é coluna
        int columns = names.size();
        while (names.get(columns - 1).isEmpty()) columns--;

        return new HeaderInfo(lineIndex, delimiter, columns, dateIdx, amountIdx, idIdx, descIdxs,
                isCardStatement(names) && delimiter == ',');
    }

    private static List<String> headerNames(String line, char delimiter) {
        try (CSVParser parser = new CSVParser(new StringReader(line), format(delimiter))) {
            return parser.stream().findFirst().stream()
                    .flatMap(CSVRecord::stream)
                    .map(CsvParser::normalizeHeader)
                    .toList();
        } catch (IOException | UncheckedIOException e) {
            return looseHeaderNames(line, delimiter);
        }
    }

    /**
     * Aspas soltas numa coluna não escondem as outras: a célula com aspas
     * fechadas é lida inteira, para o delimitador dentro dela não deslocar as
     * colunas, e a de aspas soltas vai só até o delimitador. Toda célula termina
     * no seu próprio delimitador, inclusive a vazia.
     */
    private static List<String> looseHeaderNames(String line, char delimiter) {
        List<String> names = new ArrayList<>();
        int start = 0;
        while (true) {
            int first = skipSpaces(line, start, delimiter);
            int close = first < line.length() && line.charAt(first) == '"' ? closingQuote(line, first) : -1;
            int end = close < 0 ? -1 : skipSpaces(line, close + 1, delimiter);
            boolean quoted = end >= 0 && (end == line.length() || line.charAt(end) == delimiter);
            if (!quoted) {
                end = line.indexOf(delimiter, start);
                if (end < 0) end = line.length();
            }
            names.add(normalizeHeader(quoted ? line.substring(first + 1, close) : line.substring(start, end)));
            if (end == line.length()) return names;
            start = end + 1;
        }
    }

    private static int skipSpaces(String line, int from, char delimiter) {
        int i = from;
        while (i < line.length() && line.charAt(i) != delimiter && Character.isWhitespace(line.charAt(i))) i++;
        return i;
    }

    /** Aspas dobradas dentro da célula são texto; -1 quando a célula não fecha. */
    private static int closingQuote(String line, int open) {
        int i = line.indexOf('"', open + 1);
        while (i >= 0 && i + 1 < line.length() && line.charAt(i + 1) == '"') i = line.indexOf('"', i + 2);
        return i;
    }

    private static String normalizeHeader(String raw) {
        String lower = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return ACCENTS.matcher(Normalizer.normalize(lower, Normalizer.Form.NFD)).replaceAll("");
    }

    // --- Auxiliares ---

    private String cell(CSVRecord rec, int idx) {
        if (idx < 0 || idx >= rec.size()) return null;
        String value = rec.get(idx);
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** A data em qualquer formato aceito, com o dia primeiro sempre que couber. */
    private OffsetDateTime parseDate(String raw) {
        OffsetDateTime dayFirst = parseDate(raw, DAY_FIRST);
        return dayFirst != null ? dayFirst : parseDate(raw, MONTH_FIRST);
    }

    /** @param slashFormat a ordem de dia e mês das datas com barra */
    private OffsetDateTime parseDate(String raw, DateTimeFormatter slashFormat) {
        OffsetDateTime date = tryDate(raw, slashFormat);
        for (DateTimeFormatter format : UNAMBIGUOUS_FORMATS) {
            if (date == null) date = tryDate(raw, format);
        }
        return date;
    }

    private static OffsetDateTime tryDate(String raw, DateTimeFormatter format) {
        try {
            return LocalDate.parse(raw, format).atStartOfDay().atOffset(ZoneOffset.UTC);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /**
     * UTF-8 estrito primeiro; se houver byte inválido, o arquivo veio do mundo
     * Windows (cp1252) — melhor que deixar replacement chars na descrição.
     */
    private String decode(InputStream input) {
        try {
            byte[] bytes = input.readAllBytes();
            int offset = bytes.length >= 3
                    && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF
                    ? 3 : 0;
            ByteBuffer buffer = ByteBuffer.wrap(bytes, offset, bytes.length - offset);
            try {
                return StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(buffer)
                        .toString();
            } catch (CharacterCodingException e) {
                return new String(bytes, offset, bytes.length - offset, Charset.forName("windows-1252"));
            }
        } catch (IOException e) {
            throw new IllegalStateException("Falha ao ler CSV", e);
        }
    }

    /** O registro lido e a linha do arquivo onde ele termina, para a mensagem. */
    private record Line(CSVRecord rec, long number) {
    }

    record HeaderInfo(int lineIndex, char delimiter, int columns, int dateIdx, int amountIdx,
                      int idIdx, List<Integer> descIdxs, boolean card) {
    }
}
