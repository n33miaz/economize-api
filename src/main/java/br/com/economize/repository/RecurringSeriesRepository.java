package br.com.economize.repository;

import br.com.economize.model.RecurringSeries;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface RecurringSeriesRepository extends JpaRepository<RecurringSeries, UUID> {

    /** Na ordem da chave única da série (estabelecimento e fluxo), para as listas não mudarem de lugar. */
    @Query("select s from RecurringSeries s where s.user.id = :userId order by s.merchantKey asc, s.flow asc")
    List<RecurringSeries> findAllByUserId(@Param("userId") UUID userId);

    Optional<RecurringSeries> findByIdAndUserId(UUID id, UUID userId);

    // colisão de agendamento manual: a série é única por (usuário, chave, fluxo)
    Optional<RecurringSeries> findByUserIdAndMerchantKeyAndFlow(UUID userId, String merchantKey,
                                                                RecurringSeries.Flow flow);
}
