package br.com.economize.repository;

import br.com.economize.model.BankTransaction;
import br.com.economize.model.User;
import br.com.economize.service.DuplicateTransactionService;
import br.com.economize.service.InternalTransferService;
import br.com.economize.service.RefundReconciliationService;
import br.com.economize.service.family.FamilyTransferService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * As consultas rodando de verdade (EC-117).
 *
 * <p>Até aqui todo teste da API dublava o repositório: nenhuma cláusula de dono
 * e nenhum agregado tinha sido executado por banco algum. O que se testava era
 * o serviço acreditando na consulta — nunca a consulta.
 *
 * <p>O alvo é o que uma consulta errada faz de pior: <b>devolver linha de outro
 * usuário</b>. Foi assim que nasceu o IDOR do EC-037, e é o único erro desta
 * camada que nenhum teste de serviço pode pegar, porque o serviço só vê o que o
 * repositório entrega.
 *
 * <p>H2, e não Postgres: as consultas são JPQL puro exatamente para valer nos
 * dois, e o casamento entre entidade e migration é provado por outro caminho —
 * o ensaio com {@code ddl-auto=validate} contra Postgres real.
 */
@DataJpaTest
@Import(RefundReconciliationService.class)
@DisplayName("BankTransactionRepository contra banco (EC-117)")
class BankTransactionRepositoryTest {

    private static final OffsetDateTime JULHO_10 =
            OffsetDateTime.of(2026, 7, 10, 12, 0, 0, 0, ZoneOffset.UTC);

    @Autowired
    private BankTransactionRepository repository;

    @Autowired
    private UserRepository userRepository;

    /** O desfazer do estorno encadeia as consultas daqui (ver "o desfazer do estorno"). */
    @Autowired
    private RefundReconciliationService refundService;

    /**
     * Só para LER de volta o que um {@code @Modifying} escreveu. Update em
     * massa é SQL direto: ele não atualiza a entidade que já está no contexto,
     * então ler sem limpar devolve o valor antigo e o teste passaria (ou
     * falharia) por motivo nenhum.
     */
    @Autowired
    private TestEntityManager em;

    private User dono;
    private User estranho;

    @BeforeEach
    void setUp() {
        dono = userRepository.save(user("dono@economize.test"));
        estranho = userRepository.save(user("estranho@economize.test"));
    }

    private User user(String email) {
        return User.builder()
                .name(email)
                .email(email)
                .password("nao-importa")
                .createdAt(OffsetDateTime.now(ZoneOffset.UTC))
                .build();
    }

    private BankTransaction transacao(User owner, String valor, OffsetDateTime quando) {
        return repository.save(BankTransaction.builder()
                .user(owner)
                .transactionId("ext-" + UUID.randomUUID())
                .type(new BigDecimal(valor).signum() < 0 ? "DEBIT" : "CREDIT")
                .amount(new BigDecimal(valor))
                .description("Lancamento")
                .date(quando)
                .reviewStatus(BankTransaction.ReviewStatus.CONFIRMED)
                .internalTransfer(false)
                .build());
    }

    // --------------------------------------------------- a cláusula de dono

    @Test
    @DisplayName("Id de outro usuário não devolve linha nenhuma")
    void findByIdAndUserIdIgnoraDonoErrado() {
        BankTransaction alheia = transacao(estranho, "-100.00", JULHO_10);

        Optional<BankTransaction> achada =
                repository.findByIdAndUserId(alheia.getId(), dono.getId());

        // A rota responde 404 com isto vazio. Se voltasse a linha, o app
        // exibiria dado de outra pessoa sem nenhum erro aparente
        assertThat(achada).isEmpty();
    }

    @Test
    @DisplayName("O próprio dono encontra a sua transação")
    void findByIdAndUserIdEncontraDoDono() {
        BankTransaction minha = transacao(dono, "-100.00", JULHO_10);

        assertThat(repository.findByIdAndUserId(minha.getId(), dono.getId()))
                .get()
                .extracting(BankTransaction::getId)
                .isEqualTo(minha.getId());
    }

    @Test
    @DisplayName("A listagem por dono não vaza a transação do vizinho")
    void listagemPorDonoNaoVaza() {
        transacao(dono, "-100.00", JULHO_10);
        transacao(estranho, "-999.00", JULHO_10);

        List<BankTransaction> minhas = repository.findAllByUserIdOrderByDateDesc(dono.getId());

        assertThat(minhas).hasSize(1);
        assertThat(minhas.get(0).getAmount()).isEqualByComparingTo("-100.00");
    }

