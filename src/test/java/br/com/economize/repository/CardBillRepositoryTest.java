package br.com.economize.repository;

import br.com.economize.model.CardBill;
import br.com.economize.model.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@DisplayName("Faturas do banco: a ordem quando duas fecham no mesmo dia")
class CardBillRepositoryTest {

    private static final OffsetDateTime LEITURA = OffsetDateTime.of(2026, 9, 10, 12, 0, 0, 0, ZoneOffset.UTC);

    @Autowired
    private CardBillRepository bills;
    @Autowired
    private TestEntityManager em;

    /**
     * A fatura trazida por uma fusão parou no tempo; a da conta que ficou segue
     * sincronizando. Nas duas contas a ordem de gravação é a oposta, para que
     * a ordem natural do banco não acerte as duas por acaso.
     */
    @Test
    @DisplayName("mesma data de fechamento: a lida por último vem primeiro")
    void lastSyncedFirst() {
        User dono = em.persist(User.builder()
                .name("Pessoa").email("dono@economize.test").password("nao-importa")
                .createdAt(LEITURA).build());
        UUID paradaAntes = UUID.randomUUID();
        fatura(dono, paradaAntes, "parada", LEITURA.minusDays(20));
        fatura(dono, paradaAntes, "viva", LEITURA);
        UUID vivaAntes = UUID.randomUUID();
        fatura(dono, vivaAntes, "viva", LEITURA);
        fatura(dono, vivaAntes, "parada", LEITURA.minusDays(20));
        em.flush();
        em.clear();

        for (UUID conta : new UUID[]{paradaAntes, vivaAntes}) {
            assertThat(bills.findNewestFirstByAccountId(conta))
                    .extracting(CardBill::getExternalId)
                    .containsExactly("viva", "parada");
        }
    }

    /**
     * Uma sincronização carimba a mesma hora em todas as faturas que grava. Nas
     * duas contas a ordem de gravação é a oposta, como no teste acima.
     */
    @Test
    @DisplayName("mesma data e mesma leitura: o id decide, em qualquer ordem de gravação")
    void idBreaksTheTie() {
        User dono = em.persist(User.builder()
                .name("Pessoa").email("dono@economize.test").password("nao-importa")
                .createdAt(LEITURA).build());
        em.flush();
        UUID menorAntes = UUID.randomUUID();
        UUID menor = faturaComId(dono, menorAntes, "11111111-0000-4000-8000-000000000001");
        UUID maior = faturaComId(dono, menorAntes, "22222222-0000-4000-8000-000000000001");
        UUID maiorAntes = UUID.randomUUID();
        UUID outraMaior = faturaComId(dono, maiorAntes, "22222222-0000-4000-8000-000000000002");
        UUID outraMenor = faturaComId(dono, maiorAntes, "11111111-0000-4000-8000-000000000002");

        assertThat(bills.findNewestFirstByAccountId(menorAntes))
                .extracting(CardBill::getId).containsExactly(maior, menor);
        assertThat(bills.findNewestFirstByAccountId(maiorAntes))
                .extracting(CardBill::getId).containsExactly(outraMaior, outraMenor);
    }

    /** Por SQL: o id é gerado pela entidade, e aqui ele é o que o teste escolhe. */
    private UUID faturaComId(User dono, UUID conta, String id) {
        em.getEntityManager().createNativeQuery("insert into card_bills "
                        + "(id, user_id, account_id, external_id, closing_date, total_amount, allows_installments, "
                        + "synced_at, created_at, updated_at) "
                        + "values (?1, ?2, ?3, ?4, ?5, 310.00, false, ?6, ?6, ?6)")
                .setParameter(1, UUID.fromString(id)).setParameter(2, dono.getId())
                .setParameter(3, conta).setParameter(4, id)
                .setParameter(5, LocalDate.of(2026, 9, 8)).setParameter(6, LEITURA)
                .executeUpdate();
        return UUID.fromString(id);
    }

    private void fatura(User dono, UUID conta, String externalId, OffsetDateTime lidaEm) {
        em.persist(CardBill.builder()
                .user(dono).accountId(conta).externalId(externalId)
                .closingDate(LocalDate.of(2026, 9, 8)).totalAmount(new BigDecimal("310.00"))
                .syncedAt(lidaEm).build());
    }
}
