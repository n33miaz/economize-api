package br.com.economize.repository;

import br.com.economize.model.ShoppingItem;
import br.com.economize.model.ShoppingTrip;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** A soma do corredor feita no banco, contra banco. */
@DataJpaTest
@DisplayName("ShoppingItemRepository contra banco")
class ShoppingItemRepositoryTest {

    private static final OffsetDateTime INSTANTE = OffsetDateTime.of(2026, 7, 10, 12, 0, 0, 0, ZoneOffset.UTC);

    @Autowired
    private ShoppingItemRepository repository;

    @Autowired
    private TestEntityManager em;

    @Test
    @DisplayName("Soma por compra: só item pego, com preço e sem lápide, e só das compras pedidas")
    void somaPorCompra() {
        UUID dono = UUID.randomUUID();
        UUID minha = compra(dono, "minha");
        UUID outraMinha = compra(dono, "outra");
        UUID semNadaPego = compra(dono, "vazia");
        // de outra conta: não foi pedida, não pode aparecer nem somar
        UUID alheia = compra(UUID.randomUUID(), "alheia");
        item(minha, "0.755", "12.3456", true, false);
        item(minha, "3.000", "5.9900", true, false);
        item(minha, "1.000", "99.0000", false, false);
        item(minha, "1.000", "88.0000", true, true);
        item(minha, "2.000", null, true, false);
        item(outraMinha, "2.000", "4.5000", true, false);
        item(semNadaPego, "1.000", "7.0000", false, false);
        item(alheia, "1.000", "500.0000", true, false);
        em.flush();

        Map<Object, BigDecimal> somas = new HashMap<>();
        repository.sumByTrip(List.of(minha, outraMinha, semNadaPego))
                .forEach(linha -> somas.put(linha[0], (BigDecimal) linha[1]));

        assertThat(somas).containsOnlyKeys(minha, outraMinha);
        // 0,755 × 12,3456 = 9,320928, sem arredondar no banco, mais 17,97
        assertThat(somas.get(minha)).isEqualByComparingTo("27.290928");
        assertThat(somas.get(outraMinha)).isEqualByComparingTo("9.00");
    }

    private UUID compra(UUID dono, String clientId) {
        return em.persist(ShoppingTrip.builder().userId(dono).clientId(clientId)
                .status(ShoppingTrip.Status.CLOSED).startedAt(INSTANTE).closedAt(INSTANTE).build()).getId();
    }

    private void item(UUID compra, String quantidade, String preco, boolean pego, boolean removido) {
        em.persist(ShoppingItem.builder().tripId(compra).clientId(UUID.randomUUID().toString()).name("Item")
                .normalizedName("item").quantity(new BigDecimal(quantidade))
                .unitPrice(preco == null ? null : new BigDecimal(preco)).checked(pego).deleted(removido)
                .addedBy(UUID.randomUUID()).clientUpdatedAt(INSTANTE).build());
    }
}
