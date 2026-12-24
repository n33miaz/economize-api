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

    // Um DELETE só, sem carregar as linhas, aqui e na purga: dois pedidos ao
    // mesmo tempo terminam os dois, e o que chega depois apenas não encontra
    // mais o que apagar
    @Modifying
    @Query("delete from PasswordResetToken t where t.user.id = :userId and t.usedAt is null")
    void deleteByUserIdAndUsedAtIsNull(@Param("userId") UUID userId);

    @Modifying
    @Query("delete from PasswordResetToken t where t.expiresAt < :cutoff")
    void deleteByExpiresAtBefore(@Param("cutoff") OffsetDateTime cutoff);
}
