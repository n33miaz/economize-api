package br.com.economize.service.statement.parser;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/**
 * O CSV como cada banco exporta (EC-155).
 *
 * <p>O parser existente já lia o formato do Nubank; o que não tinha teste eram
 * os CAMINHOS: delimitador ponto e vírgula, cabeçalho depois de linhas de
 * preâmbulo, quatro formatos de data, decimal com vírgula ou ponto, arquivo em
 * cp1252, identificador do banco versus id posicional. Cada um desses é um
 * banco diferente do usuário — e um erro aqui importa a transação errada, ou
 * não a importa.
 */
@DisplayName("CsvParser — os formatos que os bancos exportam")
class CsvParserFormatsTest {

    private final CsvParser parser = new CsvParser();

    private List<ParsedTransaction> ler(String csv) {
        return parser.parse(new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)));
    }

    private List<ParsedTransaction> ler(byte[] bytes) {
        return parser.parse(new ByteArrayInputStream(bytes));
    }

    // ------------------------------------------------------- o cabeçalho

    @Test
    @DisplayName("Delimitador ponto e vírgula (padrão do Excel em pt-BR)")
    void delimitadorPontoEVirgula() {
        List<ParsedTransaction> lidas = ler("""
                Data;Descrição;Valor
                01/05/2026;MERCADO;-45,90
                """);

        assertThat(lidas).singleElement()
                .extracting(ParsedTransaction::getAmount)
                .isEqualTo(new java.math.BigDecimal("-45.90"));
    }

    @Test
    @DisplayName("Cabeçalho depois do preâmbulo do banco")
    void cabecalhoDepoisDoPreambulo() {
        // O extrato do Inter começa com nome, agência e período antes da tabela
        List<ParsedTransaction> lidas = ler("""
                Extrato Conta Corrente

                Nome: FULANO DE TAL
                Período: 01/05/2026 a 31/05/2026

                Data;Histórico;Descrição;Valor
                01/05/2026;Pix enviado;Ana Costa;-150,00
                """);

        assertThat(lidas).hasSize(1);
        // Histórico e Descrição juntos formam a mesma identidade que o OFX vê
        assertThat(lidas.get(0).getDescription()).isEqualTo("Pix enviado Ana Costa");
    }

    @Test
    @DisplayName("Cabeçalho em inglês")
    void cabecalhoEmIngles() {
        List<ParsedTransaction> lidas = ler("""
                date,description,amount
                2026-05-01,MARKET,-45.90
                """);

        assertThat(lidas).hasSize(1);
        assertThat(lidas.get(0).getDescription()).isEqualTo("MARKET");
    }

    @Test
    @DisplayName("Cabeçalho com sufixo ainda casa: 'Data Lançamento', 'Valor (R$)'")
    void cabecalhoComSufixo() {
        List<ParsedTransaction> lidas = ler("""
                Data Lançamento;Descrição;Valor (R$)
                01/05/2026;MERCADO;-45,90
                """);

        assertThat(lidas).hasSize(1);
    }

    @Test
    @DisplayName("Acento e caixa no cabeçalho não impedem o reconhecimento")
    void cabecalhoSemAcentoEComCaixa() {
        assertThat(ler("""
                DATA;DESCRICAO;VALOR
                01/05/2026;X;10,00
                """)).hasSize(1);
    }

    @Test
    @DisplayName("Arquivo sem coluna de data ou valor é recusado com mensagem clara")
    void semColunasObrigatorias() {
        assertThatThrownBy(() -> ler("""
                Descrição;Categoria
                MERCADO;Alimentação
                """))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest(name = "delimitador {0}")
    @ValueSource(strings = {";", ","})
    @DisplayName("Cabeçalho entre aspas é lido como as linhas de baixo")
    void cabecalhoEntreAspas(String delimitador) {
        List<ParsedTransaction> lidas = ler("""
                Extrato

                "Data"|"Identificador"|"Descrição"|"Valor"|"Saldo%s final"
                "01/05/2026"|"ABC-1"|"MERCADO"|"-45,90"|"10,00"
                """.formatted(delimitador).replace("|", delimitador));

        assertThat(lidas).singleElement().satisfies(tx -> {
            assertThat(tx.getAmount()).isEqualByComparingTo("-45.90");
            assertThat(tx.getDescription()).isEqualTo("MERCADO");
            assertThat(tx.getExternalId()).isEqualTo("ABC-1");
        });
    }

    @Test
    @DisplayName("Aspas soltas no preâmbulo não escondem o cabeçalho")
    void aspasSoltasNoPreambulo() {
        assertThat(ler("""
                "Extrato
                "Conta" corrente;x
                Data;Descrição;Valor
                01/05/2026;MERCADO;-45,90
                """)).hasSize(1);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', quoteCharacter = '\'', value = {
            "Data;Valor;Descricao;\"Saldo             | 01/05/2026;-5,00;X;1",
            "Data;\"Saldo;Valor;Descricao             | 01/05/2026;1;-5,00;X",
            "\"Data\";\"Saldo; dia\";\"Valor\";\"Descricao\";\"Obs | 01/05/2026;1;-5,00;X;2"
    })
    @DisplayName("Aspas soltas numa coluna do cabeçalho não recusam o arquivo nem trocam as colunas")
    void aspasSoltasNoCabecalho(String cabecalho, String linha) {
        assertThat(ler(cabecalho + "\n" + linha + "\n")).singleElement().satisfies(tx -> {
            assertThat(tx.getAmount()).isEqualByComparingTo("-5.00");
            assertThat(tx.getDescription()).isEqualTo("X");
        });
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', quoteCharacter = '\'', value = {
            ";\"Lancado;Data;Saldo;Valor;Descricao         | ;x;01/05/2026;900,00;-5,00;MERCADO",
            ";\"Obs;Data;Valor;Descricao                   | ;x;01/05/2026;-5,00;MERCADO",
            "Data;;\"Obs;Valor;Descricao                   | 01/05/2026;;x;-5,00;MERCADO",
            "Data;Valor;Descricao;\"Obs;                   | 01/05/2026;-5,00;MERCADO;x;",
            ";\"Saldo; dia\";\"Obs;Data;Valor;Descricao    | ;1;x;01/05/2026;-5,00;MERCADO",
            "\"Saldo \"\"; dia\";\"Obs;Data;Valor;Descricao | 1;x;01/05/2026;-5,00;MERCADO"
    })
    @DisplayName("Célula vazia no cabeçalho com aspas soltas conta como coluna")
    void celulaVaziaNoCabecalhoComAspasSoltas(String cabecalho, String linha) {
        assertThat(ler(cabecalho + "\n" + linha + "\n")).singleElement().satisfies(tx -> {
            assertThat(tx.getAmount()).isEqualByComparingTo("-5.00");
            assertThat(tx.getDescription()).isEqualTo("MERCADO");
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {";;;;", ";;;;\"", "\";;;;"})
    @DisplayName("Linha só de delimitadores não é cabeçalho")
    void soDelimitadoresNaoECabecalho(String linha) {
        assertThat(ler(linha + "\nData;Descrição;Valor\n01/05/2026;MERCADO;-45,90\n")).hasSize(1);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "01/05/2026;\"MERCADO;-5,00",
            "01/05/2026;\"MERCADO;-5,00\n02/05/2026;PADARIA;-3,00",
            "01/05/2026;\"MERCADO\" X;-5,00",
            // a segunda aspa solta fecha a primeira: a linha do meio sumiria
            "01/05/2026;\"MERCADO;-5,00\n02/05/2026;PADARIA\";-3,00"})
    @DisplayName("Aspas soltas numa linha recusam o arquivo e dizem a linha")
    void aspasSoltasNaLinhaRecusamOArquivo(String linhas) {
        assertThatThrownBy(() -> ler("Extrato\n\nData;Descricao;Valor\n30/04/2026;BOA;1,00\n\n" + linhas + "\n"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Linha 6")
                .hasMessageContaining("aspas");
    }

    @Test
    @DisplayName("Aspas soltas que engolem uma linha são vistas também com a data na última coluna")
    void aspasSoltasComADataNoFim() {
        assertThatThrownBy(() -> ler("""
                Valor;Descricao;Obs;Data
                -5,00;MERCADO;"x;01/05/2026
                -3,00;PADARIA;y;02/05/2026
                -2,00;CAFE;z";03/05/2026
                """))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Linha 2");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "Valor;Descricao;Obs;Data\n-5,00;MERCADO;\"x;01/05/2026\n\n-2,00;CAFE;z\";03/05/2026",
            "Descricao;Data;Valor\n\"LOJA;01/05/2026;-10,00\n\nPADARIA\";02/05/2026;-20,00",
            "Descricao;Data;Valor\n\"LOJA;01/05/2026;-10,00\n \nTotal\";02/05/2026;-20,00",
            "Descricao;Valor;Data\n\"LOJA;-10,00;01/05/2026\nobs\n\nPADARIA\";-20,00;02/05/2026"})
    @DisplayName("Aspa sem par é vista com linha vazia no meio")
    void aspaSemParComLinhaVazia(String arquivo) {
        assertThatThrownBy(() -> ler(arquivo + "\n"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Linha 2")
                .hasMessageContaining("aspas");
    }

    @Test
    @DisplayName("Descrição entre aspas com linha vazia no meio continua uma linha só")
    void descricaoComLinhaVazia() {
        assertThat(ler("Descricao;Data;Valor\n\"LOJA\n\nCENTRO\";01/05/2026;-5,00\n")).singleElement()
                .extracting(ParsedTransaction::getDescription).isEqualTo("LOJA\n\nCENTRO");
    }

    @Test
    @DisplayName("Descrição entre aspas com quebra de linha continua uma linha só")
    void descricaoComQuebraDeLinha() {
        assertThat(ler("Data;Descricao;Valor\n01/05/2026;\"PIX;\n02/05/2026\";-5,00\n")).singleElement()
                .extracting(ParsedTransaction::getDescription).isEqualTo("PIX;\n02/05/2026");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "\"LOJA;01/05/2026;-10,00\nPADARIA\";02/05/2026;-20,00",
            "\"LOJA;01/05/2026;-10,00\nCAFE;01/05/2026;-3,00\nPADARIA\";02/05/2026;-20,00",
            // a linha engolida não tem data legível, e a primeira sumiria com ela
            "\"LOJA;01/05/2026;-10,00\nTotal\";;-20,00"})
    @DisplayName("Aspas soltas em linhas vizinhas são vistas com a descrição antes da data")
    void aspasSoltasComADescricaoNoComeco(String linhas) {
        assertThatThrownBy(() -> ler("Descrição;Data;Valor;\nBOA;30/04/2026;1,00;\n\n" + linhas + "\n"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Linha 4")
                .hasMessageContaining("aspas");
    }

    @Test
    @DisplayName("A linha recusada é a da aspa, e não a do começo do registro")
    void linhaDaAspaDepoisDeOutraQuebra() {
        assertThatThrownBy(() -> ler("""
                Obs;Descrição;Data;Valor
                "x
                y";"LOJA;01/05/2026;-10,00
                z;PADARIA";02/05/2026;-20,00
                """))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Linha 3");
    }

    @Test
    @DisplayName("Descrição de duas linhas antes da data continua uma linha só")
    void descricaoDeDuasLinhasAntesDaData() {
        assertThat(ler("Descrição;Data;Valor\n\"LOJA; CENTRO\nFILIAL\";01/05/2026;-10,00\n")).singleElement()
                .satisfies(tx -> {
                    assertThat(tx.getDescription()).isEqualTo("LOJA; CENTRO\nFILIAL");
                    assertThat(tx.getAmount()).isEqualByComparingTo("-10.00");
                });
    }

    @Test
    @DisplayName("O mais depois do número é aceito como o menos")
    void maisDepoisDoNumero() {
        assertThat(ler("Data;Valor\n01/05/2026;1.234,56+\n")).singleElement()
                .satisfies(tx -> assertThat(tx.getAmount()).isEqualByComparingTo("1234.56"));
    }

    @Test
    @DisplayName("Sinal depois do número é lido como sinal")
    void sinalDepoisDoNumero() {
        assertThat(ler("Data;Valor\n01/05/2026;1.234,56-\n")).singleElement()
                .satisfies(tx -> assertThat(tx.getAmount()).isEqualByComparingTo("-1234.56"));
    }

    // ------------------------------------------------- a fatura do cartão

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "date,title,amount            | ''",
            "date,category,title,amount   | outros,",
            "\"date\",\"title\",\"amount\"  | ''",
            "date,title,amount,           | ''",
            "date,title,amount, ,         | ''",
            "',date,title,amount'         | ','"
    })
    @DisplayName("Fatura de cartão: compra sai, estorno e pagamento entram")
    void faturaDeCartao(String cabecalho, String categoria) {
        // a célula vazia do começo vem antes da data; a categoria, depois
        String antes = cabecalho.startsWith(",") ? "," : "";
        if (!antes.isEmpty()) categoria = "";
        List<ParsedTransaction> lidas = ler(cabecalho + """

                2026-05-01,%1$sLOJA EXEMPLO,"1.234,56"
                2026-05-02,%1$sCAFE,12.34
                2026-05-03,%1$sEstorno LOJA EXEMPLO,-20.00
                2026-05-04,%1$sPagamento recebido,"- 1.500,00"
                """.formatted(categoria).replace("\n2026", "\n" + antes + "2026"));

        assertThat(lidas).extracting(tx -> tx.getAmount().toPlainString())
                .containsExactly("-1234.56", "-12.34", "20.00", "1500.00");
        assertThat(lidas).extracting(ParsedTransaction::getType)
                .containsExactly("DEBIT", "DEBIT", "CREDIT", "CREDIT");
    }

    @Test
    @DisplayName("Fatura de cartão: pagamento é interno, estorno é neutro, compra é despesa comum")
    void pagamentoDaFaturaNaoEReceita() {
        assertThat(ler("""
                date,title,amount
                2026-05-01,CAFE,8.00
                2026-05-03,Estorno CAFE,-8.00
                2026-05-04,Pagamento recebido,-500.00
                """)).extracting(ParsedTransaction::isInternalTransfer, ParsedTransaction::isRefunded)
                .containsExactly(tuple(false, false), tuple(false, true), tuple(true, false));
    }

    @Test
    @DisplayName("Extrato de conta: entrada com os mesmos textos continua entrada comum")
    void entradaDaContaNaoEMarcada() {
        assertThat(ler("""
                Data;Descrição;Valor
                03/05/2026;Estorno CAFE;8,00
                04/05/2026;Pagamento recebido;500,00
                """)).hasSize(2).noneMatch(tx -> tx.isInternalTransfer() || tx.isRefunded());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"date,description,amount", "date,title,amount,balance", "title,date,amount",
            "date;title;amount"})
    @DisplayName("Cabeçalho parecido com o da fatura mantém o sinal do arquivo")
    void cabecalhoParecidoNaoInverte(String cabecalho) {
        String linha = cabecalho.startsWith("title") ? "X,2026-05-01,-45.90" : "2026-05-01,X,-45.90,0";
        String csv = cabecalho + "\n" + (cabecalho.contains(";") ? linha.replace(',', ';') : linha) + "\n";

        assertThat(ler(csv)).singleElement()
                .extracting(ParsedTransaction::getType).isEqualTo("DEBIT");
    }

    @Test
    @DisplayName("Célula vazia no meio do cabeçalho não é fatura")
    void celulaVaziaNoMeioNaoEFatura() {
        assertThat(ler("date,,title,amount\n2026-05-01,,X,-45.90\n")).singleElement()
                .extracting(ParsedTransaction::getType).isEqualTo("DEBIT");
    }

    // ------------------------------------------------------------ as datas

    @Test
    @DisplayName("Os quatro formatos de data que aparecem nos extratos")
    void quatroFormatosDeData() {
        List<ParsedTransaction> lidas = ler("""
                Data;Descrição;Valor
                01/05/2026;A;10,00
                2026-05-02;B;10,00
                03-05-2026;C;10,00
                """);

        assertThat(lidas).extracting(tx -> tx.getDate().toLocalDate())
                .containsExactly(
                        LocalDate.of(2026, 5, 1),
                        LocalDate.of(2026, 5, 2),
                        LocalDate.of(2026, 5, 3));
    }

    @Test
    @DisplayName("Data impossível descarta a linha, não o arquivo")
    void dataInvalidaDescartaALinha() {
        List<ParsedTransaction> lidas = ler("""
                Data;Descrição;Valor
                32/05/2026;RUIM;10,00
                01/05/2026;BOA;10,00
                """);

        assertThat(lidas).singleElement()
                .extracting(ParsedTransaction::getDescription).isEqualTo("BOA");
    }

    @Test
    @DisplayName("Mês primeiro: uma data que só cabe assim decide o arquivo inteiro")
    void mesPrimeiroValeParaOArquivoInteiro() {
        assertThat(ler("""
                Date,Description,Amount
                03/04/2026,CAFE,-8.00
                03/15/2026,MERCADO,-45.90
                """)).extracting(tx -> tx.getDate().toLocalDate())
                .containsExactly(LocalDate.of(2026, 3, 4), LocalDate.of(2026, 3, 15));
    }

    @Test
    @DisplayName("Arquivo que cabe nas duas ordens é lido com o dia primeiro")
    void ordemAmbiguaFicaComODiaPrimeiro() {
        assertThat(ler("""
                Date,Description,Amount
                03/04/2026,CAFE,-8.00
                05/04/2026,MERCADO,-45.90
                """)).extracting(tx -> tx.getDate().toLocalDate())
                .containsExactly(LocalDate.of(2026, 4, 3), LocalDate.of(2026, 4, 5));
    }

    @Test
    @DisplayName("Arquivo que não cabe em nenhuma das ordens é recusado e diz a linha")
    void ordensMisturadasRecusamOArquivo() {
        assertThatThrownBy(() -> ler("""
                Date,Description,Amount
                15/03/2026,CAFE,-8.00
                03/16/2026,MERCADO,-45.90
                """))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Linha 3")
                .hasMessageContaining("a data \"03/16/2026\"");
    }

    // ----------------------------------------------------------- os valores

    @Test
    @DisplayName("Decimal com vírgula e milhar com ponto (pt-BR)")
    void decimalComVirgula() {
        assertThat(ler("""
                Data;Descrição;Valor
                01/05/2026;SALARIO;4.400,00
                """).get(0).getAmount()).isEqualByComparingTo("4400.00");
    }

    @Test
    @DisplayName("Decimal com ponto e milhar com vírgula (en)")
    void decimalComPonto() {
        assertThat(ler("""
                Data,Descrição,Valor
                01/05/2026,SALARY,"4,400.00"
                """).get(0).getAmount()).isEqualByComparingTo("4400.00");
    }

    @Test
    @DisplayName("Valor com R$ e espaço é limpo antes da conversão")
    void valorComSimboloDeMoeda() {
        assertThat(ler("""
                Data;Descrição;Valor
                01/05/2026;MERCADO;R$ -45,90
                """).get(0).getAmount()).isEqualByComparingTo("-45.90");
    }

    @Test
    @DisplayName("Valor inteiro, sem separador nenhum")
    void valorInteiro() {
        assertThat(ler("""
                Data;Descrição;Valor
                01/05/2026;PIX;500
                """).get(0).getAmount()).isEqualByComparingTo("500");
    }

    @Test
    @DisplayName("Valor preenchido e ilegível recusa o arquivo e diz a linha")
    void valorIlegivelRecusaOArquivo() {
        assertThatThrownBy(() -> ler("""
                Extrato

                Data;Descrição;Valor
                01/05/2026;BOA;10,00
                02/05/2026;RUIM;abc
                """))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Linha 5")
                .hasMessageContaining("abc");
    }

    @Test
    @DisplayName("Notação científica e número sem fim não são valor de extrato")
    void numeroAbsurdoRecusaOArquivo() {
        for (String valor : List.of("1e999999999", "9".repeat(5000))) {
            assertThatThrownBy(() -> ler("Data;Valor\n01/05/2026;" + valor + "\n"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Linha 2");
        }
    }

    @Test
    @DisplayName("Milhar com ponto e sem centavos não vira centavo")
    void milharSemCentavos() {
        List<ParsedTransaction> lidas = ler("""
                Data;Descrição;Valor
                01/05/2026;A;1.234
                01/05/2026;B;-1.234.567
                01/05/2026;C;0.500
                """);

        assertThat(lidas).extracting(tx -> tx.getAmount().stripTrailingZeros().toPlainString())
                .containsExactly("1234", "-1234567", "0.5");
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "1.234    | 1234",
            "-1.234   | -1234",
            "1.234,56 | 1234.56",
            "1,234.56 | 1234.56",
            "12.34    | 12.34"
    })
    @DisplayName("Milhar e decimal, nas duas escritas")
    void milharEDecimal(String escrito, String esperado) {
        assertThat(ler("Data;Descrição;Valor\n01/05/2026;X;" + escrito + "\n")).singleElement()
                .extracting(tx -> tx.getAmount().toPlainString()).isEqualTo(esperado);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"1,234", "100,", "100.", "1.23.456,00", "100R$50", "R$ 100 R$", "1.234.56", "12.345,678",
            "1234.567", "1 23", "10 0,00", "- -100", "1234567890123456", "1234567890123456,00",
            "1.234.567.890.123.456,00"})
    @DisplayName("Número fora da forma, ou maior que a coluna do banco, recusa e diz a linha")
    void formaErradaRecusa(String escrito) {
        assertThatThrownBy(() -> ler("Data;Descrição;Valor\n01/05/2026;X;" + escrito + "\n"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Linha 2")
                .hasMessageContaining(escrito);
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "1 234,56 | 1234.56", "1 234 | 1234", "100,00 R$ | 100.00", "R$ 100,00 - | -100.00", ",50 | 0.50",
            "999.999.999.999.999,99 | 999999999999999.99", "123456789012345 | 123456789012345"
    })
    @DisplayName("As outras escritas aceitas de uma célula")
    void formaAceita(String escrito, String esperado) {
        assertThat(ler("Data;Descrição;Valor\n01/05/2026;X;" + escrito + "\n")).singleElement()
                .extracting(tx -> tx.getAmount().toPlainString()).isEqualTo(esperado);
    }

    @Test
    @DisplayName("Célula vazia de data ou valor pula a linha")
    void celulaVaziaPulaALinha() {
        List<ParsedTransaction> lidas = ler("""
                Data;Descrição;Valor
                ;SEM DATA;10,00
                02/05/2026;SEM VALOR;
                02/05/2026;SO ESPACO NAO-QUEBRAVEL;\u00A0
                03/05/2026;BOA;10,00
                """);

        assertThat(lidas).singleElement()
                .extracting(ParsedTransaction::getDescription).isEqualTo("BOA");
    }

    // ------------------------------------------------------ o id da linha

    @Test
    @DisplayName("Com coluna de identificador, o id do BANCO é a chave")
    void idDoBancoVence() {
        List<ParsedTransaction> lidas = ler("""
                Data;Identificador;Descrição;Valor
                01/05/2026;ABC-123;MERCADO;-45,90
                """);

        // É o id que a dedupe usa: o do banco é estável entre exportações
        assertThat(lidas.get(0).getExternalId()).isEqualTo("ABC-123");
    }

    @Test
    @DisplayName("Sem identificador, duas linhas idênticas ganham ids diferentes")
    void idPosicionalDistingueLinhasIdenticas() {
        List<ParsedTransaction> lidas = ler("""
                Data;Descrição;Valor
                01/05/2026;CAFE;-8,00
                01/05/2026;CAFE;-8,00
                """);

        // Dois cafés no mesmo dia pelo mesmo valor existem de verdade: colapsar
        // os dois num id só faria a segunda compra sumir na importação
        assertThat(lidas).hasSize(2);
        assertThat(lidas.get(0).getExternalId()).isNotEqualTo(lidas.get(1).getExternalId());
    }

    @Test
    @DisplayName("O id posicional repete entre exportações do mesmo extrato")
    void idPosicionalEEstavel() {
        String csv = """
                Data;Descrição;Valor
                01/05/2026;CAFE;-8,00
                02/05/2026;MERCADO;-45,90
                """;

        assertThat(ler(csv)).extracting(ParsedTransaction::getExternalId)
                .containsExactlyElementsOf(
                        ler(csv).stream().map(ParsedTransaction::getExternalId).toList());
    }

    @Test
    @DisplayName("Linha que já era lida certa mantém o mesmo id")
    void idDeLinhaJaLidaCertaNaoMuda() {
        assertThat(ler("""
                Data;Descrição;Valor
                01/05/2026;CAFE;-8,00
                01/05/2026;CAFE;-8,00
                02/05/2026;MERCADO;1.234
                """)).extracting(ParsedTransaction::getExternalId).containsExactly(
                        "CSV-20260501--8.00-2e799d-0",
                        "CSV-20260501--8.00-2e799d-1",
                        "CSV-20260502-1234-38d5a243-0");
    }

    @Test
    @DisplayName("Fatura de cartão: o id vem do valor escrito no arquivo, como sempre veio")
    void idDaFaturaNaoMudaComOSinal() {
        assertThat(ler("""
                date,title,amount
                2026-05-01,CAFE,8.00
                2026-05-04,Pagamento recebido,-500.00
                """)).extracting(ParsedTransaction::getExternalId).containsExactly(
                        "CSV-20260501-8.00-2e799d-0",
                        "CSV-20260504--500.00-ad488221-0");
    }

    @Test
    @DisplayName("Mês primeiro: o id é o de quando a data era lida linha a linha")
    void idDoMesPrimeiroNaoMuda() {
        assertThat(ler("""
                Date,Description,Amount
                03/04/2026,CAFE,-8.00
                03/15/2026,CAFE,-8.00
                """)).extracting(ParsedTransaction::getExternalId).containsExactly(
                        "CSV-20260403--8.00-2e799d-0",
                        "CSV-20260315--8.00-2e799d-0");
    }

    // -------------------------------------------------------- a codificação

    @Test
    @DisplayName("Arquivo em cp1252 (mundo Windows) não vira caractere quebrado")
    void arquivoEmCp1252() {
        byte[] bytes = "Data;Descrição;Valor\n01/05/2026;FARMÁCIA SÃO JOÃO;-32,90\n"
                .getBytes(Charset.forName("windows-1252"));

        assertThat(ler(bytes).get(0).getDescription()).isEqualTo("FARMÁCIA SÃO JOÃO");
    }

    @Test
    @DisplayName("BOM no começo do arquivo não estraga o cabeçalho")
    void bomNoComeco() {
        // Excel salva UTF-8 com BOM; sem removê-lo, "Data" vira "﻿Data" e o
        // cabeçalho deixa de ser reconhecido
        byte[] semBom = "Data;Descrição;Valor\n01/05/2026;MERCADO;-45,90\n"
                .getBytes(StandardCharsets.UTF_8);
        byte[] comBom = new byte[semBom.length + 3];
        comBom[0] = (byte) 0xEF;
        comBom[1] = (byte) 0xBB;
        comBom[2] = (byte) 0xBF;
        System.arraycopy(semBom, 0, comBom, 3, semBom.length);

        assertThat(ler(comBom)).hasSize(1);
    }

    @Test
    @DisplayName("Arquivo só com cabeçalho devolve lista vazia")
    void soCabecalho() {
        assertThat(ler("Data;Descrição;Valor\n")).isEmpty();
    }

    @Test
    @DisplayName("O sinal decide entrada e saída")
    void sinalDecideOTipo() {
        List<ParsedTransaction> lidas = ler("""
                Data;Descrição;Valor
                01/05/2026;SALARIO;4400,00
                02/05/2026;MERCADO;-45,90
                """);

        assertThat(lidas).extracting(ParsedTransaction::getType)
                .containsExactly("CREDIT", "DEBIT");
    }

    @Test
    @DisplayName("Vale refeicao (Flash): a coluna se chama 'Movimentacao' e e a descricao")
    void colunaMovimentacaoEhADescricao() {
        // O cabecalho ja era ACEITO sem esta coluna — data e valor bastam — e o
        // extrato entrava com descricao vazia: nada para categorizar e nada
        // para reconhecer depois
        List<ParsedTransaction> lidas = ler("""
                Data,Hora,Movimentação,Valor,Meio de Pagamento,Saldo
                29/08/2026,10:08,SUPERMERCADO SERO SEROPEDICA BRA,"-R$ 609,79",Cartão,"R$ 47,51"
                28/08/2026,17:59,Depósito transferido,"R$ 735,00",Depósito,"R$ 735,00"
                """);

        assertThat(lidas).extracting(ParsedTransaction::getDescription)
                .containsExactly("SUPERMERCADO SERO SEROPEDICA BRA", "Depósito transferido");
        assertThat(lidas).extracting(ParsedTransaction::getType)
                .containsExactly("DEBIT", "CREDIT");
        // "-R$ 609,79" entre aspas: cifrao, espaco e virgula decimal juntos
        assertThat(lidas.get(0).getAmount()).isEqualByComparingTo(new BigDecimal("-609.79"));
    }

    @Test
    @DisplayName("Espaco NAO-QUEBRAVEL entre o cifrao e o numero nao descarta a linha")
    void espacoNaoQuebravelNoValor() {
        // O que o Flash exporta de verdade: U+00A0 entre "R$" e o numero. O
        // `\s` do Java NAO casa com ele — o valor chegava ao BigDecimal com o
        // caractere no meio, estourava, e as 15 linhas do extrato sumiam uma a
        // uma como "valor ilegivel". Mesma armadilha do resumo do relatorio.
        String nbsp = "\u00A0";
        List<ParsedTransaction> lidas = ler(
                "Data,Movimentação,Valor\n"
                        + "29/08/2026,SUPERMERCADO SERO,\"-R$" + nbsp + "609,79\"\n"
                        + "28/08/2026,Depósito transferido,\"R$" + nbsp + "735,00\"\n");

        assertThat(lidas).hasSize(2);
        assertThat(lidas.get(0).getAmount()).isEqualByComparingTo(new BigDecimal("-609.79"));
        assertThat(lidas.get(1).getAmount()).isEqualByComparingTo(new BigDecimal("735.00"));
    }

    @Test
    @DisplayName("Declara o formato que atende")
    void declaraOFormato() {
        assertThat(parser.format()).isEqualTo(StatementFormat.CSV);
    }
}
