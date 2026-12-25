package br.com.economize.service.statement.parser;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * O parser de extrato em texto puro (EC-155).
 *
 * <p>É o formato mais bagunçado que entra no sistema: cada banco alinha as
 * colunas do seu jeito, põe ou não o "R$", usa ponto ou espaço no milhar. O
 * parser trabalha por expressão regular, e regex sem teste é a definição de
 * código que ninguém sabe o que faz.
 */
@DisplayName("TxtParser — o extrato em texto puro")
class TxtParserTest {

    private final TxtParser parser = new TxtParser();

    private List<ParsedTransaction> ler(String conteudo) {
        InputStream input = new ByteArrayInputStream(conteudo.getBytes(StandardCharsets.UTF_8));
        return parser.parse(input);
    }

    @Test
    @DisplayName("Declara o formato que atende")
    void declaraOFormato() {
        assertThat(parser.format()).isEqualTo(StatementFormat.TXT);
    }

    @Test
    @DisplayName("Lê data, descrição e valor de uma linha comum")
    void leLinhaComum() {
        List<ParsedTransaction> lidas = ler("05/03/2026   SUPERMERCADO SILVA   -150,75");

        assertThat(lidas).hasSize(1);
        ParsedTransaction tx = lidas.get(0);
        assertThat(tx.getDate().toLocalDate()).isEqualTo(LocalDate.of(2026, 3, 5));
        assertThat(tx.getDate().getOffset()).isEqualTo(ZoneOffset.UTC);
        assertThat(tx.getDescription()).isEqualTo("SUPERMERCADO SILVA");
        assertThat(tx.getAmount()).isEqualByComparingTo("-150.75");
        assertThat(tx.getType()).isEqualTo("DEBIT");
    }

    @Test
    @DisplayName("Aceita o R$ colado ou separado do número")
    void aceitaSimboloDeMoeda() {
        assertThat(ler("05/03/2026   PADARIA   R$ 12,50").get(0).getAmount())
                .isEqualByComparingTo("12.50");
        assertThat(ler("05/03/2026   PADARIA   R$12,50").get(0).getAmount())
                .isEqualByComparingTo("12.50");
        assertThat(ler("05/03/2026   PADARIA   -R$ 12,50").get(0).getAmount())
                .isEqualByComparingTo("-12.50");
    }

    @Test
    @DisplayName("Milhar com ponto vira número, não vira centavo trocado")
    void milharComPonto() {
        // "4.400,00" lido como decimal americano seria R$ 4,40
        assertThat(ler("05/03/2026   SALARIO EMPRESA   4.400,00").get(0).getAmount())
                .isEqualByComparingTo("4400.00");
    }

    @Test
    @DisplayName("Milhar com espaço também é aceito")
    void milharComEspaco() {
        assertThat(ler("05/03/2026   TRANSFERENCIA   1 234,56").get(0).getAmount())
                .isEqualByComparingTo("1234.56");
    }

