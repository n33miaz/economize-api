package br.com.economize.service;

import br.com.economize.model.BankTransaction;
import br.com.economize.model.User;
import br.com.economize.repository.BankTransactionRepository;
import br.com.economize.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DuplicateTransactionServiceTest {

    private static final String EMAIL = "norberto@example.com";
    private static final OffsetDateTime DIA_3 =
            OffsetDateTime.of(2026, 6, 3, 12, 0, 0, 0, ZoneOffset.UTC);

    @Mock
    private BankTransactionRepository bankTransactionRepository;

    @Mock
    private UserRepository userRepository;

    @InjectMocks
    private DuplicateTransactionService service;

    private User user;

    @BeforeEach
    void setUp() {
        user = User.builder().id(UUID.randomUUID()).name("Norberto Valim Prates")
                .email(EMAIL).password("x").build();
    }

    /** @param conta null = veio de arquivo importado; preenchido = da conexão bancária */
    private BankTransaction tx(String valor, OffsetDateTime data, UUID conta, String descricao) {
        return BankTransaction.builder()
                .id(UUID.randomUUID())
                .transactionId(UUID.randomUUID().toString())
                .type(new BigDecimal(valor).signum() < 0 ? "DEBIT" : "CREDIT")
                .amount(new BigDecimal(valor))
                .description(descricao)
                .date(data)
                .accountId(conta)
                .internalTransfer(false)
                .ignored(false)
                .build();
    }

    private void extrato(List<BankTransaction> tx) {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(bankTransactionRepository.findAllByUserIdOrderByDateDesc(user.getId())).thenReturn(tx);
    }

    @SuppressWarnings("unchecked")
    private Collection<UUID> marcadas() {
        ArgumentCaptor<Collection<UUID>> captor = ArgumentCaptor.forClass(Collection.class);
        verify(bankTransactionRepository).markAsIgnoredDuplicate(eq(user.getId()), captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("A mesma fatura vinda das duas fontes: sobra a que tem conta de origem")
    void pairsConnectorWithFileAndKeepsTheOneWithAccount() {
        UUID conta = UUID.randomUUID();
        BankTransaction daConexao = tx("-2625.72", DIA_3, conta, "Pagamento fatura cartao Inter");
        BankTransaction doArquivo = tx("-2625.72", DIA_3.plusDays(1), null,
                "Pagamento efetuado - Pagamento Fatura");
        extrato(List.of(daConexao, doArquivo));

        DuplicateTransactionService.Outcome out = service.sweep(EMAIL, false);

        assertThat(out.pairs()).isEqualTo(1);
        assertThat(out.volume()).isEqualByComparingTo("2625.72");
        assertThat(out.details().get(0).kept()).isEqualTo(daConexao.getId());
        assertThat(out.details().get(0).ignoredId()).isEqualTo(doArquivo.getId());
        // o lado da conexão carrega a instituição e alimenta a tela de Cartões
        assertThat(marcadas()).containsExactly(doArquivo.getId());
    }

    @Test
    @DisplayName("dryRun relata e NÃO grava — é o padrão, porque o critério é heurístico")
    void dryRunReportsWithoutWriting() {
        UUID conta = UUID.randomUUID();
        extrato(List.of(tx("-100.00", DIA_3, conta, "Pix enviado: Cp — Alguem"),
                tx("-100.00", DIA_3, null, "Pix enviado - Alguem")));

        DuplicateTransactionService.Outcome out = service.sweep(EMAIL, true);

        assertThat(out.pairs()).isEqualTo(1);
        assertThat(out.dryRun()).isTrue();
        verify(bankTransactionRepository, never()).markAsIgnoredDuplicate(any(), anyCollection());
    }

    @Test
    @DisplayName("Duas linhas da MESMA fonte não são par, mesmo com valor e dia iguais")
    void sameSourceIsNeverAPair() {
        // Dois Pix de R$ 125 no mesmo dia para pessoas diferentes existem, e vêm
        // os dois do mesmo extrato. É o discriminante do pareamento.
        UUID conta = UUID.randomUUID();
        extrato(List.of(tx("125.00", DIA_3, conta, "Pix recebido: Cp — THIAGO"),
                tx("125.00", DIA_3, conta, "Pix recebido: Cp — RAFAEL")));

        assertThat(service.sweep(EMAIL, false).pairs()).isZero();
        verify(bankTransactionRepository, never()).markAsIgnoredDuplicate(any(), anyCollection());
    }

    @Test
    @DisplayName("Mais de um dia de diferença não é par")
    void beyondTheWindowIsNotAPair() {
        UUID conta = UUID.randomUUID();
        extrato(List.of(tx("-500.00", DIA_3, conta, "Pagamento de fatura"),
                tx("-500.00", DIA_3.plusDays(3), null, "Pagamento de fatura")));

        assertThat(service.sweep(EMAIL, false).pairs()).isZero();
    }

    @Test
    @DisplayName("Valor diferente não é par, nem por um centavo")
    void differentAmountIsNotAPair() {
        UUID conta = UUID.randomUUID();
        extrato(List.of(tx("-500.00", DIA_3, conta, "Pagamento de fatura"),
                tx("-500.01", DIA_3, null, "Pagamento de fatura")));

        assertThat(service.sweep(EMAIL, false).pairs()).isZero();
    }

    @Test
    @DisplayName("Cada lado é pareado uma vez só: três linhas iguais dão UM par")
    void eachSideIsPairedOnlyOnce() {
        // Sem essa trava, duas linhas da conexão casariam com a mesma do arquivo
        // (ou vice-versa) e a varredura marcaria mais do que existe de duplicata
        UUID conta = UUID.randomUUID();
        BankTransaction a = tx("-416.78", DIA_3, conta, "Pagamento de fatura");
        BankTransaction b = tx("-416.78", DIA_3.plusDays(1), null, "Pagamento de fatura");
        BankTransaction c = tx("-416.78", DIA_3.plusDays(1), null, "Pagamento de fatura");
        extrato(List.of(a, b, c));

        DuplicateTransactionService.Outcome out = service.sweep(EMAIL, false);

        assertThat(out.pairs()).isEqualTo(1);
        assertThat(marcadas()).hasSize(1);
    }

    @Test
    @DisplayName("Linha já ignorada fica fora da varredura — rodar duas vezes é seguro")
    void alreadyIgnoredIsSkipped() {
        UUID conta = UUID.randomUUID();
        BankTransaction daConexao = tx("-90.00", DIA_3, conta, "Resgate: CDB");
        BankTransaction jaIgnorada = tx("-90.00", DIA_3, null, "Resgate - Cdb");
        jaIgnorada.setIgnored(true);
        extrato(List.of(daConexao, jaIgnorada));

        assertThat(service.sweep(EMAIL, false).pairs()).isZero();
    }

    @Test
    @DisplayName("A marca manual grava o motivo USER, e limpar apaga o motivo")
    void manualMarkCarriesTheReason() {
        BankTransaction linha = tx("-10.00", DIA_3, null, "Alguma coisa");
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(bankTransactionRepository.findByIdAndUserId(linha.getId(), user.getId()))
                .thenReturn(Optional.of(linha));
        when(bankTransactionRepository.save(linha)).thenReturn(linha);

        service.setIgnored(EMAIL, linha.getId(), true);
        assertThat(linha.isIgnored()).isTrue();
        // USER e não DUPLICATE: só o motivo da varredura pode ser revisto por ela
        assertThat(linha.getIgnoredReason()).isEqualTo(BankTransaction.IgnoredReason.USER);

        service.setIgnored(EMAIL, linha.getId(), false);
        assertThat(linha.isIgnored()).isFalse();
        assertThat(linha.getIgnoredReason()).isNull();
    }

    @Test
    @DisplayName("um dia de diferença com horas diferentes ainda é um dia (o par de R$ 2.625,72)")
    void shouldPairAcrossCalendarDayEvenWithDifferentClockTimes() {
        // Medido na produção: o lado da conexão chega às 00:00 e o lado do
        // arquivo às 00:05 do dia seguinte — 24 h e 5 min. Com janela de
        // duração, os 18 pares reais viravam zero por causa de cinco minutos
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        BankTransaction conexao = tx("-2625.72", OffsetDateTime.parse("2026-06-03T00:00:00Z"),
                UUID.randomUUID(), "Pagamento efetuado: Pagamento fatura cartao Inter");
        BankTransaction arquivo = tx("-2625.72", OffsetDateTime.parse("2026-06-04T00:05:12Z"),
                null, "Pagamento efetuado - Pagamento Fatura");
        when(bankTransactionRepository.findAllByUserIdOrderByDateDesc(user.getId()))
                .thenReturn(List.of(arquivo, conexao));

        DuplicateTransactionService.Outcome resultado = service.sweep(EMAIL, true);

        assertThat(resultado.pairs()).isEqualTo(1);
        assertThat(resultado.details().get(0).ignoredId()).isEqualTo(arquivo.getId());
    }

    @Test
    @DisplayName("mesma quantia com escalas diferentes é o mesmo valor")
    void shouldPairAmountsWrittenWithDifferentScales() {
        // O conector grava 320.5700 e o leitor de arquivo grava 320.57: iguais
        // para quem lê, diferentes para BigDecimal.equals
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        BankTransaction conexao = tx("-320.5700", OffsetDateTime.parse("2026-09-13T00:00:00Z"),
                UUID.randomUUID(), "Mercado Livre parcela 2/2");
        BankTransaction arquivo = tx("-320.57", OffsetDateTime.parse("2026-09-13T03:00:00Z"),
                null, "Mercado Livre - compra parcelada");
        when(bankTransactionRepository.findAllByUserIdOrderByDateDesc(user.getId()))
                .thenReturn(List.of(arquivo, conexao));

        DuplicateTransactionService.Outcome resultado = service.sweep(EMAIL, true);

        assertThat(resultado.pairs()).isEqualTo(1);
    }

    @Test
    @DisplayName("mesmo valor e mesmo dia, mas falando de coisas diferentes, não é duplicata")
    void shouldNotPairLinesThatDescribeDifferentFacts() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        // Medido na produção: 03 e 04/06 têm duas saídas de R$ 416,78 do lado do
        // arquivo — as duas pernas do mesmo dinheiro, não a mesma linha
        BankTransaction conexao = tx("-416.78", OffsetDateTime.parse("2026-06-03T00:00:00Z"),
                UUID.randomUUID(), "Pagamento de fatura");
        BankTransaction outraPerna = tx("-416.78", OffsetDateTime.parse("2026-06-04T00:00:00Z"),
                null, "Pix enviado  - Norberto Valim Prates");
        when(bankTransactionRepository.findAllByUserIdOrderByDateDesc(user.getId()))
                .thenReturn(List.of(outraPerna, conexao));

        assertThat(service.sweep(EMAIL, true).pairs()).isZero();
    }

    @Test
    @DisplayName("as duas fontes escrevem diferente, e ainda assim é a mesma linha")
    void shouldPairThroughDifferentWordingOfTheSameLine() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        BankTransaction conexao = tx("-8.90", OffsetDateTime.parse("2026-07-08T00:00:00Z"),
                UUID.randomUUID(), "Pix enviado: \"Cp :54811417-PUSHINPAY\"");
        BankTransaction arquivo = tx("-8.90", OffsetDateTime.parse("2026-07-09T00:00:00Z"),
                null, "Pix enviado  - Pushinpay");
        when(bankTransactionRepository.findAllByUserIdOrderByDateDesc(user.getId()))
                .thenReturn(List.of(arquivo, conexao));

        assertThat(service.sweep(EMAIL, true).pairs()).isEqualTo(1);
    }

    @Test
    @DisplayName("Restaurada pela pessoa, a linha não volta a ser descartada pela varredura")
    void sweepKeepsRowRestoredByTheUser() {
        BankTransaction conexao = tx("-50.00", DIA_3, UUID.randomUUID(), "Pix enviado: Loja Exemplo");
        BankTransaction arquivo = tx("-50.00", DIA_3, null, "Pix enviado - Loja Exemplo");
        arquivo.setIgnored(true);
        arquivo.setIgnoredReason(BankTransaction.IgnoredReason.DUPLICATE);
        extrato(List.of(conexao, arquivo));
        when(bankTransactionRepository.findByIdAndUserId(arquivo.getId(), user.getId()))
                .thenReturn(Optional.of(arquivo));

        service.setIgnored(EMAIL, arquivo.getId(), false);

        assertThat(service.sweep(EMAIL, false).pairs()).isZero();
        verify(bankTransactionRepository, never()).markAsIgnoredDuplicate(any(), anyCollection());
    }

    @Test
    @DisplayName("A linha da conexão restaurada à mão ainda serve de par para o arquivo")
    void restoredConnectorRowStillAnchorsAPair() {
        BankTransaction conexao = tx("-50.00", DIA_3, UUID.randomUUID(), "Pix enviado: Loja Exemplo");
        BankTransaction arquivo = tx("-50.00", DIA_3, null, "Pix enviado - Loja Exemplo");
        extrato(List.of(conexao, arquivo));
        when(bankTransactionRepository.findByIdAndUserId(conexao.getId(), user.getId()))
                .thenReturn(Optional.of(conexao));

        service.setIgnored(EMAIL, conexao.getId(), true);
        service.setIgnored(EMAIL, conexao.getId(), false);

        assertThat(service.sweep(EMAIL, false).discardedIds()).containsExactly(arquivo.getId());
    }

    /** A mesma linha de {@link #tx}, com a origem gravada na importação (V41). */
    private BankTransaction txDe(BankTransaction.ImportSource origem, String valor,
                                 OffsetDateTime data, UUID conta, String descricao) {
        BankTransaction linha = tx(valor, data, conta, descricao);
        linha.setImportSourceStored(origem);
        return linha;
    }

    /** O que {@code markAsIgnoredDuplicate} grava no banco, aplicado ao objeto. */
    private static void descartar(BankTransaction linha) {
        linha.setIgnored(true);
        linha.setIgnoredReason(BankTransaction.IgnoredReason.DUPLICATE);
    }

    @ParameterizedTest(name = "{0} x {1}")
    @CsvSource({
            "Pix enviado: ANA, Pix enviado - Bruno",
            "Compra no debito: PADARIA, Compra no débito - Livraria",
            "Transferência enviada pelo Pix - Ana, Transferência enviada pelo Pix - Bruno",
            "Pagamento efetuado: ANA, Pagamento efetuado - Bruno"
    })
    @DisplayName("Só palavras genéricas em comum: são dois pagamentos, e os dois ficam")
    void genericWordsAloneAreNotAPair(String daConexao, String doArquivo) {
        extrato(List.of(tx("-50.00", DIA_3.plusDays(1), null, doArquivo),
                tx("-50.00", DIA_3, UUID.randomUUID(), daConexao)));

        assertThat(service.sweep(EMAIL, false).pairs()).isZero();
        verify(bankTransactionRepository, never()).markAsIgnoredDuplicate(any(), anyCollection());
    }

    @Test
    @DisplayName("A linha da conexão que já descartou uma cópia não descarta outra na passada seguinte")
    void connectorRowIsSpentByThePairOfAnEarlierSweep() {
        // Dois cafés de verdade, dias 3 e 4; a conexão só trouxe o do dia 4
        BankTransaction conexao = tx("-5.00", DIA_3.plusDays(1), UUID.randomUUID(), "Compra: CAFE CENTRAL");
        BankTransaction dia4 = tx("-5.00", DIA_3.plusDays(1), null, "Compra - Cafe Central");
        BankTransaction dia3 = tx("-5.00", DIA_3, null, "Compra - Cafe Central");
        extrato(List.of(conexao, dia4, dia3));

        assertThat(service.sweep(EMAIL, false).discardedIds()).containsExactly(dia4.getId());
        descartar(dia4);

        assertThat(service.sweep(EMAIL, false).pairs()).isZero();
        assertThat(dia3.isIgnored()).isFalse();
    }

    @Test
    @DisplayName("Cada cópia descartada gasta uma linha da conexão, mesmo quando as duas disputam a mesma")
    void everyDiscardedCopySpendsItsOwnConnectorRow() {
        // O arquivo carimba um dia depois: 3 com 4 e 4 com 5. A cópia do dia 4
        // também alcança a conexão do dia 4, que é a única que serve à do dia 5
        UUID conta = UUID.randomUUID();
        BankTransaction copia4 = tx("-5.00", DIA_3.plusDays(1), null, "Compra - Cafe Central");
        BankTransaction copia5 = tx("-5.00", DIA_3.plusDays(2), null, "Compra - Cafe Central");
        descartar(copia4);
        descartar(copia5);
        BankTransaction outroCafe = tx("-5.00", DIA_3.minusDays(1), null, "Compra - Cafe Central");
        extrato(List.of(copia4, copia5,
                tx("-5.00", DIA_3.plusDays(1), conta, "Compra: CAFE CENTRAL"),
                tx("-5.00", DIA_3, conta, "Compra: CAFE CENTRAL"), outroCafe));

        assertThat(service.sweep(EMAIL, false).pairs()).isZero();
    }

    @Test
    @DisplayName("Uma cópia descartada gasta só uma linha da conexão: a outra ainda acha o par dela")
    void aDiscardedCopySpendsOnlyOneConnectorRow() {
        UUID conta = UUID.randomUUID();
        BankTransaction descartada = tx("-5.00", DIA_3, null, "Compra - Cafe Central");
        descartar(descartada);
        BankTransaction nova = tx("-5.00", DIA_3.plusDays(1), null, "Compra - Cafe Central");
        extrato(List.of(nova, tx("-5.00", DIA_3.plusDays(1), conta, "Compra: CAFE CENTRAL"),
                tx("-5.00", DIA_3, conta, "Compra: CAFE CENTRAL"), descartada));

        assertThat(service.sweep(EMAIL, false).discardedIds()).containsExactly(nova.getId());
    }

    @Test
    @DisplayName("Arquivo com conta atribuída continua sendo arquivo: pareia com a conexão da mesma conta")
    void fileRowWithAccountPairsWithTheConnectorOfThatAccount() {
        UUID conta = UUID.randomUUID();
        BankTransaction conexao = txDe(BankTransaction.ImportSource.CONNECTION, "-30.00", DIA_3, conta,
                "Compra: MERCADO EXEMPLO");
        BankTransaction arquivo = txDe(BankTransaction.ImportSource.FILE, "-30.00", DIA_3.plusDays(1), conta,
                "Compra - Mercado Exemplo");
        extrato(List.of(arquivo, conexao));

        DuplicateTransactionService.Outcome out = service.sweep(EMAIL, false);

        assertThat(out.details()).singleElement().satisfies(par -> {
            assertThat(par.kept()).isEqualTo(conexao.getId());
            assertThat(par.ignoredId()).isEqualTo(arquivo.getId());
        });
        assertThat(marcadas()).containsExactly(arquivo.getId());
    }

    @Test
    @DisplayName("Duas contas conhecidas e diferentes nunca são a mesma transação")
    void rowsOfDifferentKnownAccountsAreNotAPair() {
        extrato(List.of(
                txDe(BankTransaction.ImportSource.FILE, "-30.00", DIA_3.plusDays(1), UUID.randomUUID(),
                        "Compra - Mercado Exemplo"),
                txDe(BankTransaction.ImportSource.CONNECTION, "-30.00", DIA_3, UUID.randomUUID(),
                        "Compra: MERCADO EXEMPLO")));

        assertThat(service.sweep(EMAIL, false).pairs()).isZero();
    }

    @Test
    @DisplayName("Dois arquivos não são par, mesmo quando só um deles tem conta")
    void fileRowWithAccountIsNotTheConnectorSide() {
        extrato(List.of(
                txDe(BankTransaction.ImportSource.FILE, "-30.00", DIA_3, UUID.randomUUID(),
                        "Compra - Mercado Exemplo"),
                txDe(BankTransaction.ImportSource.FILE, "-30.00", DIA_3.plusDays(1), null,
                        "Compra - Mercado Exemplo")));

        assertThat(service.sweep(EMAIL, false).pairs()).isZero();
    }

    @Test
    @DisplayName("Uma passada lê o extrato uma vez e grava uma vez, com qualquer número de linhas")
    void aSweepReadsTheStatementOnce() {
        UUID conta = UUID.randomUUID();
        List<BankTransaction> linhas = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            OffsetDateTime dia = DIA_3.plusDays(3L * i);
            BankTransaction copia = tx("-7.00", dia, null, "Compra - Loja Exemplo");
            if (i % 2 == 0) descartar(copia);
            linhas.add(copia);
            linhas.add(tx("-7.00", dia, conta, "Compra: LOJA EXEMPLO"));
        }
        extrato(linhas);

        assertThat(service.sweep(EMAIL, false).pairs()).isEqualTo(20);

        verify(bankTransactionRepository).findAllByUserIdOrderByDateDesc(user.getId());
        assertThat(marcadas()).hasSize(20);
        verifyNoMoreInteractions(bankTransactionRepository);
    }

    @Test
    @DisplayName("Na janela, o recorte alcança a cópia descartada que já gastou a linha da borda")
    void windowReachesTheDiscardedCopyOfTheBorderRow() {
        HygieneWindow janela = new HygieneWindow(DIA_3, DIA_3);
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));

        service.sweep(EMAIL, false, janela);

        // importada em D, conexão em D±1, cópia já descartada dela em D±2
        verify(bankTransactionRepository)
                .findAllByUserIdAndDateGreaterThanEqualAndDateLessThanOrderByDateDesc(
                        user.getId(), janela.from(2), janela.until(2));
    }
}
