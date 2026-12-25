package br.com.economize.repository;

import br.com.economize.model.CardBill;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CardBillRepository extends JpaRepository<CardBill, UUID> {

    /**
     * Da mais recente para a mais antiga — é a ordem em que a tela lê.
     *
     * <p>Fechamento no mesmo dia: a lida por último vem primeiro. A fatura que
     * uma fusão trouxe parou no tempo, e a viva segue sincronizando. Uma
     * sincronização carimba a mesma hora em todas as faturas que grava: aí o id
     * decide, para a ordem não mudar entre duas leituras.
     */
    @Query("select b from CardBill b where b.accountId = :accountId order by b.closingDate desc, "
            + "b.syncedAt desc, b.id desc")
    List<CardBill> findNewestFirstByAccountId(@Param("accountId") UUID accountId);

    /** O par que a re-sincronização usa para ATUALIZAR em vez de duplicar. */
    Optional<CardBill> findByAccountIdAndExternalId(UUID accountId, String externalId);

    /**
     * Leva para {@code targetId} as faturas que ele ainda não tem, na fusão de
     * contas. As outras ficam na origem e somem com ela.
     *
     * <p>"Já tem" é o mesmo id no provedor (o UNIQUE da V42) ou o mesmo mês de
     * fechamento, que é a chave da tela de faturas: uma conexão refeita recebe
     * ids novos, e a cópia velha disputaria o mês com a que segue sincronizando.
     */
    @Modifying
    @Transactional
    @Query("""
            update CardBill b set b.accountId = :targetId
            where b.user.id = :userId and b.accountId = :sourceId
              and not exists (
                  select 1 from CardBill kept
                  where kept.accountId = :targetId
                    and (kept.externalId = b.externalId
                         or (year(kept.closingDate) = year(b.closingDate)
                             and month(kept.closingDate) = month(b.closingDate))))
            """)
    int moveMissingBills(@Param("userId") UUID userId,
                         @Param("sourceId") UUID sourceId,
                         @Param("targetId") UUID targetId);
}
