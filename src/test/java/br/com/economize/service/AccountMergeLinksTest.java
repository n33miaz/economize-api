package br.com.economize.service;

import br.com.economize.model.CardBill;
import br.com.economize.model.ConnectorAccount;
import br.com.economize.model.FamilyGroup;
import br.com.economize.model.FamilyMember;
import br.com.economize.model.InvestmentPosition;
import br.com.economize.model.InvoiceReserve;
import br.com.economize.model.PurchasePreference;
import br.com.economize.model.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * O que a pessoa escolheu e apontava para a conta que some na fusão.
 *
 * <p>Os vínculos são gravados de verdade: um mock do repositório aceitaria
 * qualquer consulta, inclusive uma sem a cláusula de dono. As regras das FKs de
 * produção, que o H2 não tem, estão em {@code AccountMergePostgresIT}.
 */
@DataJpaTest
@Import(AccountMergeService.class)
@DisplayName("Fusão de contas leva junto o que apontava para a origem")
class AccountMergeLinksTest {

    private static final LocalDate AGOSTO = LocalDate.of(2026, 8, 8);
    private static final LocalDate SETEMBRO = LocalDate.of(2026, 9, 8);

    @Autowired
    private AccountMergeService service;

    @Autowired
    private TestEntityManager em;

    private User dono;
    private User estranho;
    private ConnectorAccount origem;
    private ConnectorAccount destino;

    @BeforeEach
    void setUp() {
        dono = usuario("dono@economize.test");
        estranho = usuario("estranho@economize.test");
        origem = cartao("Cartão ····1311", null);
        destino = cartao("Cartão ligado ····1311", UUID.randomUUID());
    }

    @Test
    @DisplayName("o cartão da preferência de compra passa a ser o destino")
    void movesPurchasePreference() {
        em.persist(preferencia(dono));
        // Linha alheia apontando para a mesma conta: não deveria existir, e a
        // fusão de uma pessoa não pode escrever na linha de outra
        em.persist(preferencia(estranho));

        merge();

        assertThat(em.find(PurchasePreference.class, dono.getId()).getCardAccountId())
                .isEqualTo(destino.getId());
        assertThat(em.find(PurchasePreference.class, estranho.getId()).getCardAccountId())
                .isEqualTo(origem.getId());
    }

    @Test
    @DisplayName("a reserva guardada na origem continua dizendo onde o dinheiro está")
    void movesWhereReserveIsHeld() {
        ConnectorAccount outroCartao = cartao("Outro cartão ····4000", null);
        InvoiceReserve deOutroCartao = em.persist(reserva(outroCartao, "2026-09"));
        // O cartão e o lugar do dinheiro na mesma conta: os dois vínculos mudam
        InvoiceReserve daOrigem = em.persist(reserva(origem, "2026-10"));

        merge();

        assertThat(em.find(InvoiceReserve.class, deOutroCartao.getId()).getHeldInAccount().getId())
                .isEqualTo(destino.getId());
        InvoiceReserve movida = em.find(InvoiceReserve.class, daOrigem.getId());
        assertThat(movida.getCardAccount().getId()).isEqualTo(destino.getId());
        assertThat(movida.getHeldInAccount().getId()).isEqualTo(destino.getId());
    }

    @Test
    @DisplayName("a posição de investimento muda de conta, e só a do dono")
    void movesInvestmentPosition() {
        InvestmentPosition minha = em.persist(posicao(dono));
        InvestmentPosition alheia = em.persist(posicao(estranho));

        merge();

        assertThat(em.find(InvestmentPosition.class, minha.getId()).getAccountId()).isEqualTo(destino.getId());
        assertThat(em.find(InvestmentPosition.class, alheia.getId()).getAccountId()).isEqualTo(origem.getId());
    }

    // ------------------------------------------------- limite compartilhado

    @Test
    @DisplayName("quem dividia o limite da origem passa a dividir o do destino")
    void movesSharedLimit() {
        origem.setCreditLimit(new BigDecimal("5000.00"));
        ConnectorAccount virtual = cartao("Virtual ····9001", null);
        virtual.setCreditLimitSharedWith(origem.getId());

        merge();

        assertThat(conta(virtual).getCreditLimitSharedWith()).isEqualTo(destino.getId());
        // O ponteiro sem o valor diria "divide o limite de ninguém"
        assertThat(conta(destino).getCreditLimit()).isEqualByComparingTo("5000.00");
    }

    @Test
    @DisplayName("o limite que o destino já tem não é trocado pelo da origem")
    void keepsTargetLimit() {
        origem.setCreditLimit(new BigDecimal("5000.00"));
        destino.setCreditLimit(new BigDecimal("7000.00"));

        merge();

        assertThat(conta(destino).getCreditLimit()).isEqualByComparingTo("7000.00");
    }

