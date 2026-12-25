package br.com.economize.repository;

import br.com.economize.model.TrustedDevice;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TrustedDeviceRepository extends JpaRepository<TrustedDevice, UUID> {

    /**
     * O aparelho por trás do segredo apresentado. A busca é pelo HASH, que é
     * único: o segredo em si nunca é guardado nem consultado.
     */
    Optional<TrustedDevice> findByTokenHash(String tokenHash);

    List<TrustedDevice> findAllByUserIdOrderByLastUsedAtDesc(UUID userId);

    /**
     * O último uso, num UPDATE só: o aparelho pode ter sido esquecido, ou purgado,
     * depois de lido.
     *
     * @return 1 se o aparelho ainda vale; 0 se saiu ou venceu
     */
    @Modifying
    @Transactional
    @Query("update TrustedDevice d set d.lastUsedAt = :now, d.lastIpHash = :ipHash "
            + "where d.id = :id and d.expiresAt >= :now")
    int markUsed(@Param("id") UUID id, @Param("ipHash") String ipHash, @Param("now") OffsetDateTime now);

    /**
     * Dono como filtro: aparelho de outra pessoa responde igual a inexistente.
     *
     * @return 1 se o aparelho saiu agora; 0 se não havia o que apagar
     */
    @Modifying
    @Query("delete from TrustedDevice d where d.id = :id and d.user.id = :userId")
    int deleteByIdAndUserId(@Param("id") UUID id, @Param("userId") UUID userId);

    /** Um DELETE só: a purga de outra conta pode tirar uma destas linhas no meio. */
    @Modifying
    @Query("delete from TrustedDevice d where d.user.id = :userId")
    void deleteAllByUserId(@Param("userId") UUID userId);

    /**
     * A conta antes dos aparelhos dela, a mesma ordem da exclusão da conta: trava
     * a linha de {@code users} até o fim da transação ({@code for no key update}
     * no Postgres, mais forte que a trava que o INSERT pede pela FK).
     *
     * @return vazio se a conta foi excluída enquanto se esperava
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u.id from User u where u.id = :userId")
    Optional<UUID> lockOwner(@Param("userId") UUID userId);
}
