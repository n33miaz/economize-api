package br.com.economize.service.statement.parser;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Component
public class TxtParser implements StatementParserStrategy {

    /** A data seguida de branco; o resto da linha é a descrição e o valor. */
    private static final Pattern START = Pattern.compile("(\\d{2}/\\d{2}/\\d{4})[\\s\\h]");

    /** Separadores de linha que o {@code readLine} não quebra. */
    private static final Pattern LINE_BREAK = Pattern.compile("[\\u0085\\u2028\\u2029]");

    /** Mais que isto numa linha não é cabeçalho. */
    private static final int MAX_HEADER_LENGTH = 1000;

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    @Override
    public StatementFormat format() {
        return StatementFormat.TXT;
    }

    @Override
    public List<ParsedTransaction> parse(InputStream input) {
        List<ParsedTransaction> result = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            long lineNumber = 0;
            Map<String, Integer> occurrences = new HashMap<>();
            CsvParser.HeaderInfo header = null;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                for (String part : LINE_BREAK.split(line)) {
                    if (part.indexOf('\t') >= 0 && part.length() <= MAX_HEADER_LENGTH) {
                        CsvParser.HeaderInfo found = CsvParser.tryHeader(part, 0, '\t');
                        if (found != null) header = found;
                    }
                    ParsedTransaction tx = parseLine(part, lineNumber, header, occurrences);
                    if (tx != null) result.add(tx);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Falha ao ler TXT", e);
        }
        return result;
    }

    private ParsedTransaction parseLine(String line, long lineNumber, CsvParser.HeaderInfo header,
                                        Map<String, Integer> occurrences) {
        Matcher start = START.matcher(line);
        if (!start.find()) return null;
        OffsetDateTime parsedDate;
        try {
            parsedDate = LocalDate.parse(start.group(1), DATE).atStartOfDay().atOffset(ZoneOffset.UTC);
        } catch (Exception e) {
            return null;
        }
        // Data sem valor não é lançamento: período do extrato, agência, taxa
        TextAmount amount = TextAmount.find(line, start.end(1), amountCell(line, start.group(1), header), lineNumber);
        if (amount == null) return null;
        BigDecimal value = amount.value();
        String desc = line.substring(start.end(1), amount.start()).trim();
        return ParsedTransaction.builder()
                .externalId(rowId("TXT", parsedDate, value, desc, occurrences))
                .type(value.signum() >= 0 ? "CREDIT" : "DEBIT")
                .amount(value)
                .description(desc)
                .date(parsedDate)
                .build();
    }

    /**
     * Onde está o valor na coluna que o cabeçalho nomeia. Só a tabulação separa
     * colunas sem dúvida, e só com a linha tendo as mesmas colunas do cabeçalho.
     *
     * @return -1 quando as colunas do arquivo não dizem
     */
    private static int amountCell(String line, String date, CsvParser.HeaderInfo header) {
        if (header == null) return -1;
        String[] cells = line.split("\t");
        if (cells.length != header.columns() || !cells[header.dateIdx()].strip().equals(date)) return -1;
        String cell = cells[header.amountIdx()];
        if (cell.isBlank()) return -1;
        int start = cell.indexOf(cell.strip());
        for (int i = 0; i < header.amountIdx(); i++) start += cells[i].length() + 1;
        return start;
    }

    /**
     * Id de uma linha que o banco não identificou: dia, valor, descrição e a
     * n-ésima ocorrência dessa trinca no arquivo, na mesma receita do CSV. A
     * posição da linha não entra: com ela, outra compra na mesma linha e data
     * de um segundo arquivo passava por já importada e se perdia.
     *
     * @param occurrences contagem do arquivo em leitura, um mapa novo por arquivo
     */
    static String rowId(String prefix, OffsetDateTime date, BigDecimal amount, String description,
                        Map<String, Integer> occurrences) {
        String text = description.strip().toLowerCase(Locale.ROOT);
        String key = prefix + "-" + date.toLocalDate().format(DateTimeFormatter.BASIC_ISO_DATE)
                + "-" + amount.stripTrailingZeros().toPlainString()
                + "-" + Integer.toHexString(text.hashCode());
        int occurrence = occurrences.merge(key, 1, Integer::sum) - 1;
        return key + "-" + occurrence;
    }
}
