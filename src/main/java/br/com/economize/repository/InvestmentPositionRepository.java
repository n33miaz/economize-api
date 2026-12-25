package br.com.economize.repository;

import br.com.economize.model.InvestmentPosition;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface InvestmentPositionRepository extends JpaRepository<InvestmentPosition, UUID> {

    /** O mesmo papel pode vir de duas instituições: o id desempata. */
    @Query("select p from InvestmentPosition p where p.user.id = :userId order by p.name asc, p.id asc")
    List<InvestmentPosition> findAllByUserIdOrderByNameAsc(@Param("userId") UUID userId);

    // Dono validado NA CONSULTA, como em todo o catálogo: posição de outro
    // usuário não retorna linha e a rota responde 404 — id alheio não pode nem
    // confirmar que existe (o IDOR do EC-037 nasceu de um findById solto)
    Optional<InvestmentPosition> findByIdAndUserId(UUID id, UUID userId);

    // Alvo do upsert de cada sincronização: (dono, origem, id no provedor) —
    // o mesmo triplo do índice único parcial da V24
    Optional<InvestmentPosition> findByUserIdAndSourceAndProviderPositionId(
            UUID userId, InvestmentPosition.Source source, String providerPositionId);

    long countByUserIdAndSource(UUID userId, InvestmentPosition.Source source);
}
