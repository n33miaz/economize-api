package br.com.economize.repository;

import br.com.economize.model.ConnectorAccount;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ConnectorAccountRepository extends JpaRepository<ConnectorAccount, UUID> {

    /** Duas contas podem ter o mesmo nome: o id desempata. */
    @Query("select a from ConnectorAccount a where a.user.id = :userId order by a.name asc, a.id asc")
    List<ConnectorAccount> findAllByUserIdOrderByNameAsc(@Param("userId") UUID userId);

    // Dono validado NA CONSULTA, como em pluggy_items: conta de outro usuário
    // não retorna linha e a rota responde 404 — id alheio não pode nem confirmar
    // que existe (o IDOR do EC-037 nasceu de um findById solto)
    Optional<ConnectorAccount> findByIdAndUserId(UUID id, UUID userId);

    // Alvo do upsert de cada sincronização
    Optional<ConnectorAccount> findByUserIdAndProviderAccountId(UUID userId, String providerAccountId);

    // Origens ÓRFÃS do usuário: a conexão que as trouxe foi desvinculada e nada
    // novo entra por elas. São as únicas candidatas a serem readotadas quando o
    // usuário revincula a mesma instituição e o provedor devolve ids de conta
    // novos (ver ConnectorAccountService.register). A tabela tem unidades de
    // linhas por usuário, então a varredura é barata.
    List<ConnectorAccount> findAllByUserIdAndPluggyItemIdIsNull(UUID userId);

    /**
     * Solta as contas de uma conexão desvinculada. A coluna também é
     * {@code ON DELETE SET NULL} no schema (V16), mas o efeito é declarado aqui
     * para não depender do DDL: o H2 dos testes monta o schema pelo mapeamento
     * JPA, que não carrega a regra do FK, e uma correção que só existe em
     * produção é uma correção que ninguém testa.
     */
    @Modifying
    @Transactional
    @Query("update ConnectorAccount a set a.pluggyItemId = null "
            + "where a.user.id = :userId and a.pluggyItemId = :pluggyItemId")
    int detachFromItem(@Param("userId") UUID userId, @Param("pluggyItemId") UUID pluggyItemId);

    /**
     * Trava a linha do usuário até o fim da transação ({@code for no key update}
     * no Postgres). Quem grava {@code creditLimitSharedWith} trava ANTES de ler
     * os ponteiros: a regra de um degrau só olha para várias contas, e a trava da
     * conta gravada não faria um pedido sobre outra conta esperar.
     *
     * @return vazio se o usuário foi excluído enquanto se esperava
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u.id from User u where u.id = :userId")
    Optional<UUID> lockOwner(@Param("userId") UUID userId);

    /**
     * Quem dividia o limite de {@code sourceId} passa a dividir o de
     * {@code targetId}, na fusão de contas.
     */
    @Modifying
    @Transactional
    @Query("update ConnectorAccount a set a.creditLimitSharedWith = :targetId "
            + "where a.user.id = :userId and a.creditLimitSharedWith = :sourceId")
    int moveSharedLimit(@Param("userId") UUID userId,
                        @Param("sourceId") UUID sourceId,
                        @Param("targetId") UUID targetId);
}
