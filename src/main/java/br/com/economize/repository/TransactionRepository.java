package br.com.economize.repository;

import br.com.economize.model.Transaction;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface TransactionRepository extends JpaRepository<Transaction, UUID> {
    /** Mesma razão do extrato: o Perfil quer o número, não os lançamentos. */
    long countByUserId(UUID userId);

    /** Operações do mesmo instante desempatam pelo id. */
    @Query("select t from Transaction t where t.user.id = :userId order by t.transactionDate desc, t.id asc")
    List<Transaction> findAllByUserIdOrderByTransactionDateDesc(@Param("userId") UUID userId);

    // Dono validado NA CONSULTA, como no resto do catálogo: operação de outro
    // usuário não retorna linha e a rota responde 404. Antes daqui o serviço
    // buscava por id e comparava o e-mail depois, respondendo 403 — o que
    // confirma a existência do recurso alheio para quem tem qualquer token
    Optional<Transaction> findByIdAndUserId(UUID id, UUID userId);
}