    @Test
    @DisplayName("Valor sem centavos é lido como inteiro")
    void valorSemCentavos() {
        assertThat(ler("05/03/2026   PIX RECEBIDO   500").get(0).getAmount())
                .isEqualByComparingTo("500");
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "-1234,56     | -1234.56",
            "1234,56      | 1234.56",
            "12345,6      | 12345.6",
            "-1.234,56    | -1234.56",
            "1.234.567,89 | 1234567.89",
            "10,00        | 10.00",
            "R$ 1234,56   | 1234.56",
            "-R$1234,56   | -1234.56",
            "1234         | 1234"
    })
    @DisplayName("O valor é lido inteiro, com ou sem separador de milhar")
    void valorLidoInteiro(String escrito, String esperado) {
        assertThat(ler("05/03/2026   MERCADO   " + escrito)).singleElement().satisfies(tx -> {
            assertThat(tx.getAmount()).isEqualByComparingTo(esperado);
            assertThat(tx.getDescription()).isEqualTo("MERCADO");
        });
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "-1234,56   8765,43 | -1234.56",
            "-150,75 1.234,56   | -150.75",
            "-500 1234,56       | -500",
            "45,00 900,00       | 45.00",
            "R$ 45 90,00        | 45",
            "100,00 D 900,00 C  | -100.00",
            // o número inteiro só é o valor quando a linha não tem outro
            "500 1234,56        | 1234.56"
    })
    @DisplayName("A coluna de saldo depois do valor não entra nele")
    void saldoAoLadoNaoEntraNoValor(String colunas, String esperado) {
        assertThat(ler("05/03/2026   MERCADO   " + colunas).get(0).getAmount())
                .isEqualByComparingTo(esperado);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"R$\t50,00", "-R$\t50,00"})
    @DisplayName("Tabulação entre o R$ e o número não descarta a linha")
    void tabulacaoDepoisDoCifrao(String escrito) {
        assertThat(ler("05/03/2026\tMERCADO\t" + escrito)).singleElement().satisfies(tx -> {
            assertThat(tx.getAmount()).isEqualByComparingTo(escrito.startsWith("-") ? "-50.00" : "50.00");
            assertThat(tx.getDescription()).isEqualTo("MERCADO");
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"1\t234,00", "R$\t1\t234,00", "-\t50,00", "$50,00"})
    @DisplayName("Valor que não dá para ler recusa o arquivo e diz a linha")
    void valorIlegivelRecusaOArquivo(String escrito) {
        // a tabulação separa colunas: "1<tab>234,00" pode ser 1, 234 ou 1234
        assertThatThrownBy(() -> ler("EXTRATO\n05/03/2026\tPADARIA\t-8,00\n05/03/2026\tMERCADO\t" + escrito))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Linha 3")
                .hasMessageContaining(escrito);
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "+100,00       | 100.00",
            "-100,00       | -100.00",
            "R$-100,00     | -100.00",
            "R$ -100,00    | -100.00",
            "-R$ 100,00    | -100.00",
            "- R$ 100,00   | -100.00",
            "- R$ 1.234,56 | -1234.56",
            "100,00-       | -100.00",
            "R$ 100,00-    | -100.00",
            "100,00 C      | 100.00",
            "100,00 D      | -100.00",
            "-100,00 D     | -100.00",
            "1.234,56   D  | -1234.56",
            "500 D         | -500"
    })
    @DisplayName("O sinal vale em todas as escritas do extrato")
    void sinalEmTodasAsEscritas(String escrito, String esperado) {
        assertThat(ler("05/03/2026 MERCADO " + escrito)).singleElement().satisfies(tx -> {
            assertThat(tx.getAmount()).isEqualByComparingTo(esperado);
            assertThat(tx.getType()).isEqualTo(esperado.startsWith("-") ? "DEBIT" : "CREDIT");
            assertThat(tx.getDescription()).isEqualTo("MERCADO");
        });
    }

    @ParameterizedTest(name = "{0} -> {1}, {2}")
    @CsvSource(delimiter = '|', value = {
            "MERCADO - 100,00       | -100     | MERCADO",
            "MERCADO -   100,00     | -100     | MERCADO",
            "MERCADO -\u00A0100,00 | -100     | MERCADO",
            "MERCADO - 100          | -100     | MERCADO",
            "MERCADO - 100,00 D     | -100     | MERCADO",
            "MERCADO - R$ 100,00    | -100     | MERCADO",
            "MERCADO - 100,00 900,00 | -100    | MERCADO",
            "MERCADO - -100,00      | -100     | MERCADO -",
            "MERCADO - CENTRO 100,00 | 100     | MERCADO - CENTRO"
    })
    @DisplayName("O traço separado do valor só por brancos é o sinal dele")
    void tracoSoltoEOSinal(String linha, String valor, String descricao) {
        assertThat(ler("05/03/2026 " + linha)).singleElement().satisfies(tx -> {
            assertThat(tx.getAmount()).isEqualByComparingTo(valor);
            assertThat(tx.getDescription()).isEqualTo(descricao);
        });
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "100,00D        | -100",
            "100.00D        | -100",
            "1234.56D       | -1234.56",
            "100,00C        | 100",
            "-100,00D       | -100",
            "100,00-D       | -100",
            "R$ 100,00D     | -100",
            "100,00D 900,00 | -100",
            "100,00D 900,00C | -100"
    })
    @DisplayName("C ou D colado no número com centavos é a mesma marca que o separado")
    void marcaColada(String escrito, String esperado) {
        assertThat(ler("05/03/2026 MERCADO " + escrito)).singleElement().satisfies(tx -> {
            assertThat(tx.getAmount()).isEqualByComparingTo(esperado);
            assertThat(tx.getDescription()).isEqualTo("MERCADO");
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"100.00+", "100,00+", "R$ 100,00+", "100,00+ C", "100,00+C"})
    @DisplayName("O mais depois do número é aceito como o menos")
    void maisDepoisDoNumero(String escrito) {
        assertThat(ler("05/03/2026 MERCADO " + escrito)).singleElement()
                .satisfies(tx -> assertThat(tx.getAmount()).isEqualByComparingTo("100"));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"Valor (R$) 45,00", "saque em R$ na loja 45,00", "CODIGO 3.1.01 45,00",
            "TECIDO V2.50 45,00"})
    @DisplayName("Cifrão sem número e código na descrição não escondem o valor")
    void textoNaoEscondeOValor(String linha) {
        assertThat(ler("05/03/2026 " + linha)).singleElement()
                .satisfies(tx -> assertThat(tx.getAmount()).isEqualByComparingTo("45"));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"LOJA 12 100", "LOJA 12 1500", "LOJA 100D"})
    @DisplayName("Dois inteiros seguidos na descrição, ou um com letra, não dizem qual é o valor")
    void inteiroAmbiguoRecusa(String linha) {
        assertThatThrownBy(() -> ler("05/03/2026 " + linha))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Linha 1");
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "MERCADO 500- 900,00            | -500 | MERCADO",
            "MERCADO 500 D 900,00           | -500 | MERCADO",
            "MERCADO 500 C 900,00           | 500  | MERCADO",
            "MERCADO +500 900               | 500  | MERCADO",
            "LOJA 12 CENTRO 500-            | -500 | LOJA 12 CENTRO",
            "RUA 15 NOVEMBRO   500 D        | -500 | RUA 15 NOVEMBRO",
            "LOJA 12 CENTRO R$ 500 R$ 900   | 500  | LOJA 12 CENTRO",
            "MERCADO D 500,00               | -500 | MERCADO D",
            "MERCADO SALDO:R$ 500 45,00     | 500  | MERCADO SALDO:R$",
            "MERCADO 500 R$ R$ 900,00       | 500  | MERCADO",
            "LOJA 12 R$ 45,00               | 45   | LOJA 12",
            "RECARGA +5511999999999 20,00   | 20   | RECARGA +5511999999999",
            "JUROS 2,50 % 10,00             | 10   | JUROS 2,50 %"
    })
    @DisplayName("Vale o primeiro valor claro, pelo que está escrito e não pela posição")
    void primeiroValorClaro(String linha, String valor, String descricao) {
        // "+500 900" separados por um branco poderiam ser +500.900
        assertThat(ler("05/03/2026 " + linha.replace("+500 900", "+500   900"))).singleElement().satisfies(tx -> {
            assertThat(tx.getAmount()).isEqualByComparingTo(valor);
            assertThat(tx.getDescription()).isEqualTo(descricao);
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"MERCADO\tR$ 1\t234", "MERCADO\t-1\t234", "LOJA 12\u00A0345,00", "LOJA 12\u00A0345",
            "LOJA 12 CENTRO   1500", "MERCADO   500   1500", "MERCADO   1 234", "MERCADO - 12 45,00",
            "TECIDO 2,5 45,00", "COMPRA US$ 10,00 55,00", "LOJA 12 D PEDRO 45,00", "SERIE D 100,00 C",
            "MERCADO \u2212500 900,00", "MERCADO 1.2345", "MERCADO 100,", "MERCADO -1234567890123456",
            "MERCADO D100,00 900,00", "(R$100) 900,00", "MERCADO 100,00 -", "MERCADO 100,00 - 900,00", "MERCADO 500 -"})
    @DisplayName("Valor com duas leituras recusa o arquivo e diz a linha")
    void duasLeiturasRecusam(String linha) {
        assertThatThrownBy(() -> ler("EXTRATO\n05/03/2026 " + linha))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Linha 2");
    }

    @Test
    @DisplayName("A recusa mostra o que estava escrito")
    void recusaMostraOsNumeros() {
        assertThatThrownBy(() -> ler("05/03/2026 LOJA 12 CENTRO   1500"))
                .hasMessageContaining("Linha 1").hasMessageContaining("12 CENTRO   1500");
    }

    @Test
    @DisplayName("Colunas separadas por tabulação: o cabeçalho diz qual inteiro é o valor")
    void cabecalhoDizAColunaDoValor() {
        String cabecalho = "Data\tDocumento\tHistórico\tValor\tSaldo\n";
        assertThat(ler(cabecalho + "05/03/2026\t123\tLOJA 12\t500\t1500\n05/03/2026\t124\tCAFE\t7\t234,00\n"))
                .extracting(tx -> tx.getAmount().toPlainString()).containsExactly("500", "7");
        // a linha sem as mesmas colunas não é a do cabeçalho
        assertThatThrownBy(() -> ler(cabecalho + "05/03/2026\tLOJA 12\t500\t1500"))
                .hasMessageContaining("Linha 2");
    }

    @ParameterizedTest(name = "[{0}]")
    @ValueSource(strings = {" ", "\t", "\u00A0", "            "})
    @DisplayName("Qualquer branco pode vir entre o R$ e o número")
    void brancoDepoisDoCifrao(String branco) {
        assertThat(ler("05/03/2026 MERCADO -R$" + branco + "1.234,56")).singleElement()
                .satisfies(tx -> assertThat(tx.getAmount()).isEqualByComparingTo("-1234.56"));
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "12.50     | 12.5",
            "-12.50    | -12.5",
            "1.234     | 1234",
            "1,234.56  | 1234.56",
            "1 234,56  | 1234.56",
            "1 234.56  | 1234.56"
    })
    @DisplayName("Ponto e vírgula são lidos como no CSV")
    void pontoEVirgulaComoNoCsv(String escrito, String esperado) {
        assertThat(ler("05/03/2026   MERCADO   " + escrito)).singleElement()
                .satisfies(tx -> assertThat(tx.getAmount()).isEqualByComparingTo(esperado));
    }

    @ParameterizedTest(name = "{0} -> {1}, {2}")
    @CsvSource(delimiter = '|', value = {
            "POSTO R12 45,00       | 45  | POSTO R12",
            "R1 150,00             | 150 | R1",
            "$5 45,00              | 45  | $5",
            "LOJA 12\t45,00        | 45  | LOJA 12",
            "LOJA 12\t345,00       | 345 | LOJA 12",
            "PIX   000123   345,00 | 345 | PIX   000123",
            "JUROS 2,5% 10,00      | 10  | JUROS 2,5%",
            "CONTA 1234-5 45,00    | 45  | CONTA 1234-5"
    })
    @DisplayName("Número da descrição não é o valor")
    void numeroDaDescricaoNaoEOValor(String linha, String valor, String descricao) {
        assertThat(ler("05/03/2026 " + linha)).singleElement().satisfies(tx -> {
            assertThat(tx.getAmount()).isEqualByComparingTo(valor);
            assertThat(tx.getDescription()).isEqualTo(descricao);
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"R$ -- 900,00", "R$ 12x", "MERCADO100,00", "MERCADO100.00",
            "1,234", "(100,00)", "$50,00 900,00", "-100,00-", "- R$ -100,00", "-100,00 C", "+100,00 D",
            "-\tR$ 100,00", "12345678901234567890,00", "1.23.456,00",
            "12345678901234567890.00", "1.23.456.00", "(100.00)", "$50.00 900.00", "100,00X 900,00",
            "100.00X 900.00", "-100.00-", "- 100,00-", "- +100,00", "- 100,00 C", "-100,00C", "+100.00D",
            "R$ 100D", "(R$ 100)", "R$ -\t100,00", "100,00D C", "100,5D 900,00",
            // "LOJA 12" e 345,00, ou 12.345,00: os dois são possíveis
            "LOJA 12 345,00",
            // -500 e o saldo, ou -500.900,00
            "- 1 234,56", "-500 900,00",
            // 12C na descrição, ou 12 de crédito e o saldo
            "LOJA 12C 45,00"})
    @DisplayName("O que é claramente um valor e não dá para ler recusa o arquivo")
    void valorClaroEIlegivelRecusa(String escrito) {
        assertThatThrownBy(() -> ler("EXTRATO\n05/03/2026 COMPRA " + escrito))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Linha 2");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"01/05/2026 a 31/05/2026", "Período: 01/05/2026 a 31/05/2026",
            "01/05/2026 AGENCIA 1234-5", "01/05/2026 CNPJ 12.345.678/0001-90", "01/05/2026 TAXA 2,5%",
            "01/05/2026 TAXA 2.50%", "01/05/2026 VENCIMENTO 05.06.2026",
            "Extrato de 01/05/2026 a 31/05/2026 - valores em R$", "01/05/2026 Valor (R$)",
            "01/05/2026 valores em R$ mil", "01/05/2026 R$"})
    @DisplayName("Linha com data e sem valor não é lançamento")
    void linhaDatadaSemValorEPulada(String linha) {
        assertThat(ler(linha + "\n05/03/2026 MERCADO -8,00")).singleElement()
                .extracting(ParsedTransaction::getDescription).isEqualTo("MERCADO");
    }

    @Test
    @DisplayName("Valor logo depois da data entra, sem descrição")
    void valorLogoDepoisDaData() {
        assertThat(ler("05/03/2026 -10,00")).singleElement().satisfies(tx -> {
            assertThat(tx.getAmount()).isEqualByComparingTo("-10.00");
            assertThat(tx.getDescription()).isEmpty();
        });
    }

    @Test
    @DisplayName("Linha digitável na descrição não é valor")
    void corridaLongaDeDigitosNaoEValor() {
        assertThat(ler("05/03/2026   BOLETO " + "1234567890".repeat(4) + "   -150,00"))
                .singleElement().satisfies(tx -> {
                    assertThat(tx.getAmount()).isEqualByComparingTo("-150.00");
                    assertThat(tx.getDescription()).isEqualTo("BOLETO " + "1234567890".repeat(4));
                });
    }

    @Test
    @DisplayName("Linha que já era lida certa mantém o mesmo id")
    void idDeLinhaJaLidaCertaNaoMuda() {
        assertThat(ler("""
                05/03/2026   MERCADO   -150,75
                05/03/2026   MERCADO   R$ 1.234,56
                05/03/2026   MERCADO   500
                """)).extracting(ParsedTransaction::getExternalId).containsExactly(
                "TXT-20260305--150.75-38d5a243-0",
                "TXT-20260305-1234.56-38d5a243-0",
                "TXT-20260305-500-38d5a243-0");
    }

    @Test
    @DisplayName("O sinal decide entrada e saída")
    void sinalDecideOTipo() {
        assertThat(ler("05/03/2026   ENTRADA   100,00").get(0).getType()).isEqualTo("CREDIT");
        assertThat(ler("05/03/2026   SAIDA   -100,00").get(0).getType()).isEqualTo("DEBIT");
    }

    @Test
    @DisplayName("Cabeçalho, rodapé e linha em branco são ignorados sem erro")
    void ruidoEIgnorado() {
        List<ParsedTransaction> lidas = ler("""
                BANCO EXEMPLO S.A.
                EXTRATO DE CONTA CORRENTE — MARÇO/2026

                05/03/2026   MERCADO   -150,75
                06/03/2026   SALARIO   4.400,00

                SALDO FINAL: 4.249,25
                """);

        // A linha de saldo NÃO é transação: se entrasse, o mês inteiro
        // apareceria com uma receita fantasma do tamanho do saldo
        assertThat(lidas).extracting(ParsedTransaction::getDescription)
                .containsExactly("MERCADO", "SALARIO");
    }

    @Test
    @DisplayName("Data inválida no formato certo não vira transação")
    void dataImpossivelEDescartada() {
        // 32 de março casa com o padrão dd/MM/yyyy mas não existe
        assertThat(ler("32/03/2026   MERCADO   -10,00")).isEmpty();
    }

    @Test
    @DisplayName("Cada linha ganha id externo próprio, estável entre importações")
    void idExternoEEstavel() {
        String conteudo = """
                05/03/2026   MERCADO   -10,00
                05/03/2026   MERCADO   -10,00
                """;

        List<ParsedTransaction> primeira = ler(conteudo);
        List<ParsedTransaction> segunda = ler(conteudo);

        // Duas linhas idênticas no mesmo dia existem de verdade (duas compras):
        // o id distingue as duas pela posição, e repete na reimportação
        assertThat(primeira.get(0).getExternalId()).isNotEqualTo(primeira.get(1).getExternalId());
        assertThat(primeira).extracting(ParsedTransaction::getExternalId)
                .containsExactlyElementsOf(
                        segunda.stream().map(ParsedTransaction::getExternalId).toList());
    }

    @Test
    @DisplayName("O id não depende da linha em que a transação aparece")
    void idNaoDependeDaPosicaoNoArquivo() {
        String sozinha = ler("05/03/2026   MERCADO   -10,00").get(0).getExternalId();

        assertThat(ler("CABECALHO\n\n05/03/2026   Mercado   -10,00").get(0).getExternalId())
                .isEqualTo(sozinha);
    }

    @Test
    @DisplayName("Mesma linha e data com outro valor ou outra descrição é outro id")
    void idMudaComValorEDescricao() {
        String base = ler("05/03/2026   MERCADO   -10,00").get(0).getExternalId();

        assertThat(ler("05/03/2026   MERCADO   -10,01").get(0).getExternalId()).isNotEqualTo(base);
        assertThat(ler("05/03/2026   PADARIA   -10,00").get(0).getExternalId()).isNotEqualTo(base);
    }

    @Test
    @DisplayName("Arquivo vazio devolve lista vazia, sem erro")
    void arquivoVazio() {
        assertThat(ler("")).isEmpty();
    }

    @Test
    @DisplayName("Acento sobrevive à leitura em UTF-8")
    void acentoSobrevive() {
        assertThat(ler("05/03/2026   FARMÁCIA SÃO JOÃO   -32,90").get(0).getDescription())
                .isEqualTo("FARMÁCIA SÃO JOÃO");
    }
}
