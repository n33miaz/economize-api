package br.com.economize.service;

import br.com.economize.model.BankTransaction;
import br.com.economize.model.SweepRun;
import br.com.economize.model.User;
import br.com.economize.repository.BankTransactionRepository;
import br.com.economize.repository.SweepRunRepository;
import br.com.economize.repository.UserRepository;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * Desfazer uma passada devolve à compra só a parte que os créditos DELA
 * tinham abatido, pela mesma conta da varredura.
 *
 * <p>Varredura e desfazer rodam de verdade contra o banco: o que se prova é o
 * estado que sobra nas linhas, e não quais consultas foram chamadas.
 */
@DataJpaTest
@Import({RefundReconciliationService.class, WatchmanService.class})
@DisplayName("Desfazer uma passada de estornos")
class RefundUndoTest {

    private static final OffsetDateTime COMPRA_EM =
            OffsetDateTime.of(2026, 8, 12, 12, 0, 0, 0, ZoneOffset.UTC);

    @Autowired
    private RefundReconciliationService refundService;

    @Autowired
    private WatchmanService watchmanService;

    @Autowired
    private BankTransactionRepository repository;

    /**
     * O registro das passadas é simulado: a tabela dos itens só existe pelas
     * migrations, que este banco não aplica (ver RefundUndoPostgresIT).
     */
    @MockitoBean
    private SweepRunRepository sweepRunRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private TestEntityManager em;

    private User dono;

    @BeforeEach
    void setUp() {
        dono = userRepository.save(User.builder().name("Dono").email("dono@economize.test")
                .password("nao-importa").createdAt(OffsetDateTime.now(ZoneOffset.UTC)).build());
    }

    @Test
    @DisplayName("Outra moeda, desfeita a segunda passada: fica a fração da primeira, e 0,10 volta a contar")
    void desfazerASegundaPassada() {
        UUID compra = linha("-55.00", "-10.00", 0);
        UUID primeiro = linha("55.44", "9.90", 2);
        passada();
        assertCompra(compra, "54.45", false);
        UUID segundo = linha("0.56", "0.10", 3);
        UUID segunda = passada();
        assertCompra(compra, "55.00", false);

        desfaz(segunda);

        assertCompra(compra, "54.45", false);
        assertThat(lida(compra).getNetAmount()).isEqualByComparingTo("-0.55");
        assertLigado(primeiro, compra);
        assertSolto(segundo);
    }

    @Test
    @DisplayName("Outra moeda, desfeita a primeira passada: fica só a fração da segunda")
    void desfazerAPrimeiraPassada() {
        UUID compra = linha("-55.00", "-10.00", 0);
        UUID primeiro = linha("55.44", "9.90", 2);
        UUID primeira = passada();
        UUID segundo = linha("0.56", "0.10", 3);
        passada();

        desfaz(primeira);

        // o convertido do segundo crédito é 0,56; o que ele devolve é 0,55
        assertCompra(compra, "0.55", false);
        assertSolto(primeiro);
        assertLigado(segundo, compra);
    }

    @Test
    @DisplayName("Desfeitas as duas passadas, em qualquer ordem, a compra volta ao valor cheio")
    void desfazerAsDuasPassadas() {
        for (boolean aPrimeiraAntes : new boolean[]{true, false}) {
            UUID compra = linha("-55.00", "-10.00", 0);
            UUID primeiro = linha("55.44", "9.90", 2);
            UUID primeira = passada();
            UUID segundo = linha("0.56", "0.10", 3);
            UUID segunda = passada();

            desfaz(aPrimeiraAntes ? primeira : segunda);
            desfaz(aPrimeiraAntes ? segunda : primeira);

            assertCompra(compra, "0", false);
            assertSolto(primeiro);
            assertSolto(segundo);
            repository.deleteAllById(List.of(primeiro, segundo, compra));
        }
    }

