package br.com.economize.repository;

import br.com.economize.model.PurchasePreference;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Repository
public interface PurchasePreferenceRepository extends JpaRepository<PurchasePreference, UUID> {
    // a PK É o usuário: findById basta e não existe consulta por dono separada

    /**
     * Troca o cartão da preferência na fusão de contas. Sem isto o banco recusa
     * a fusão de quem paga no cartão: a FK limpa a coluna e o CHECK da V38 não
     * aceita CARD sem cartão.
     */
    @Modifying
    @Transactional
    @Query("update PurchasePreference p set p.cardAccountId = :targetId "
            + "where p.userId = :userId and p.cardAccountId = :sourceId")
    int moveCard(@Param("userId") UUID userId,
                 @Param("sourceId") UUID sourceId,
                 @Param("targetId") UUID targetId);
}
