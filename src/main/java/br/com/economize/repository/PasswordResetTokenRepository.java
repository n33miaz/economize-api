package br.com.economize.repository;

import br.com.economize.model.PasswordResetToken;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface PasswordResetTokenRepository extends JpaRepository<PasswordResetToken, UUID> {

    Optional<PasswordResetToken> findByTokenHash(String tokenHash);

    void deleteByUserIdAndUsedAtIsNull(UUID userId);

    // Um DELETE só, sem carregar as linhas: duas purgas ao mesmo tempo terminam
    // as duas, e a que chega depois apenas não encontra mais o que apagar
    @Modifying
    @Query("delete from PasswordResetToken t where t.expiresAt < :cutoff")
    void deleteByExpiresAtBefore(@Param("cutoff") OffsetDateTime cutoff);
}