    @Test
    @DisplayName("Varrer de novo depois de desfazer refaz o estado que as duas passadas tinham deixado")
    void varrerDeNovoRefazOEstado() {
        UUID compra = linha("-55.00", "-10.00", 0);
        UUID primeiro = linha("55.44", "9.90", 2);
        UUID primeira = passada();
        UUID segundo = linha("0.56", "0.10", 3);
        UUID segunda = passada();

        for (List<UUID> desfeitas : List.of(List.of(segunda), List.of(primeira))) {
            desfeitas.forEach(this::desfaz);
            passada();
            assertCompra(compra, "55.00", false);
            assertLigado(primeiro, compra);
            assertLigado(segundo, compra);
        }
    }

    @Test
    @DisplayName("Desfeitas as duas e varrido de novo, uma passada só chega ao mesmo estado")
    void varrerDeNovoDepoisDeDesfazerAsDuas() {
        UUID compra = linha("-30.00", "-4.00", 0);
        UUID primeiro = linha("7.80", "1.00", 2);
        UUID primeira = passada();
        UUID segundo = linha("23.10", "3.00", 3);
        UUID segunda = passada();
        assertCompra(compra, "30.00", false);

        desfaz(primeira);
        assertCompra(compra, "22.50", false);
        desfaz(segunda);
        assertCompra(compra, "0", false);
        passada();

        assertCompra(compra, "30.00", false);
        assertLigado(primeiro, compra);
        assertLigado(segundo, compra);
    }

    @Test
    @DisplayName("Dois créditos com original e um sem, na mesma compra: cada um conta pela parte que devolve")
    void creditosComESemOriginalNaMesmaCompra() {
        UUID compra = linha("-55.00", "-10.00", 0);
        linha("27.90", "5.00", 2);
        passada();
        linha("5.00", null, 3);
        UUID semOriginal = passada();
        linha("16.40", "3.00", 4);
        UUID ultima = passada();
        assertCompra(compra, "49.00", false);

        desfaz(ultima);
        assertCompra(compra, "32.50", false);

        desfaz(semOriginal);
        assertCompra(compra, "27.50", false);
    }

    @Test
    @DisplayName("Os créditos que ficam devolvem o original inteiro: nada da compra volta a contar")
    void oQueFicaAindaCompletaOOriginal() {
        UUID compra = linha("-10.00", "-3.00", 0);
        linha("1.00", null, 2);
        UUID semOriginal = passada();
        linha("6.50", "2.00", 3);
        passada();
        linha("3.30", "1.00", 4);
        passada();
        assertCompra(compra, "10.00", false);

        desfaz(semOriginal);

        // convertidos somam 9,80, e as frações 9,9999: voltaram 3,00 de 3,00
        assertCompra(compra, "10.00", false);
    }

    @Test
    @DisplayName("Estorno inteiro pelo original segue inteiro, mesmo convertido por menos que a compra")
    void aindaInteiroSegueOOriginal() {
        UUID compra = linha("-55.00", "-10.00", 0);
        UUID parcial = ligado("5.60", "1.00", compra);
        ligado("54.60", "10.00", compra);
        estado(compra, true, "5.50");
        UUID passadaDoParcial = registra(compra, parcial);

        desfaz(passadaDoParcial);

        assertCompra(compra, "55.00", true);
    }

    @Test
    @DisplayName("Convertido maior que a compra não a mantém inteira quando o original não voltou todo")
    void convertidoMaiorNaoMantemInteira() {
        UUID compra = linha("-55.00", "-10.00", 0);
        ligado("55.44", "9.90", compra);
        UUID inteiro = ligado("55.40", "10.00", compra);
        estado(compra, true, "54.45");
        UUID passadaDoInteiro = registra(compra, inteiro);

        desfaz(passadaDoInteiro);

        assertCompra(compra, "54.45", false);
    }

    @Test
    @DisplayName("Compra gravada sem o original: os convertidos decidem, como antes")
    void compraSemOriginalSegueOConvertido() {
        UUID compra = linha("-55.00", null, 0);
        linha("20.13", "3.60", 2);
        passada();
        linha("10.07", "1.80", 3);
        UUID segunda = passada();
        assertCompra(compra, "30.20", false);

        desfaz(segunda);

        assertCompra(compra, "20.13", false);
    }

