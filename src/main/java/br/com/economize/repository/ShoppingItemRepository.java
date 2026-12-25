package br.com.economize.repository;

import br.com.economize.model.ShoppingItem;
import br.com.economize.model.ShoppingTrip;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Os itens do carrinho (V39).
 *
 * <p>Os itens de uma viagem saem sempre inteiros, lápides inclusive: a fusão
 * precisa das lápides para não ressuscitar o que outro aparelho apagou, e a
 * resposta as devolve para o aparelho que ainda não soube da remoção.
 */
@Repository
public interface ShoppingItemRepository extends JpaRepository<ShoppingItem, UUID> {

    /** O aparelho manda vários itens de uma vez: os do mesmo instante desempatam pelo id. */
    @Query("select i from ShoppingItem i where i.tripId = :tripId order by i.createdAt asc, i.id asc")
    List<ShoppingItem> findAllByTripIdOrderByCreatedAtAsc(@Param("tripId") UUID tripId);

    /** Os itens de VÁRIAS viagens numa ida só — a listagem monta o mapa por viagem em memória. */
    @Query("select i from ShoppingItem i where i.tripId in :tripIds order by i.createdAt asc, i.id asc")
    List<ShoppingItem> findAllByTripIdInOrderByCreatedAtAsc(@Param("tripIds") Collection<UUID> tripIds);

    /**
     * A soma do corredor de cada viagem, feita no banco: quantidade × preço dos
     * itens pegos, com preço e sem lápide — a mesma regra de
     * {@link ShoppingItem#countsTowardsTotal()}. Cada linha é
     * {@code [tripId (UUID), soma (BigDecimal, sem arredondar)]}; viagem sem
     * item que conte não aparece.
     *
     * <p>Nunca chame com a lista vazia: {@code in ()} não é SQL válido.
     */
    @Query("""
            select i.tripId, sum(i.quantity * i.unitPrice) from ShoppingItem i
            where i.tripId in :tripIds
              and i.checked = true
              and i.deleted = false
              and i.unitPrice is not null
            group by i.tripId
            """)
    List<Object[]> sumByTrip(@Param("tripIds") Collection<UUID> tripIds);

    /**
     * O histórico de preços de um produto: as últimas vezes em que alguém da
     * casa (ou a própria pessoa) anotou um preço para este nome normalizado.
     *
     * <p>Lápide fica de fora, item sem preço fica de fora; item que a pessoa
     * viu e NÃO levou ({@code checked = false}) ENTRA — o preço foi observado,
     * e é isso que o histórico guarda. {@code allStores = true} ignora o
     * filtro de loja; com {@code false}, compara o nome da loja já em
     * minúsculas, que é como o serviço o entrega.
     */
    @Query("""
            select i as item, t as trip
            from ShoppingItem i
            join ShoppingTrip t on t.id = i.tripId
            where (t.userId = :userId or t.familyGroupId = :groupId)
              and i.normalizedName = :normalizedName
              and i.unitPrice is not null
              and i.deleted = false
              and (:allStores = true or lower(t.storeName) = :store)
            order by t.startedAt desc, i.updatedAt desc, i.id asc
            """)
    List<PriceObservation> findPriceHistory(@Param("userId") UUID userId,
                                            @Param("groupId") UUID groupId,
                                            @Param("normalizedName") String normalizedName,
                                            @Param("allStores") boolean allStores,
                                            @Param("store") String store,
                                            Pageable pageable);

    /** Um preço observado: o item e a viagem em que ele foi anotado. */
    interface PriceObservation {
        ShoppingItem getItem();

        ShoppingTrip getTrip();
    }
}