    @Test
    @DisplayName("O id externo é único POR usuário, não global")
    void idExternoEUnicoPorUsuario() {
        BankTransaction minha = transacao(dono, "-100.00", JULHO_10);

        // Duas pessoas podem importar extrato do mesmo banco, e o FITID repete
        // entre elas: dedupe global recusaria a linha da segunda
        assertThat(repository.existsByUserIdAndTransactionId(
                dono.getId(), minha.getTransactionId())).isTrue();
        assertThat(repository.existsByUserIdAndTransactionId(
                estranho.getId(), minha.getTransactionId())).isFalse();
    }

    // ------------------------------------------------- o agregado da análise

    @Test
    @DisplayName("A soma por categoria ignora a perna interna (EC-106)")
    void somaIgnoraTransferenciaInterna() {
        transacao(dono, "-100.00", JULHO_10);
        BankTransaction interna = transacao(dono, "-500.00", JULHO_10);
        interna.setInternalTransfer(true);
        repository.saveAndFlush(interna);

        var totais = repository.sumByCategory(dono.getId(),
                JULHO_10.minusDays(9), JULHO_10.plusDays(1));

        // Pagar a fatura não é despesa nova: a despesa foi a compra. Sem o
        // filtro, conectar cartão e conta dobrava o gasto do mês
        assertThat(totais).hasSize(1);
        assertThat(totais.get(0).getTotal()).isEqualByComparingTo("-100.00");
    }

    @Test
    @DisplayName("A janela é fechada no início e ABERTA no fim")
    void janelaFechadaNoInicioAbertaNoFim() {
        OffsetDateTime inicio = OffsetDateTime.of(2026, 7, 1, 0, 0, 0, 0, ZoneOffset.UTC);
        OffsetDateTime fimExclusivo = OffsetDateTime.of(2026, 8, 1, 0, 0, 0, 0, ZoneOffset.UTC);
        transacao(dono, "-10.00", inicio);
        transacao(dono, "-20.00", fimExclusivo);

        var totais = repository.sumByCategory(dono.getId(), inicio, fimExclusivo);

        // O primeiro instante de agosto pertence a agosto. Contar os dois lados
        // faria o lançamento da virada ser somado em dois meses
        assertThat(totais).hasSize(1);
        assertThat(totais.get(0).getTotal()).isEqualByComparingTo("-10.00");
    }

    @Test
    @DisplayName("A soma não alcança o dado de outro usuário")
    void somaNaoAlcancaOutroUsuario() {
        transacao(estranho, "-777.00", JULHO_10);

        var totais = repository.sumByCategory(dono.getId(),
                JULHO_10.minusDays(1), JULHO_10.plusDays(1));

        assertThat(totais).isEmpty();
    }

    @Test
    @DisplayName("Crédito e débito somam em linhas separadas")
    void creditoEDebitoSeparados() {
        transacao(dono, "4400.00", JULHO_10);
        transacao(dono, "-3500.00", JULHO_10);

        var totais = repository.sumByCategory(dono.getId(),
                JULHO_10.minusDays(1), JULHO_10.plusDays(1));

        assertThat(totais).hasSize(2);
        assertThat(totais)
                .extracting(BankTransactionRepository.CategoryTotal::getType)
                .containsExactlyInAnyOrder("CREDIT", "DEBIT");
    }

    // --------------------------------------------------- limites e carimbo

    @Test
    @DisplayName("Os limites de data saem do próprio usuário")
    void limitesDeDataPorUsuario() {
        OffsetDateTime maio = OffsetDateTime.of(2026, 5, 3, 0, 0, 0, 0, ZoneOffset.UTC);
        OffsetDateTime julho = OffsetDateTime.of(2026, 7, 28, 0, 0, 0, 0, ZoneOffset.UTC);
        transacao(dono, "-10.00", maio);
        transacao(dono, "-20.00", julho);
        transacao(estranho, "-30.00",
                OffsetDateTime.of(2026, 12, 31, 0, 0, 0, 0, ZoneOffset.UTC));

        List<Object[]> limites = repository.findDateBounds(dono.getId());

        assertThat(((OffsetDateTime) limites.get(0)[0]).toInstant()).isEqualTo(maio.toInstant());
        // Dezembro é do vizinho: entrar aqui esticaria o seletor de meses e a
        // data mais recente do EC-137 para um período sem dado do dono
        assertThat(((OffsetDateTime) limites.get(0)[1]).toInstant()).isEqualTo(julho.toInstant());
    }