    /** O CHECK da V36 recusa a conta que aponta para si mesma. */
    @Test
    @DisplayName("destino que dividia o limite da origem vira o dono do limite")
    void targetSharingSourceLimitBecomesOwner() {
        origem.setCreditLimit(new BigDecimal("5000.00"));
        destino.setCreditLimitSharedWith(origem.getId());

        merge();

        assertThat(conta(destino).getCreditLimitSharedWith()).isNull();
        assertThat(conta(destino).getCreditLimit()).isEqualByComparingTo("5000.00");
    }

    @Test
    @DisplayName("destino que divide o limite de um terceiro: o ponteiro vai direto ao dono do limite")
    void sharedLimitNeverChains() {
        ConnectorAccount donoDoLimite = cartao("Principal ····7000", null);
        donoDoLimite.setCreditLimit(new BigDecimal("9000.00"));
        destino.setCreditLimitSharedWith(donoDoLimite.getId());
        origem.setCreditLimit(new BigDecimal("5000.00"));
        ConnectorAccount virtual = cartao("Virtual ····9001", null);
        virtual.setCreditLimitSharedWith(origem.getId());

        merge();

        assertThat(conta(virtual).getCreditLimitSharedWith()).isEqualTo(donoDoLimite.getId());
        assertThat(conta(destino).getCreditLimitSharedWith()).isEqualTo(donoDoLimite.getId());
        // Quem divide a bolsa de outro não guarda valor próprio
        assertThat(conta(destino).getCreditLimit()).isNull();
    }

    /** Mover os dois ponteiros sem olhar daria uma volta: virtual → destino → virtual. */
    @Test
    @DisplayName("destino que chega à origem por outro cartão também vira o dono do limite")
    void sharedLimitNeverLoops() {
        origem.setCreditLimit(new BigDecimal("5000.00"));
        ConnectorAccount virtual = cartao("Virtual ····9001", null);
        virtual.setCreditLimitSharedWith(origem.getId());
        destino.setCreditLimitSharedWith(virtual.getId());

        merge();

        assertThat(conta(destino).getCreditLimitSharedWith()).isNull();
        assertThat(conta(destino).getCreditLimit()).isEqualByComparingTo("5000.00");
        assertThat(conta(virtual).getCreditLimitSharedWith()).isEqualTo(destino.getId());
    }

    /** Corrente gravada antes de a declaração recusá-la: destino → meio → virtual → origem. */
    @Test
    @DisplayName("destino que chega à origem por uma corrente longa vira o dono do limite")
    void longChainNeverLoops() {
        origem.setCreditLimit(new BigDecimal("5000.00"));
        ConnectorAccount virtual = cartao("Virtual ····9001", null);
        virtual.setCreditLimitSharedWith(origem.getId());
        ConnectorAccount meio = cartao("Adicional ····9002", null);
        meio.setCreditLimitSharedWith(virtual.getId());
        destino.setCreditLimitSharedWith(meio.getId());

        merge();

        assertThat(conta(destino).getCreditLimitSharedWith()).isNull();
        assertThat(conta(destino).getCreditLimit()).isEqualByComparingTo("5000.00");
        assertThat(conta(virtual).getCreditLimitSharedWith()).isEqualTo(destino.getId());
        assertThat(conta(meio).getCreditLimitSharedWith()).isEqualTo(virtual.getId());
    }