    @Test
    @DisplayName("Compra na moeda da conta, duas passadas: os mesmos números de antes")
    void compraNaMoedaDaConta() {
        UUID compra = linha("-100.00", null, 0);
        linha("60.00", null, 2);
        UUID primeira = passada();
        linha("60.00", null, 3);
        UUID segunda = passada();
        assertCompra(compra, "100.00", false);

        desfaz(segunda);
        assertCompra(compra, "60.00", false);
        passada();
        assertCompra(compra, "100.00", false);
        desfaz(primeira);
        assertCompra(compra, "60.00", false);
    }

    @Test
    @DisplayName("Quem lê a compra e o crédito depois do desfazer, na mesma transação, vê o que ficou")
    void leituraDepoisDoDesfazerNaMesmaTransacao() {
        UUID compra = linha("-55.00", "-10.00", 0);
        UUID primeiro = linha("55.44", "9.90", 2);
        passada();
        UUID segundo = linha("0.56", "0.10", 3);
        passada();
        em.clear();
        // as linhas já estão no contexto de quem chama
        assertThat(repository.findAllById(List.of(compra, primeiro, segundo))).hasSize(3);

        refundService.release(dono.getId(), List.of(compra, segundo));

        BankTransaction depois = repository.findById(compra).orElseThrow();
        assertThat(depois.getRefundedAmount()).isEqualByComparingTo("54.45");
        assertThat(depois.getNetAmount()).isEqualByComparingTo("-0.55");
        BankTransaction solto = repository.findById(segundo).orElseThrow();
        assertThat(solto.isRefunded()).isFalse();
        assertThat(solto.getRefundOfId()).isNull();
        assertThat(repository.findById(primeiro).orElseThrow().getRefundOfId()).isEqualTo(compra);
    }

    @Test
    @DisplayName("Desfeito o estorno inteiro, a compra lida na mesma transação já voltou a contar")
    void compraInteiraLidaDepoisDoDesfazer() {
        UUID compra = linha("-55.00", "-10.00", 0);
        UUID credito = linha("55.40", "10.00", 2);
        passada();
        em.clear();
        assertThat(repository.findById(compra).orElseThrow().isRefunded()).isTrue();

        refundService.release(dono.getId(), List.of(compra, credito));

        assertThat(repository.findById(compra).orElseThrow().isRefunded()).isFalse();
    }

    @Test
    @DisplayName("O que quem chama mudou e ainda não gravou sobrevive ao desfazer")
    void desfazerNaoPerdeMudancaPendente() {
        UUID compra = linha("-55.00", "-10.00", 0);
        UUID credito = linha("55.40", "10.00", 2);
        passada();
        em.clear();
        repository.findById(compra).orElseThrow().setDisplayAlias("Apelido");
        User lido = userRepository.findById(dono.getId()).orElseThrow();
        lido.setName("Outro nome");

        refundService.release(dono.getId(), List.of(compra, credito));

        assertThat(lida(compra).getDisplayAlias()).isEqualTo("Apelido");
        assertThat(lida(compra).isRefunded()).isFalse();
        assertThat(userRepository.findById(dono.getId()).orElseThrow().getName()).isEqualTo("Outro nome");
    }

    @Test
    @DisplayName("O número de consultas do desfazer não cresce com o número de créditos")
    void consultasNaoCrescemComOsCreditos() {
        assertThat(consultasParaDesfazer(20)).isEqualTo(consultasParaDesfazer(2));
    }

    /** Uma passada de {@code n} pares inteiros, mais {@code n} parciais que ficam ligados a uma compra. */
    private long consultasParaDesfazer(int n) {
        UUID comMuitos = linha("-5500.00", "-1000.00", 0);
        IntStream.range(0, n).forEach(i -> ligado("5.60", "1.00", comMuitos));
        Stream<UUID> tocadas = IntStream.range(0, n).boxed().flatMap(i -> {
            UUID compra = linha("-55.00", "-10.00", 0);
            estado(compra, true, "0");
            return Stream.of(compra, ligado("55.40", "10.00", compra));
        });
        UUID doMuitos = ligado("5.60", "1.00", comMuitos);
        UUID run = registra(Stream.concat(tocadas, Stream.of(comMuitos, doMuitos)).toArray(UUID[]::new));

        Statistics contagem = em.getEntityManager().getEntityManagerFactory()
                .unwrap(SessionFactory.class).getStatistics();
        contagem.setStatisticsEnabled(true);
        contagem.clear();
        desfaz(run);
        return contagem.getPrepareStatementCount();
    }