    @Test
    @DisplayName("Sem transação, os limites vêm nulos em vez de linha nenhuma")
    void limitesSemTransacao() {
        List<Object[]> limites = repository.findDateBounds(dono.getId());

        // min/max sobre conjunto vazio devolve UMA linha de nulos, e é nisso
        // que o serviço se apoia para responder "não há mês nenhum"
        assertThat(limites).hasSize(1);
        assertThat(limites.get(0)[0]).isNull();
    }

    @Test
    @DisplayName("O carimbo de conta só alcança quem ainda não tem origem")
    void carimboDeContaNaoSobrescreve() {
        UUID contaNova = UUID.randomUUID();
        UUID contaAntiga = UUID.randomUUID();
        BankTransaction semOrigem = transacao(dono, "-10.00", JULHO_10);
        BankTransaction jaCarimbada = transacao(dono, "-20.00", JULHO_10);
        jaCarimbada.setAccountId(contaAntiga);
        repository.saveAndFlush(jaCarimbada);

        int alteradas = repository.assignAccount(dono.getId(), contaNova,
                List.of(semOrigem.getId(), jaCarimbada.getId()));
        em.clear();

        assertThat(alteradas).isEqualTo(1);
        assertThat(repository.findById(jaCarimbada.getId()).orElseThrow().getAccountId())
                .isEqualTo(contaAntiga);
        assertThat(repository.findById(semOrigem.getId()).orElseThrow().getAccountId())
                .isEqualTo(contaNova);
    }

    @Test
    @DisplayName("O carimbo não atravessa para a transação de outro usuário")
    void carimboRespeitaODono() {
        UUID conta = UUID.randomUUID();
        BankTransaction alheia = transacao(estranho, "-10.00", JULHO_10);

        int alteradas = repository.assignAccount(dono.getId(), conta, List.of(alheia.getId()));
        em.clear();

        assertThat(alteradas).isZero();
        assertThat(repository.findById(alheia.getId()).orElseThrow().getAccountId()).isNull();
    }

    // ------------------------------------------------- o teto do estorno

    @Test
    @DisplayName("O abate parcial soma, e para no valor da compra")
    void abateParcialTemTeto() {
        BankTransaction compra = transacao(dono, "-100.00", JULHO_10);

        repository.applyPartialRefund(dono.getId(), compra.getId(), new BigDecimal("60.00"));
        em.clear();
        assertThat(repository.findById(compra.getId()).orElseThrow().getRefundedAmount())
                .isEqualByComparingTo("60.00");

        // O serviço já manda só o que resta, mas ele decide com o que LEU: duas
        // varreduras ao mesmo tempo (a higiene e o botão) leem a mesma compra
        // e mandam, cada uma, um abate que cabe. O teto que não depende de
        // quem leu o quê é o do próprio UPDATE
        repository.applyPartialRefund(dono.getId(), compra.getId(), new BigDecimal("60.00"));
        em.clear();
        BankTransaction lida = repository.findById(compra.getId()).orElseThrow();
        assertThat(lida.getRefundedAmount()).isEqualByComparingTo("100.00");
        assertThat(lida.getNetAmount()).isEqualByComparingTo("0.00");
    }

    @Test
    @DisplayName("O crédito só é reivindicado uma vez: a segunda varredura altera zero linhas")
    void creditoSoEReivindicadoUmaVez() {
        BankTransaction compra = transacao(dono, "-100.00", JULHO_10);
        BankTransaction outraCompra = transacao(dono, "-100.00", JULHO_10);
        BankTransaction credito = transacao(dono, "60.00", JULHO_10.plusDays(2));

        int primeira = repository.claimRefund(dono.getId(), credito.getId(), compra.getId());
        // A segunda varredura leu o crédito ANTES de a primeira gravar, e
        // tenta o mesmo — ou outra compra, tanto faz: ele já tem dono
        int segunda = repository.claimRefund(dono.getId(), credito.getId(), outraCompra.getId());
        em.clear();

        assertThat(primeira).isEqualTo(1);
        assertThat(segunda).isZero();
        BankTransaction lido = repository.findById(credito.getId()).orElseThrow();
        assertThat(lido.isRefunded()).isTrue();
        assertThat(lido.getRefundOfId()).isEqualTo(compra.getId());
    }

