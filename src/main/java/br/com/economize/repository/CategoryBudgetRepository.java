package br.com.economize.repository;

import br.com.economize.model.CategoryBudget;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CategoryBudgetRepository extends JpaRepository<CategoryBudget, UUID> {

    /** Na ordem da categoria, que é única por pessoa: tetos empatados na tela não trocam de lugar. */
    @Query("select b from CategoryBudget b where b.user.id = :userId order by b.categoryId asc")
    List<CategoryBudget> findAllByUserId(@Param("userId") UUID userId);

    /**
     * O dono é FILTRO da consulta, não checagem posterior: teto de outro
     * usuário responde igual a teto inexistente, para não servir de oráculo.
     */
    Optional<CategoryBudget> findByUserIdAndCategoryId(UUID userId, UUID categoryId);

    /** Um DELETE só: tirar o mesmo teto duas vezes ao mesmo tempo termina nas duas. */
    @Modifying
    @Query("delete from CategoryBudget b where b.user.id = :userId and b.categoryId = :categoryId")
    void deleteByUserIdAndCategoryId(@Param("userId") UUID userId, @Param("categoryId") UUID categoryId);
}