    // ------------------------------------------------------------------ apoio

    /** Uma compra (negativo) ou um crédito que a nomeia, {@code dias} depois dela. */
    private UUID linha(String valor, String original, int dias) {
        boolean compra = valor.startsWith("-");
        return repository.saveAndFlush(BankTransaction.builder()
                .user(dono)
                .transactionId("ext-" + UUID.randomUUID())
                .type(compra ? "DEBIT" : "CREDIT")
                .amount(new BigDecimal(valor))
                .originalAmount(original == null ? null : new BigDecimal(original))
                .originalCurrency(original == null ? null : "USD")
                .description(compra ? "LOJA EXEMPLO" : "Estorno de \"LOJA EXEMPLO\"")
                .date(COMPRA_EM.plusDays(dias))
                .reviewStatus(BankTransaction.ReviewStatus.CONFIRMED)
                .build()).getId();
    }

    /** Um crédito que outra passada já ligou à compra. */
    private UUID ligado(String valor, String original, UUID compra) {
        BankTransaction credito = lida(linha(valor, original, 2));
        credito.setRefunded(true);
        credito.setRefundOfId(compra);
        return repository.saveAndFlush(credito).getId();
    }

    private void estado(UUID compra, boolean inteiro, String abatido) {
        BankTransaction tx = lida(compra);
        tx.setRefunded(inteiro);
        tx.setRefundedAmount(new BigDecimal(abatido));
        repository.saveAndFlush(tx);
    }

    /** Uma varredura inteira, registrada como a higiene a registra. */
    private UUID passada() {
        em.clear();
        RefundReconciliationService.Outcome feito = refundService.sweep(dono.getEmail(), false);
        return registra(Stream.concat(
                feito.details().stream().flatMap(p -> Stream.of(p.purchaseId(), p.refundId())),
                feito.partials().stream().flatMap(p -> Stream.of(p.purchaseId(), p.refundId())))
                .toArray(UUID[]::new));
    }

    private UUID registra(UUID... ids) {
        SweepRun run = SweepRun.builder().id(UUID.randomUUID()).user(dono)
                .kind(SweepRun.Kind.REFUND).affected(ids.length).build();
        when(sweepRunRepository.findByIdAndUserId(run.getId(), dono.getId())).thenReturn(Optional.of(run));
        when(sweepRunRepository.findItemIds(run.getId())).thenReturn(List.of(ids));
        when(sweepRunRepository.markUndone(eq(run.getId()), eq(dono.getId()), any())).thenReturn(1);
        return run.getId();
    }

    private void desfaz(UUID run) {
        em.flush();
        em.clear();
        watchmanService.undo(dono.getEmail(), run);
        em.clear();
    }

    /** Lê do banco: as escritas em massa não passam pelo contexto. */
    private BankTransaction lida(UUID id) {
        em.flush();
        em.clear();
        return repository.findById(id).orElseThrow();
    }

    private void assertCompra(UUID id, String abatido, boolean inteira) {
        BankTransaction compra = lida(id);
        assertThat(compra.getRefundedAmount()).isEqualByComparingTo(abatido);
        assertThat(compra.isRefunded()).isEqualTo(inteira);
    }

    private void assertLigado(UUID credito, UUID compra) {
        assertThat(lida(credito).isRefunded()).isTrue();
        assertThat(lida(credito).getRefundOfId()).isEqualTo(compra);
    }

    private void assertSolto(UUID credito) {
        assertThat(lida(credito).isRefunded()).isFalse();
        assertThat(lida(credito).getRefundOfId()).isNull();
    }
}