    @Test
    @DisplayName("Crédito já neutro e sem vínculo ainda pode ser reivindicado; o de outro dono, não")
    void reivindicaONeutroSemVinculo() {
        BankTransaction compra = transacao(dono, "-100.00", JULHO_10);
        // O estorno de cartão: o conector o grava marcado, e ele procura a compra
        BankTransaction neutro = transacao(dono, "60.00", JULHO_10.plusDays(2));
        neutro.setRefunded(true);
        repository.saveAndFlush(neutro);
        BankTransaction alheio = transacao(estranho, "60.00", JULHO_10.plusDays(2));

        assertThat(repository.claimRefund(dono.getId(), neutro.getId(), compra.getId())).isEqualTo(1);
        assertThat(repository.claimRefund(dono.getId(), alheio.getId(), compra.getId())).isZero();
        em.clear();

        assertThat(repository.findById(neutro.getId()).orElseThrow().getRefundOfId())
                .isEqualTo(compra.getId());
        assertThat(repository.findById(alheio.getId()).orElseThrow().isRefunded()).isFalse();
    }

    // ------------------------------------------- o desfazer do estorno
    //
    // O abate de uma compra é a soma de várias passadas. Desfazer UMA delas
    // tira só o que ela abateu: o que as outras marcaram continua marcado, e a
    // compra tem de continuar dizendo isso.

    private BankTransaction creditoLigado(BankTransaction compra, String valor) {
        BankTransaction credito = transacao(dono, valor, JULHO_10.plusDays(2));
        credito.setRefunded(true);
        credito.setRefundOfId(compra.getId());
        return repository.saveAndFlush(credito);
    }

    private BankTransaction lida(BankTransaction tx) {
        return repository.findById(tx.getId()).orElseThrow();
    }

    @Test
    @DisplayName("Desfazer a passada B tira só o que ela abateu: ficam os 60 da A")
    void desfazerTiraSoOAbateDaPassada() {
        BankTransaction compra = compraComAbate("-100.00", "100.00");
        BankTransaction daPassadaA = creditoLigado(compra, "60.00");
        BankTransaction daPassadaB = creditoLigado(compra, "40.00");

        refundService.release(dono.getId(), List.of(compra.getId(), daPassadaB.getId()));
        em.clear();

        // Zerar o abate devolvia a despesa a 100 com o crédito da A ainda
        // marcado: 60 fora da receita e fora do abate
        assertThat(lida(compra).getRefundedAmount()).isEqualByComparingTo("60.00");
        assertThat(lida(compra).getNetAmount()).isEqualByComparingTo("-40.00");
        assertThat(lida(compra).isRefunded()).isFalse();
        assertThat(lida(daPassadaB).isRefunded()).isFalse();
        assertThat(lida(daPassadaB).getRefundOfId()).isNull();
        assertThat(lida(daPassadaA).isRefunded()).isTrue();
        assertThat(lida(daPassadaA).getRefundOfId()).isEqualTo(compra.getId());

        // E desfeita também a A, a compra volta ao valor cheio
        refundService.release(dono.getId(), List.of(compra.getId(), daPassadaA.getId()));
        em.clear();
        assertThat(lida(compra).getRefundedAmount()).isEqualByComparingTo("0.00");
        assertThat(lida(daPassadaA).isRefunded()).isFalse();
    }

    @Test
    @DisplayName("Desfazer o par inteiro solta as duas pernas")
    void desfazerParInteiro() {
        BankTransaction compra = transacao(dono, "-100.00", JULHO_10);
        compra.setRefunded(true);
        repository.saveAndFlush(compra);
        BankTransaction credito = creditoLigado(compra, "100.00");

        refundService.release(dono.getId(), List.of(compra.getId(), credito.getId()));
        em.clear();

        assertThat(lida(compra).isRefunded()).isFalse();
        assertThat(lida(compra).getRefundedAmount()).isEqualByComparingTo("0.00");
        assertThat(lida(credito).isRefunded()).isFalse();
        assertThat(lida(credito).getRefundOfId()).isNull();
    }