    @Test
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SAME_THREAD)
    @DisplayName("volta já gravada entre dois cartões não prende a fusão")
    void existingLoopDoesNotHang() {
        ConnectorAccount virtual = cartao("Virtual ····9001", null);
        ConnectorAccount meio = cartao("Adicional ····9002", null);
        virtual.setCreditLimitSharedWith(meio.getId());
        meio.setCreditLimitSharedWith(virtual.getId());
        destino.setCreditLimitSharedWith(meio.getId());

        merge();

        assertThat(conta(destino).getCreditLimitSharedWith()).isEqualTo(meio.getId());
    }

    // ------------------------------------------------- faturas do banco

    @Test
    @DisplayName("a fatura que o destino não tem muda de conta")
    void movesMissingBills() {
        em.persist(fatura(destino, "nova-set", SETEMBRO, "310.00"));
        CardBill agosto = em.persist(fatura(origem, "velha-ago", AGOSTO, "120.00"));
        CardBill semFechamento = em.persist(fatura(origem, "velha-aberta", null, "15.00"));

        merge();

        assertThat(em.find(CardBill.class, agosto.getId()).getAccountId()).isEqualTo(destino.getId());
        assertThat(em.find(CardBill.class, semFechamento.getId()).getAccountId()).isEqualTo(destino.getId());
    }

    @Test
    @DisplayName("fatura repetida, pelo id do provedor ou pelo mês de fechamento, não passa para o destino")
    void leavesRepeatedBillsBehind() {
        em.persist(fatura(destino, "mesmo-id", AGOSTO, "120.00"));
        em.persist(fatura(destino, "nova-set", SETEMBRO, "310.00"));
        em.persist(fatura(origem, "mesmo-id", null, "99.00"));
        // Conexão refeita: o provedor dá outro id à mesma fatura de setembro
        em.persist(fatura(origem, "velha-set", SETEMBRO.plusDays(1), "300.00"));

        merge();

        assertThat(totaisDoDestino()).containsExactlyInAnyOrder("120.00", "310.00");
    }

    // ------------------------------------------------- compartilhamento com a casa

    @Test
    @DisplayName("a casa via a origem: passa a ver a conta que ficou")
    void sharedSourceBecomesSharedTarget() {
        ConnectorAccount outra = cartao("Outro cartão ····4000", null);

        assertThat(compartilhadasDepois(origem.getId(), outra.getId()))
                .containsExactlyInAnyOrder(destino.getId(), outra.getId());
    }

    @Test
    @DisplayName("a casa via as duas: sobra o destino, uma vez")
    void bothSharedKeepsTarget() {
        assertThat(compartilhadasDepois(origem.getId(), destino.getId())).containsExactly(destino.getId());
    }

    @Test
    @DisplayName("a casa não via nenhuma das duas: a fusão não abre nada")
    void unsharedStaysHidden() {
        ConnectorAccount outra = cartao("Outro cartão ····4000", null);

        assertThat(compartilhadasDepois(outra.getId())).containsExactly(outra.getId());
    }

    /** Lista vazia quer dizer "todas": escrever o destino nela esconderia as outras. */
    @Test
    @DisplayName("lista vazia continua vazia")
    void emptyListStaysEmpty() {
        assertThat(compartilhadasDepois()).isEmpty();
    }

    // ------------------------------------------------- fixtures

    private void merge() {
        em.flush();
        em.clear();
        service.merge(dono.getEmail(), origem.getId(), destino.getId());
        em.flush();
        em.clear();
        assertThat(em.find(ConnectorAccount.class, origem.getId())).isNull();
    }

    private Set<UUID> compartilhadasDepois(UUID... antes) {
        FamilyGroup casa = em.persist(FamilyGroup.builder().name("Casa").owner(dono).build());
        FamilyMember membro = em.persist(FamilyMember.builder()
                .group(casa).user(dono).role(FamilyMember.Role.OWNER)
                .shareScope(FamilyMember.ShareScope.TOTALS)
                .sharedAccountIds(new HashSet<>(List.of(antes)))
                .build());

        merge();

        return em.find(FamilyMember.class, membro.getId()).getSharedAccountIds();
    }

    private List<String> totaisDoDestino() {
        return em.getEntityManager()
                .createQuery("select b from CardBill b where b.accountId = :id", CardBill.class)
                .setParameter("id", destino.getId())
                .getResultStream()
                .map(b -> b.getTotalAmount().setScale(2).toPlainString())
                .toList();
    }

    private ConnectorAccount conta(ConnectorAccount account) {
        return em.find(ConnectorAccount.class, account.getId());
    }

    private User usuario(String email) {
        return em.persist(User.builder()
                .name("Pessoa").email(email).password("nao-importa")
                .createdAt(OffsetDateTime.now(ZoneOffset.UTC)).build());
    }

    private ConnectorAccount cartao(String nome, UUID pluggyItemId) {
        return em.persist(ConnectorAccount.builder()
                .user(dono).providerAccountId("prov-" + UUID.randomUUID())
                .name(nome).institution("Banco")
                .type(ConnectorAccount.AccountType.CREDIT_CARD)
                .pluggyItemId(pluggyItemId).build());
    }

    private PurchasePreference preferencia(User user) {
        return PurchasePreference.builder()
                .userId(user.getId()).cadence("MONTHLY").weekendPreferred(true)
                .paymentMode("CARD").cardAccountId(origem.getId()).build();
    }

    private InvoiceReserve reserva(ConnectorAccount cartao, String ciclo) {
        return InvoiceReserve.builder()
                .user(dono).cardAccount(cartao).reference(ciclo)
                .amount(new BigDecimal("300.00")).heldInAccount(origem).build();
    }

    private InvestmentPosition posicao(User user) {
        return InvestmentPosition.builder()
                .user(user).source(InvestmentPosition.Source.MANUAL)
                .name("Título de exemplo").type(InvestmentPosition.Type.FIXED_INCOME)
                .currency("BRL").currentValue(new BigDecimal("1000.00"))
                .accountId(origem.getId()).build();
    }

    private CardBill fatura(ConnectorAccount cartao, String externalId, LocalDate fechamento, String total) {
        return CardBill.builder()
                .user(dono).accountId(cartao.getId()).externalId(externalId)
                .closingDate(fechamento).totalAmount(new BigDecimal(total)).build();
    }
}
