package br.com.economize.repository;

import br.com.economize.model.PasswordResetToken;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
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

    // O uso do token, atômico, como o aceite do convite (FamilyInviteRepository):
    // outro pedido pode tê-lo usado, trocado ou purgado depois da leitura. Zero
    // linhas = o token não vale mais. O flush grava antes a senha nova: a conta
    // é travada primeiro e o token depois, a mesma ordem da exclusão da conta
    @Modifying(flushAutomatically = true)
    @Query("update PasswordResetToken t set t.usedAt = :now "
            + "where t.id = :id and t.usedAt is null and t.expiresAt > :now")
    int claim(@Param("id") UUID id, @Param("now") OffsetDateTime now);

    // A conta antes dos tokens dela, a mesma ordem da exclusão da conta: trava a
    // linha de users até o fim da transação. É o "for no key update" do Postgres,
    // mais forte que a trava que o INSERT do token pede pela FK, e não segura as
    // outras escritas que só referenciam a conta. Vazio = a conta foi excluída
    // enquanto se esperava
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u.id from User u where u.id = :userId")
    Optional<UUID> lockOwner(@Param("userId") UUID userId);

    // Um DELETE só, sem carregar as linhas: dois pedidos ao mesmo tempo terminam
    // os dois, e o que chega depois apenas não encontra mais o que apagar. Vem
    // depois de lockOwner. A purga dos vencidos de todos é do ExpiredRowsPurge
    @Modifying
    @Query("delete from PasswordResetToken t where t.user.id = :userId and t.usedAt is null")
    void deleteByUserIdAndUsedAtIsNull(@Param("userId") UUID userId);
}