    @Test
    @DisplayName("Compra estornada por inteiro noutra passada continua fora das somas")
    void desfazerParcialNaoSoltaOEstornoInteiro() {
        // A passada B abateu 60; depois a passada A achou o estorno do valor
        // todo e marcou a compra. Desfazer a B não desfaz a A
        BankTransaction compra = compraComAbate("-100.00", "60.00");
        compra.setRefunded(true);
        repository.saveAndFlush(compra);
        BankTransaction parcialDaB = creditoLigado(compra, "60.00");
        BankTransaction inteiroDaA = creditoLigado(compra, "100.00");

        refundService.release(dono.getId(), List.of(compra.getId(), parcialDaB.getId()));
        em.clear();

        assertThat(lida(compra).isRefunded()).isTrue();
        assertThat(lida(compra).getRefundedAmount()).isEqualByComparingTo("100.00");
        assertThat(lida(inteiroDaA).isRefunded()).isTrue();
        assertThat(lida(parcialDaB).isRefunded()).isFalse();
    }

    @Test
    @DisplayName("Desfeito o estorno inteiro, a compra volta a contar pelo líquido do parcial que ficou")
    void desfazerInteiroMantemOParcial() {
        BankTransaction compra = compraComAbate("-100.00", "60.00");
        compra.setRefunded(true);
        repository.saveAndFlush(compra);
        BankTransaction parcialDaB = creditoLigado(compra, "60.00");
        BankTransaction inteiroDaA = creditoLigado(compra, "100.00");

        refundService.release(dono.getId(), List.of(compra.getId(), inteiroDaA.getId()));
        em.clear();

        assertThat(lida(compra).isRefunded()).isFalse();
        assertThat(lida(compra).getRefundedAmount()).isEqualByComparingTo("60.00");
        assertThat(lida(parcialDaB).getRefundOfId()).isEqualTo(compra.getId());
        assertThat(lida(inteiroDaA).isRefunded()).isFalse();
    }

    @Test
    @DisplayName("O abate recalculado respeita o teto do valor da compra")
    void desfazerRecalculaComTeto() {
        // Dado de antes do teto: três créditos ligados somando 130
        BankTransaction compra = compraComAbate("-100.00", "130.00");
        creditoLigado(compra, "60.00");
        creditoLigado(compra, "60.00");
        BankTransaction terceiro = creditoLigado(compra, "10.00");

        refundService.release(dono.getId(), List.of(compra.getId(), terceiro.getId()));
        em.clear();

        // Ficaram 120 ligados; a compra vale 100
        assertThat(lida(compra).getRefundedAmount()).isEqualByComparingTo("100.00");
    }

    @Test
    @DisplayName("Passada que só gravou o crédito ainda acha a compra dele")
    void desfazerAchaACompraPeloCredito() {
        BankTransaction compra = compraComAbate("-100.00", "100.00");
        creditoLigado(compra, "60.00");
        BankTransaction daPassada = creditoLigado(compra, "40.00");

        refundService.release(dono.getId(), List.of(daPassada.getId()));
        em.clear();

        assertThat(lida(compra).getRefundedAmount()).isEqualByComparingTo("60.00");
    }

    @Test
    @DisplayName("O desfazer não atravessa para as linhas de outro usuário")
    void desfazerRespeitaODono() {
        BankTransaction alheia = transacao(estranho, "-100.00", JULHO_10);
        alheia.setRefundedAmount(new BigDecimal("60.00"));
        repository.saveAndFlush(alheia);
        BankTransaction creditoAlheio = transacao(estranho, "60.00", JULHO_10.plusDays(2));
        creditoAlheio.setRefunded(true);
        creditoAlheio.setRefundOfId(alheia.getId());
        repository.saveAndFlush(creditoAlheio);

        refundService.release(dono.getId(), List.of(alheia.getId(), creditoAlheio.getId()));
        em.clear();

        assertThat(lida(alheia).getRefundedAmount()).isEqualByComparingTo("60.00");
        assertThat(lida(creditoAlheio).isRefunded()).isTrue();
        assertThat(lida(creditoAlheio).getRefundOfId()).isEqualTo(alheia.getId());
    }

    // ------------------------------------- o líquido com piso em zero no banco
    //
    // Com o teto na varredura o caso deixa de nascer, mas linha gravada antes
    // dele pode existir: compra de 100 com 120 abatidos. Em Java,
    // getNetAmount() dá zero. A consulta fazia a conta inline SEM o piso e
    // devolvia +20 dentro da despesa — abatendo 20 das OUTRAS compras da
    // categoria. As duas contas têm de dizer o mesmo.

