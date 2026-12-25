package br.com.economize.repository;

import br.com.economize.model.Report;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface ReportRepository extends JpaRepository<Report, UUID> {
    /** Mesma razão do extrato: o Perfil quer o número, não os relatórios. */
    long countByUserId(UUID userId);

    /** Gerar o mesmo período de novo empata a data de início: o mais novo vem antes, e o id nunca empata. */
    @Query("""
            select r from Report r
            where r.user.id = :userId and r.period = :period
            order by r.startDate desc, r.createdAt desc, r.id asc
            """)
    Page<Report> findByUserIdAndPeriodOrderByStartDateDesc(@Param("userId") UUID userId,
                                                           @Param("period") Report.Period period,
                                                           Pageable pageable);

    /** Na mesma ordem da lista por período: sem empate, nenhuma linha se repete ou some entre páginas. */
    @Query("""
            select r from Report r
            where r.user.id = :userId
            order by r.startDate desc, r.createdAt desc, r.id asc
            """)
    Page<Report> findByUserIdOrderByStartDateDesc(@Param("userId") UUID userId, Pageable pageable);

    Optional<Report> findByIdAndUserId(UUID id, UUID userId);
}
