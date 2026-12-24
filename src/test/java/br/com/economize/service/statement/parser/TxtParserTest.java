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
            "500 1234,56        | 500"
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
