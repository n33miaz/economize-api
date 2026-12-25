package br.com.economize.repository;

import br.com.economize.model.InvoiceReserve;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface InvoiceReserveRepository extends JpaRepository<InvoiceReserve, UUID> {

    // A tela de faturas pede um cartão de cada vez e precisa de todos os ciclos
    // dele numa consulta só — a fatura é montada em memória e cada uma procura
    // a sua reserva na lista
    List<InvoiceReserve> findAllByUserIdAndCardAccountId(UUID userId, UUID cardAccountId);

    // A chave natural (cartão, ciclo) é a do UNIQUE: é por ela que o PUT vira
    // upsert e o DELETE encontra o que remover, sempre com o dono na cláusula
    Optional<InvoiceReserve> findByUserIdAndCardAccountIdAndReference(UUID userId, UUID cardAccountId, String reference);

    /**
     * Troca o lugar onde o dinheiro está guardado, na fusão de contas. Vale para
     * a reserva de QUALQUER cartão do dono, e não só do que está sumindo.
     */
    @Modifying
    @Transactional
    @Query("update InvoiceReserve r set r.heldInAccount.id = :targetId "
            + "where r.user.id = :userId and r.heldInAccount.id = :sourceId")
    int moveHeldInAccount(@Param("userId") UUID userId,
                          @Param("sourceId") UUID sourceId,
                          @Param("targetId") UUID targetId);
}
