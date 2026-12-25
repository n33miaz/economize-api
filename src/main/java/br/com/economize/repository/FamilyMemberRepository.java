package br.com.economize.repository;

import br.com.economize.model.FamilyMember;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface FamilyMemberRepository extends JpaRepository<FamilyMember, UUID> {

    // A porta de entrada de TODA rota de família: o membro do usuário do token.
    // Um usuário tem no máximo um (UNIQUE em user_id), então é Optional e não
    // lista; vazio significa "sem casa", e a rota responde 404.
    //
    // O grafo destas três consultas traz tudo o que a casa lê de um membro. Sem
    // ele cada membro custava três idas a mais ao banco: o nome da pessoa e as
    // duas coleções, que são EAGER e o JPQL busca uma a uma. As coleções saem no
    // mesmo comando (ocultas × contas linhas por membro), e são curtas.
    @EntityGraph(attributePaths = {"group", "user", "hiddenCategoryIds", "sharedAccountIds"})
    Optional<FamilyMember> findByUserId(UUID userId);

    boolean existsByUserId(UUID userId);

    @EntityGraph(attributePaths = {"group", "user", "hiddenCategoryIds", "sharedAccountIds"})
    @Query("select m from FamilyMember m where m.group.id = :groupId order by m.joinedAt asc, m.id asc")
    List<FamilyMember> findAllByGroupIdOrderByJoinedAtAsc(@Param("groupId") UUID groupId);

    // Membro alvo de uma remoção, amarrado à casa de quem pede: id de membro de
    // OUTRA casa não retorna linha e a rota responde 404, sem confirmar que
    // aquele id existe (regra do EC-037).
    @EntityGraph(attributePaths = {"group", "user", "hiddenCategoryIds", "sharedAccountIds"})
    Optional<FamilyMember> findByIdAndGroupId(UUID id, UUID groupId);
}
