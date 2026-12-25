package br.com.economize.repository;

import br.com.economize.model.FamilyGroup;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface FamilyGroupRepository extends JpaRepository<FamilyGroup, UUID> {
    // A casa é sempre alcançada pelo MEMBRO do usuário autenticado
    // (FamilyMemberRepository.findByUserId), nunca por id vindo da URL — não
    // existe rota que receba id de grupo.

    /**
     * Trava a linha da casa até o fim da transação: trocar o convite, desfazer a
     * casa e excluir a conta do dono são um de cada vez. Quem usa trava a casa
     * ANTES de mexer nos convites dela. No Postgres sai {@code for no key update},
     * que não segura quem está entrando: a entrada marca o convite e só depois
     * referencia a casa. Vazio = a casa foi desfeita enquanto se esperava.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select g from FamilyGroup g where g.id = :id")
    Optional<FamilyGroup> lockById(@Param("id") UUID id);
}