    /** Grava o estado antigo direto: o UPDATE do serviço não deixa mais passar. */
    private BankTransaction compraComAbate(String valor, String abatido) {
        BankTransaction compra = transacao(dono, valor, JULHO_10);
        compra.setRefundedAmount(new BigDecimal(abatido));
        return repository.saveAndFlush(compra);
    }

    @Test
    @DisplayName("Compra com mais estorno do que valor soma zero, e não despesa positiva")
    void somaTemPisoEmZero() {
        BankTransaction antiga = compraComAbate("-100.00", "120.00");

        var totais = repository.sumByCategory(dono.getId(),
                JULHO_10.minusDays(9), JULHO_10.plusDays(1));

        assertThat(totais).hasSize(1);
        assertThat(totais.get(0).getTotal()).isEqualByComparingTo(antiga.getNetAmount());
        assertThat(totais.get(0).getTotal()).isEqualByComparingTo("0.00");
    }

    @Test
    @DisplayName("O piso vale por LINHA: o excesso de uma compra não abate a vizinha")
    void pisoPorLinhaNaoPorSoma() {
        compraComAbate("-100.00", "120.00");
        transacao(dono, "-50.00", JULHO_10);

        var totais = repository.sumByCategory(dono.getId(),
                JULHO_10.minusDays(9), JULHO_10.plusDays(1));

        // Piso em volta da soma daria -30; o certo é 0 + (-50)
        assertThat(totais).hasSize(1);
        assertThat(totais.get(0).getTotal()).isEqualByComparingTo("-50.00");
        assertThat(totais.get(0).getTxCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("O estorno parcial comum continua valendo o líquido")
    void parcialComumSegueLiquido() {
        BankTransaction compra = compraComAbate("-604.91", "18.50");

        var totais = repository.sumByCategory(dono.getId(),
                JULHO_10.minusDays(9), JULHO_10.plusDays(1));

        assertThat(totais.get(0).getTotal()).isEqualByComparingTo("-586.41");
        assertThat(totais.get(0).getTotal()).isEqualByComparingTo(compra.getNetAmount());
    }

    @Test
    @DisplayName("A visão da casa tem o mesmo piso")
    void visaoDaCasaTemOMesmoPiso() {
        compraComAbate("-100.00", "120.00");
        transacao(dono, "-50.00", JULHO_10);

        var totais = repository.sumByCategoryShared(dono.getId(),
                JULHO_10.minusDays(9), JULHO_10.plusDays(1),
                List.of(), List.of(), true);

        assertThat(totais).hasSize(1);
        assertThat(totais.get(0).getTotal()).isEqualByComparingTo("-50.00");
    }

    // ------------------------------------------- a escolha feita pela pessoa
    // As escolhas entram pelos serviços, que é por onde a API as grava; as
    // marcas em bloco são as mesmas que toda varredura e todo desfazer usam.

    @Test
    @DisplayName("Movimentação própria: marca em bloco e desfazer pulam a linha decidida à mão")
    void escolhaDeMovimentacaoPropriaVenceOBloco() {
        InternalTransferService service = new InternalTransferService(repository, userRepository);
        BankTransaction naoEMinha = transacao(dono, "10.00", JULHO_10);
        BankTransaction eMinha = transacao(dono, "20.00", JULHO_10);
        BankTransaction intocada = transacao(dono, "30.00", JULHO_10);
        List<UUID> ids = List.of(naoEMinha.getId(), eMinha.getId(), intocada.getId());
        service.setInternal(dono.getEmail(), naoEMinha.getId(), false);
        service.setInternal(dono.getEmail(), eMinha.getId(), true);
        em.flush();

        assertThat(repository.markAsInternalTransfer(dono.getId(), ids)).isEqualTo(1);
        em.clear();
        assertThat(relida(naoEMinha).isInternalTransfer()).isFalse();
        assertThat(relida(intocada).isInternalTransfer()).isTrue();

        assertThat(repository.clearInternalTransfer(dono.getId(), ids)).isEqualTo(1);
        em.clear();
        assertThat(relida(eMinha).isInternalTransfer()).isTrue();
        assertThat(relida(intocada).isInternalTransfer()).isFalse();

        // a pessoa pode mudar de ideia quando quiser
        service.setInternal(dono.getEmail(), eMinha.getId(), false);
        em.flush();
        em.clear();
        assertThat(relida(eMinha).isInternalTransfer()).isFalse();
    }

    @Test
    @DisplayName("Fatura: a linha que a pessoa desmarcou não é candidata ao pareamento retroativo")
    void escolhaTiraALinhaDoPareamentoDeFatura() {
        InternalTransferService service = new InternalTransferService(repository, userRepository);
        BankTransaction decidida = transacao(dono, "-500.00", JULHO_10);
        BankTransaction intocada = transacao(dono, "-500.00", JULHO_10);
        service.setInternal(dono.getEmail(), decidida.getId(), false);

        assertThat(repository.findUnmarkedByAmountInWindow(dono.getId(), new BigDecimal("-500.00"),
                JULHO_10.minusDays(1), JULHO_10.plusDays(1)))
                .extracting(BankTransaction::getId).containsExactly(intocada.getId());
    }

    @Test
    @DisplayName("Duplicata: marca em bloco e desfazer pulam a linha decidida à mão")
    void escolhaDeDuplicataVenceOBloco() {
        DuplicateTransactionService service = new DuplicateTransactionService(repository, userRepository);
        BankTransaction restaurada = transacao(dono, "-10.00", JULHO_10);
        BankTransaction descartada = transacao(dono, "-20.00", JULHO_10);
        BankTransaction intocada = transacao(dono, "-30.00", JULHO_10);
        List<UUID> ids = List.of(restaurada.getId(), descartada.getId(), intocada.getId());
        service.setIgnored(dono.getEmail(), restaurada.getId(), false);
        service.setIgnored(dono.getEmail(), descartada.getId(), true);
        em.flush();

        assertThat(repository.markAsIgnoredDuplicate(dono.getId(), ids)).isEqualTo(1);
        em.clear();
        assertThat(relida(restaurada).isIgnored()).isFalse();
        assertThat(relida(descartada).getIgnoredReason()).isEqualTo(BankTransaction.IgnoredReason.USER);

        assertThat(repository.clearIgnored(dono.getId(), ids)).isEqualTo(1);
        em.clear();
        assertThat(relida(descartada).isIgnored()).isTrue();
        assertThat(relida(intocada).isIgnored()).isFalse();
    }

    @Test
    @DisplayName("Casa: marca em bloco e desfazer pulam a linha decidida à mão")
    void escolhaDaCasaVenceOBloco() {
        FamilyTransferService service = new FamilyTransferService(null, repository, userRepository);
        BankTransaction naoEDaCasa = transacao(dono, "-10.00", JULHO_10);
        BankTransaction eDaCasa = transacao(dono, "-20.00", JULHO_10);
        BankTransaction intocada = transacao(dono, "-30.00", JULHO_10);
        List<UUID> ids = List.of(naoEDaCasa.getId(), eDaCasa.getId(), intocada.getId());
        service.setFamilyTransfer(dono.getEmail(), naoEDaCasa.getId(), false);
        service.setFamilyTransfer(dono.getEmail(), eDaCasa.getId(), true);
        em.flush();

        assertThat(repository.markAsFamilyTransfer(dono.getId(), ids)).isEqualTo(1);
        em.clear();
        assertThat(relida(naoEDaCasa).isFamilyTransfer()).isFalse();

        assertThat(repository.clearFamilyTransfer(dono.getId(), ids)).isEqualTo(1);
        em.clear();
        assertThat(relida(eDaCasa).isFamilyTransfer()).isTrue();
        assertThat(relida(intocada).isFamilyTransfer()).isFalse();
    }

    // ------------------------------------------------- somas e recortes no banco

    private static final OffsetDateTime JULHO = OffsetDateTime.of(2026, 7, 1, 0, 0, 0, 0, ZoneOffset.UTC);
    private static final OffsetDateTime AGOSTO = JULHO.plusMonths(1);

    private BankTransaction na(UUID categoria, String valor, String abatido) {
        BankTransaction tx = transacao(dono, valor, JULHO_10);
        tx.setCategoryId(categoria);
        tx.setRefundedAmount(new BigDecimal(abatido));
        return tx;
    }

    /** Uma linha de cada tipo que nenhuma soma do app conta. */
    private void linhasQueNaoContam(UUID categoria) {
        na(categoria, "-1000.00", "0").setIgnored(true);
        na(categoria, "-1000.00", "0").setInternalTransfer(true);
        na(categoria, "-1000.00", "0").setRefunded(true);
    }

    @Test
    @DisplayName("Gasto por categoria: líquido de estorno, com piso em zero por linha, só despesa que conta")
    void somaDoTetoPorCategoria() {
        UUID mercado = UUID.randomUUID();
        UUID lazer = UUID.randomUUID();
        na(mercado, "-100.37", "20.15");
        na(mercado, "-10.00", "0");
        // abatido além do valor: vale zero, e não abate as outras compras
        na(mercado, "-50.00", "60.00");
        // entrada na mesma categoria não devolve teto
        na(mercado, "33.00", "0");
        na(lazer, "-7.01", "0");
        na(null, "-500.00", "0");
        linhasQueNaoContam(mercado);
        transacao(dono, "-900.00", AGOSTO).setCategoryId(mercado);
        transacao(estranho, "-900.00", JULHO_10).setCategoryId(mercado);
        em.flush();

        java.util.Map<Object, BigDecimal> somas = new java.util.HashMap<>();
        repository.sumSpentByCategory(dono.getId(), JULHO, AGOSTO)
                .forEach(linha -> somas.put(linha[0], (BigDecimal) linha[1]));

        assertThat(somas).containsOnlyKeys(mercado, lazer);
        assertThat(somas.get(mercado)).isEqualByComparingTo("-90.22");
        assertThat(somas.get(lazer)).isEqualByComparingTo("-7.01");
    }

    @Test
    @DisplayName("Despesas que contam: sem entrada, interna, estornada, ignorada nem linha de outra pessoa")
    void despesasQueContam() {
        BankTransaction antiga = transacao(dono, "-10.00", JULHO.minusYears(2));
        BankTransaction recente = transacao(dono, "-20.00", JULHO_10);
        transacao(dono, "30.00", JULHO_10);
        transacao(estranho, "-40.00", JULHO_10);
        linhasQueNaoContam(null);
        em.flush();

        assertThat(repository.findCountedExpenses(dono.getId())).extracting(BankTransaction::getId)
                .containsExactly(recente.getId(), antiga.getId());
    }

    @Test
    @DisplayName("Despesas a partir de um piso: o piso entra, o centavo abaixo não, e o fim da janela é exclusivo")
    void despesasAPartirDoPiso() {
        BankTransaction noPiso = transacao(dono, "-80.00", JULHO);
        BankTransaction acima = transacao(dono, "-80.01", JULHO_10);
        transacao(dono, "-79.99", JULHO_10);
        transacao(dono, "500.00", JULHO_10);
        transacao(dono, "-500.00", AGOSTO);
        linhasQueNaoContam(null);
        em.flush();

        assertThat(repository.findCountedExpensesFrom(dono.getId(), JULHO, AGOSTO, new BigDecimal("80.00")))
                .extracting(BankTransaction::getId).containsExactly(acima.getId(), noPiso.getId());
    }

    @Test
    @DisplayName("Linhas do extrato para investimentos: só a perna interna fica de fora")
    void linhasDoExtrato() {
        UUID categoria = UUID.randomUUID();
        BankTransaction aplicacao = na(categoria, "-100.00", "0");
        aplicacao.setDisplayAlias("Reserva");
        na(categoria, "-700.00", "0").setInternalTransfer(true);
        transacao(estranho, "-900.00", JULHO_10);
        em.flush();

        assertThat(repository.findStatementLines(dono.getId(), JULHO, AGOSTO)).singleElement()
                .satisfies(linha -> {
                    assertThat(linha.getId()).isEqualTo(aplicacao.getId());
                    assertThat(linha.getAmount()).isEqualByComparingTo("-100.00");
                    assertThat(linha.getType()).isEqualTo("DEBIT");
                    assertThat(linha.getDescription()).isEqualTo("Lancamento");
                    assertThat(linha.getDisplayAlias()).isEqualTo("Reserva");
                    assertThat(linha.getCategoryId()).isEqualTo(categoria);
                    assertThat(linha.getAccountId()).isNull();
                });
    }

    private BankTransaction relida(BankTransaction tx) {
        return repository.findById(tx.getId()).orElseThrow();
    }
}
