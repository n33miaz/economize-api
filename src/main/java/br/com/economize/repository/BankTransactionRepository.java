package br.com.economize.repository;

import br.com.economize.model.BankTransaction;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface BankTransactionRepository extends JpaRepository<BankTransaction, UUID> {
    /**
     * Quantas linhas de extrato o usuário tem. O contador do Perfil vinha do
     * tamanho da lista inteira (100 KB por abertura para desenhar um número).
     */
    long countByUserId(UUID userId);

    // Toda listagem do extrato desempata pelo id: o arquivo importado traz várias
    // linhas no mesmo instante, e sem segunda chave o banco as devolve na ordem
    // que quiser — a lista mudaria de lugar entre duas aberturas.
    @Query("""
            select t from BankTransaction t
            where t.user.id = :userId
            order by t.date desc, t.id asc
            """)
    List<BankTransaction> findAllByUserIdOrderByDateDesc(@Param("userId") UUID userId);

    boolean existsByUserIdAndTransactionId(UUID userId, String transactionId);

    @Query("""
            select t from BankTransaction t
            where t.user.id = :userId and t.date >= :start and t.date < :end
            order by t.date desc, t.id asc
            """)
    List<BankTransaction> findAllByUserIdAndDateGreaterThanEqualAndDateLessThanOrderByDateDesc(
            @Param("userId") UUID userId, @Param("start") OffsetDateTime start, @Param("end") OffsetDateTime end);

    @Query("""
            select t from BankTransaction t
            where t.user.id = :userId and t.uploadId = :uploadId
            order by t.date desc, t.id asc
            """)
    List<BankTransaction> findAllByUserIdAndUploadIdOrderByDateDesc(@Param("userId") UUID userId,
                                                                    @Param("uploadId") UUID uploadId);

    @Query("""
            select t from BankTransaction t
            where t.user.id = :userId and t.uploadId in :uploadIds
            order by t.date desc, t.id asc
            """)
    List<BankTransaction> findAllByUserIdAndUploadIdInOrderByDateDesc(@Param("userId") UUID userId,
                                                                      @Param("uploadIds") Collection<UUID> uploadIds);

    long countByUserIdAndUploadIdInAndReviewStatusIn(UUID userId, Collection<UUID> uploadIds,
                                                      Collection<BankTransaction.ReviewStatus> reviewStatuses);

    // EC-113: os lançamentos de UMA conta dentro de uma janela — a consulta que
    // monta a fatura do cartão. É o único leitor do índice
    // (account_id, date) criado na V16; o user_id continua na cláusula por
    // segurança (dono é filtro, nunca checagem posterior), não por desempenho.
    @Query("""
            select t from BankTransaction t
            where t.user.id = :userId and t.accountId = :accountId
              and t.date >= :start and t.date < :end
            order by t.date desc, t.id asc
            """)
    List<BankTransaction> findAllByUserIdAndAccountIdAndDateGreaterThanEqualAndDateLessThanOrderByDateDesc(
            @Param("userId") UUID userId, @Param("accountId") UUID accountId,
            @Param("start") OffsetDateTime start, @Param("end") OffsetDateTime end);

    // EC-113: carimba a origem em linhas que JÁ estavam gravadas. A dimensão de
    // conta nasceu depois do histórico, e a dedupe por id externo descarta a
    // linha nova que a traria — sem isto, "pular duplicata" viraria "o extrato
    // já sincronizado nunca terá origem" e a fatura só abriria daqui a meses.
    // Só carimba quem ainda não tem origem: decisão anterior nunca é sobrescrita.
    @Modifying
    @Transactional
    @Query("update BankTransaction t set t.accountId = :accountId "
            + "where t.user.id = :userId and t.id in :ids and t.accountId is null")
    int assignAccount(@Param("userId") UUID userId,
                      @Param("accountId") UUID accountId,
                      @Param("ids") Collection<UUID> ids);

    /**
     * Muda a origem de TODAS as linhas de uma conta para outra — a fusão de
     * origens duplicadas.
     *
     * <p>Diferente do {@link #assignAccount} logo acima, este SOBRESCREVE: o
     * ponto é justamente tirar as linhas de uma origem que vai deixar de
     * existir. A conta de destino é validada no serviço; aqui a única guarda é
     * o dono, para uma requisição não mexer no extrato de outra pessoa.
     *
     * <p>Existe porque a chave estrangeira de `bank_transactions.account_id` é
     * {@code ON DELETE SET NULL}: apagar a origem sem mudar as linhas antes
     * transformaria 1.632 lançamentos em lançamentos sem origem, que é pior do
     * que a duplicata que a fusão vem resolver.
     */
    @Modifying
    @Transactional
    @Query("update BankTransaction t set t.accountId = :targetId "
            + "where t.user.id = :userId and t.accountId = :sourceId")
    int moveAccount(@Param("userId") UUID userId,
                    @Param("sourceId") UUID sourceId,
                    @Param("targetId") UUID targetId);

    /** Quantos lançamentos moram nesta origem. Alimenta a sugestão de fusão. */
    long countByUserIdAndAccountId(UUID userId, UUID accountId);

    /**
     * Carimba a origem em TODAS as linhas de um upload que ainda não a tenham.
     *
     * <p>Existe para o histórico importado ANTES de a conta ser criada: sem
     * isto, a única saída seria apagar os lançamentos e reimportar o arquivo —
     * e a reimportação é idempotente por hash, então nem isso funcionaria.
     * Continua valendo a regra do carimbo por id: decisão de origem já tomada
     * nunca é sobrescrita.
     */
    @Modifying
    @Transactional
    @Query("update BankTransaction t set t.accountId = :accountId "
            + "where t.user.id = :userId and t.uploadId = :uploadId and t.accountId is null")
    int assignAccountToUpload(@Param("userId") UUID userId,
                              @Param("accountId") UUID accountId,
                              @Param("uploadId") UUID uploadId);

    @Query("""
            select t from BankTransaction t
            where t.user.id = :userId and t.reviewStatus in :statuses
            order by t.date desc, t.id asc
            """)
    List<BankTransaction> findAllByUserIdAndReviewStatusInOrderByDateDesc(
            @Param("userId") UUID userId, @Param("statuses") Collection<BankTransaction.ReviewStatus> statuses);

    List<BankTransaction> findAllByUserIdAndIdIn(UUID userId, Collection<UUID> ids);

    // Leitura de uma transação SEMPRE amarrada ao dono do token: id de outro
    // usuário não retorna linha nenhuma, e a rota responde 404 em vez de expor
    // o recurso alheio (o IDOR do EC-037 nasceu de um findById solto)
    Optional<BankTransaction> findByIdAndUserId(UUID id, UUID userId);

    long countByUserIdAndReviewStatusIn(UUID userId, Collection<BankTransaction.ReviewStatus> statuses);

    boolean existsByUserIdAndCategoryId(UUID userId, UUID categoryId);

    // Agregação da análise mensal: soma por categoria e tipo dentro da janela.
    // JPQL puro para funcionar igual no Postgres e no H2 dos testes.
    // Perna de movimentação entre contas do titular fica FORA (EC-106): pagar a
    // fatura não é despesa (a despesa foi a compra) nem o crédito que entra no
    // cartão é receita. Sem esse filtro, conectar cartão + conta corrente
    // dobrava "Despesas do mês" e inventava uma receita do tamanho da fatura.
    //
    // O total é o LÍQUIDO de cada linha (valor + o que dela voltou, V40) com o
    // mesmo piso de BankTransaction.getNetAmount(): o líquido nunca troca de
    // sinal. Compra de 100 com 120 abatidos (dado de antes do teto na
    // varredura) vale zero, e não +20 abatendo as outras compras da categoria.
    // O piso é por LINHA, dentro do sum — em volta da soma ele não seguraria
    // nada. As duas consultas de soma abaixo repetem o mesmo case.
    @Query("""
            select t.categoryId as categoryId, t.type as type,
                   sum(case when t.amount < 0 and t.amount + t.refundedAmount > 0 then 0
                            when t.amount > 0 and t.amount + t.refundedAmount < 0 then 0
                            else t.amount + t.refundedAmount end) as total,
                   count(t) as txCount
            from BankTransaction t
            where t.user.id = :userId and t.date >= :start and t.date < :end
              and t.internalTransfer = false
              and t.refunded = false
              and t.ignored = false
            group by t.categoryId, t.type
            """)
    List<CategoryTotal> sumByCategory(@Param("userId") UUID userId,
                                      @Param("start") OffsetDateTime start,
                                      @Param("end") OffsetDateTime end);

    /**
     * O que se gastou por categoria na janela, para o teto (EC-204). A mesma
     * regra de {@code getNetAmount()} e {@code countsInTotals()} das somas
     * acima, mas só de DÉBITO pelo sinal e só do que tem categoria. Cada linha é
     * {@code [categoryId (UUID), soma negativa ou zero (BigDecimal)]}.
     */
    @Query("""
            select t.categoryId,
                   sum(case when t.amount + t.refundedAmount > 0 then 0
                            else t.amount + t.refundedAmount end)
            from BankTransaction t
            where t.user.id = :userId and t.date >= :start and t.date < :end
              and t.amount < 0
              and t.categoryId is not null
              and t.internalTransfer = false
              and t.refunded = false
              and t.ignored = false
            group by t.categoryId
            """)
    List<Object[]> sumSpentByCategory(@Param("userId") UUID userId,
                                      @Param("start") OffsetDateTime start,
                                      @Param("end") OffsetDateTime end);

    /**
     * Todas as despesas que contam nas somas, da mais recente para a mais
     * antiga. É o histórico que as parcelas e as dívidas precisam: entrada,
     * perna interna, estorno e linha descartada ficam no banco.
     */
    @Query("""
            select t from BankTransaction t
            where t.user.id = :userId
              and t.amount < 0
              and t.internalTransfer = false
              and t.refunded = false
              and t.ignored = false
            order by t.date desc, t.id asc
            """)
    List<BankTransaction> findCountedExpenses(@Param("userId") UUID userId);

    /**
     * As despesas que contam nas somas, dentro da janela e de {@code floor} para
     * cima. {@code floor} é positivo; o valor comparado é o bruto da linha.
     */
    @Query("""
            select t from BankTransaction t
            where t.user.id = :userId and t.date >= :start and t.date < :end
              and t.amount < 0 and abs(t.amount) >= :floor
              and t.internalTransfer = false
              and t.refunded = false
              and t.ignored = false
            order by t.date desc, t.id asc
            """)
    List<BankTransaction> findCountedExpensesFrom(@Param("userId") UUID userId,
                                                  @Param("start") OffsetDateTime start,
                                                  @Param("end") OffsetDateTime end,
                                                  @Param("floor") BigDecimal floor);

    /** As colunas do extrato que dizem se a linha é investimento, e mais nenhuma. */
    interface StatementLine {
        UUID getId();

        OffsetDateTime getDate();

        String getType();

        BigDecimal getAmount();

        String getDescription();

        String getDisplayAlias();

        String getCategory();

        UUID getCategoryId();

        UUID getAccountId();

        /** O valor que entra nas somas: o mesmo de {@link BankTransaction#getNetAmount()}. */
        BigDecimal getNetAmount();
    }

    /**
     * O extrato da janela só com as linhas que contam nas somas
     * ({@code countsInTotals()}) e só com as colunas de {@link StatementLine}.
     */
    @Query("""
            select t.id as id, t.date as date, t.type as type, t.amount as amount,
                   t.description as description, t.displayAlias as displayAlias,
                   t.category as category, t.categoryId as categoryId, t.accountId as accountId,
                   case when t.amount < 0 and t.amount + t.refundedAmount > 0 then 0
                        when t.amount > 0 and t.amount + t.refundedAmount < 0 then 0
                        else t.amount + t.refundedAmount end as netAmount
            from BankTransaction t
            where t.user.id = :userId and t.date >= :start and t.date < :end
              and t.internalTransfer = false
              and t.refunded = false
              and t.ignored = false
            order by t.date desc, t.id asc
            """)
    List<StatementLine> findStatementLines(@Param("userId") UUID userId,
                                           @Param("start") OffsetDateTime start,
                                           @Param("end") OffsetDateTime end);

    // ------------------------------------------------------------------
    // EC-149: a VISÃO DA CASA. As duas consultas abaixo são a soma e a listagem
    // de um membro com os parâmetros DELE (categorias ocultas, contas
    // compartilhadas, "extrato importado") aplicados AQUI, na cláusula — e não
    // em memória, depois de ler tudo. É a privacidade por construção da §7: o
    // que o membro escolheu não mostrar nunca sai do banco, então nenhum passo
    // posterior (soma, ordenação, serialização) tem como deixá-lo escapar.
    //
    // Regras da cláusula, iguais nas duas consultas:
    //  - perna interna fora, como na pessoal (EC-106);
    //  - categoria oculta sai; linha SEM categoria NÃO é oculta (só as listadas
    //    são) — daí o "is null or not in";
    //  - lista de contas vazia = todas (allAccounts); preenchida = só as
    //    listadas; a linha SEM conta (upload manual) entra apenas se
    //    includeUnassigned, em qualquer dos dois casos.
    //
    // O `in :lista` com coleção VAZIA é o problema: renderiza "in ()", que não
    // é SQL válido. Por isso a entrada pública são os métodos default
    // (sumByCategoryShared / findSharedInWindow), que trocam a coleção vazia
    // por um sentinela — um UUID nulo (0000...) que nenhuma linha carrega, e
    // portanto não muda o resultado: "not in (sentinela)" é verdade para todas
    // e "in (sentinela)" só é consultado quando allAccounts é falso.
    // ------------------------------------------------------------------

    UUID NO_MATCH_SENTINEL = new UUID(0L, 0L);

    @Query("""
            select t.categoryId as categoryId, t.type as type,
                   sum(case when t.amount < 0 and t.amount + t.refundedAmount > 0 then 0
                            when t.amount > 0 and t.amount + t.refundedAmount < 0 then 0
                            else t.amount + t.refundedAmount end) as total,
                   count(t) as txCount
            from BankTransaction t
            where t.user.id = :userId and t.date >= :start and t.date < :end
              and t.internalTransfer = false
              and t.refunded = false
              and t.ignored = false
              and t.familyTransfer = false
              and (t.categoryId is null or t.categoryId not in :hiddenCategoryIds)
              and ((t.accountId is null and :includeUnassigned = true)
                   or (t.accountId is not null
                       and (:allAccounts = true or t.accountId in :sharedAccountIds)))
            group by t.categoryId, t.type
            """)
    List<CategoryTotal> sumByCategoryFiltered(@Param("userId") UUID userId,
                                              @Param("start") OffsetDateTime start,
                                              @Param("end") OffsetDateTime end,
                                              @Param("hiddenCategoryIds") Collection<UUID> hiddenCategoryIds,
                                              @Param("allAccounts") boolean allAccounts,
                                              @Param("sharedAccountIds") Collection<UUID> sharedAccountIds,
                                              @Param("includeUnassigned") boolean includeUnassigned);

    @Query("""
            select t from BankTransaction t
            where t.user.id = :userId and t.date >= :start and t.date < :end
              and t.internalTransfer = false
              and t.refunded = false
              and t.ignored = false
              and t.familyTransfer = false
              and (t.categoryId is null or t.categoryId not in :hiddenCategoryIds)
              and ((t.accountId is null and :includeUnassigned = true)
                   or (t.accountId is not null
                       and (:allAccounts = true or t.accountId in :sharedAccountIds)))
            order by t.date desc, t.id asc
            """)
    List<BankTransaction> findSharedFiltered(@Param("userId") UUID userId,
                                             @Param("start") OffsetDateTime start,
                                             @Param("end") OffsetDateTime end,
                                             @Param("hiddenCategoryIds") Collection<UUID> hiddenCategoryIds,
                                             @Param("allAccounts") boolean allAccounts,
                                             @Param("sharedAccountIds") Collection<UUID> sharedAccountIds,
                                             @Param("includeUnassigned") boolean includeUnassigned);

    /**
     * Soma por categoria do que UM membro mostra à casa na janela. Coleções
     * vazias têm o significado natural: nenhuma categoria oculta, todas as
     * contas.
     */
    default List<CategoryTotal> sumByCategoryShared(UUID userId, OffsetDateTime start, OffsetDateTime end,
                                                    Collection<UUID> hiddenCategoryIds,
                                                    Collection<UUID> sharedAccountIds,
                                                    boolean includeUnassigned) {
        return sumByCategoryFiltered(userId, start, end,
                orSentinel(hiddenCategoryIds),
                sharedAccountIds.isEmpty(), orSentinel(sharedAccountIds),
                includeUnassigned);
    }

    /** As linhas que UM membro mostra à casa na janela, mais recente primeiro. */
    default List<BankTransaction> findSharedInWindow(UUID userId, OffsetDateTime start, OffsetDateTime end,
                                                     Collection<UUID> hiddenCategoryIds,
                                                     Collection<UUID> sharedAccountIds,
                                                     boolean includeUnassigned) {
        return findSharedFiltered(userId, start, end,
                orSentinel(hiddenCategoryIds),
                sharedAccountIds.isEmpty(), orSentinel(sharedAccountIds),
                includeUnassigned);
    }

    private static Collection<UUID> orSentinel(Collection<UUID> ids) {
        return ids.isEmpty() ? List.of(NO_MATCH_SENTINEL) : ids;
    }

    // Janela total de dados do usuário — o seletor de meses é derivado disso
    @Query("select min(t.date), max(t.date) from BankTransaction t where t.user.id = :userId")
    List<Object[]> findDateBounds(@Param("userId") UUID userId);

    // EC-106: candidatos à remarcação retroativa de perna interna. O cartão
    // costuma ser conectado DEPOIS da conta corrente, e nesse dia o pagamento de
    // fatura já está gravado como despesa comum; quando a contrapartida enfim
    // aparece, é preciso achar aquele débito antigo para corrigi-lo. O valor
    // exato (com sinal) e a janela estreita fazem a triagem barata; a âncora
    // "fatura" e o pareamento 1:1 são decididos em memória, no serviço.
    @Query("""
            select t from BankTransaction t
            where t.user.id = :userId
              and t.amount = :amount
              and t.internalTransfer = false
              and t.internalDecidedAt is null
              and t.refunded = false
              and t.ignored = false
              and t.date >= :start and t.date < :end
            order by t.date asc, t.id asc
            """)
    List<BankTransaction> findUnmarkedByAmountInWindow(@Param("userId") UUID userId,
                                                       @Param("amount") java.math.BigDecimal amount,
                                                       @Param("start") OffsetDateTime start,
                                                       @Param("end") OffsetDateTime end);

    // Marca em bloco, por id: a linha corrigida foi lida fora de transação (o
    // pipeline de importação roda no boundedElastic, sem sessão aberta), então
    // um UPDATE direto é mais previsível do que remontar entidade destacada.
    //
    // A linha decidida pela pessoa (V47) fica de fora AQUI, e não só em quem
    // chama: toda varredura e a importação passam por este UPDATE. Vale igual
    // para as outras marcas em bloco e para o desfazer delas.
    @Modifying
    @Transactional
    @Query("update BankTransaction t set t.internalTransfer = true "
            + "where t.user.id = :userId and t.id in :ids and t.internalDecidedAt is null")
    int markAsInternalTransfer(@Param("userId") UUID userId, @Param("ids") Collection<UUID> ids);

    /**
     * Marca em bloco a transferência entre pessoas da mesma casa (V28). Sai só
     * das somas da CASA — na análise pessoal do dono da linha o dinheiro entrou
     * mesmo, e escondê-lo dele seria mentir sobre o extrato que ele tem na mão.
     */
    @Modifying
    @Transactional
    @Query("update BankTransaction t set t.familyTransfer = true "
            + "where t.user.id = :userId and t.id in :ids and t.familyDecidedAt is null")
    int markAsFamilyTransfer(@Param("userId") UUID userId, @Param("ids") Collection<UUID> ids);

    // ------------------------------------------------------------------
    // A conferência de saldo (BalanceReconciliationService). Ela roda ao abrir
    // o extrato e carregava TODOS os lançamentos do usuário para responder
    // duas perguntas por conta; as duas consultas abaixo respondem as mesmas
    // perguntas no banco, pelo índice (account_id, date) da V16, sem
    // materializar lançamento nenhum — e cada uma responde por TODAS as
    // contas de uma vez: o custo da conferência não cresce com o número delas.
    //
    // As cláusulas são as do filtro em memória que elas substituem, linha por
    // linha — inclusive o que parece esquecimento. NÃO "alinhe" com a regra
    // das somas da Análise: aqui a pergunta é sobre o saldo da conta, e perna
    // interna e par de estorno mexem no saldo de verdade.
    // ------------------------------------------------------------------

    /**
     * Quais destas contas tiveram movimento material depois de {@code since}.
     *
     * <p>Movimento é qualquer linha da conta — ignorada, interna ou estornada
     * também: a pergunta é se a conta está viva, não se a linha entra em soma.
     * O piso é por LINHA e sobre o valor bruto; "depois" é estrito.
     *
     * <p>Nunca chame com a lista vazia: {@code in ()} não é SQL válido.
     */
    @Query("""
            select distinct t.accountId from BankTransaction t
            where t.user.id = :userId and t.accountId in :accountIds
              and t.date > :since
              and abs(t.amount) >= :floor
            """)
    List<UUID> findAccountsWithMovementSince(@Param("userId") UUID userId,
                                             @Param("accountIds") Collection<UUID> accountIds,
                                             @Param("since") OffsetDateTime since,
                                             @Param("floor") BigDecimal floor);

    /**
     * Soma, POR CONTA, do que entrou depois da última leitura de saldo da
     * própria conta, sem as ignoradas. Cada linha devolvida é
     * {@code [accountId (UUID), soma (BigDecimal)]}.
     *
     * <p>O corte é de cada conta ({@code reportedBalanceAt} dela), e por isso
     * a data não vem por parâmetro: vem do join. Era uma consulta por conta —
     * 200 contas ligadas, 200 idas ao banco a cada abertura do extrato.
     *
     * <p>Só a ignorada sai: é a única linha que não é dinheiro de verdade (a
     * duplicata de outra fonte). Valor bruto, "depois" estrito. Conta sem
     * data de leitura nunca aparece (comparar com nulo não casa), e conta sem
     * linha depois do corte também não — quem chama trata a ausência como
     * zero. O dono é filtro dos DOIS lados: lançamento e conta.
     *
     * <p>Nunca chame com a lista vazia: {@code in ()} não é SQL válido.
     */
    @Query("""
            select t.accountId, sum(t.amount) from BankTransaction t, ConnectorAccount a
            where a.id = t.accountId
              and t.user.id = :userId and a.user.id = :userId
              and t.accountId in :accountIds
              and t.date > a.reportedBalanceAt
              and t.ignored = false
            group by t.accountId
            """)
    List<Object[]> sumByAccountAfterOwnReading(@Param("userId") UUID userId,
                                               @Param("accountIds") Collection<UUID> accountIds);

    /**
     * Marca a COMPRA de um estorno inteiro (V29): ela só recebe a marca — quem
     * quiser o caminho de volta chega pelo {@code refundOfId} do crédito. O
     * crédito é marcado e ligado por {@link #claimRefund}, um a um.
     */
    @Modifying
    @Transactional
    @Query("update BankTransaction t set t.refunded = true "
            + "where t.user.id = :userId and t.id in :ids")
    int markAsRefundPair(@Param("userId") UUID userId, @Param("ids") Collection<UUID> ids);

    // ------------------------------------------------------------------
    // EC-202: o DESFAZER de uma passada de vigia. Soltam exatamente os ids
    // que aquela passada marcou — nunca uma varredura inteira. Uma linha que
    // o usuário marcou à mão depois continua marcada, porque decisão de gente
    // vence varredura em qualquer direção: o conjunto de ids limita o alcance,
    // e o registro da decisão (V47) protege a linha que está nele.
    // ------------------------------------------------------------------

    @Modifying
    @Transactional
    @Query("update BankTransaction t set t.internalTransfer = false "
            + "where t.user.id = :userId and t.id in :ids and t.internalDecidedAt is null")
    int clearInternalTransfer(@Param("userId") UUID userId, @Param("ids") Collection<UUID> ids);

    @Modifying
    @Transactional
    @Query("update BankTransaction t set t.familyTransfer = false "
            + "where t.user.id = :userId and t.id in :ids and t.familyDecidedAt is null")
    int clearFamilyTransfer(@Param("userId") UUID userId, @Param("ids") Collection<UUID> ids);

    /**
     * Solta TODAS as marcas de Pix da casa de um usuário — quem sai da casa
     * (ou a vê desfeita) não tem mais com quem trocar dinheiro "da casa".
     * Amarrado ao user_id: nunca toca linha de outra pessoa.
     *
     * <p>Não é o desfazer de uma varredura: o "é da casa" dito à mão valia para
     * a casa que acabou, então sai junto com o registro da decisão. O "não é da
     * casa" não está marcado, não é alcançado e continua valendo.
     */
    @Modifying
    @Transactional
    @Query("update BankTransaction t set t.familyTransfer = false, t.familyDecidedAt = null "
            + "where t.user.id = :userId and t.familyTransfer = true")
    int clearAllFamilyTransfers(@Param("userId") UUID userId);

    /**
     * Solta a marca de descarte E o motivo. Sem limpar o motivo, a linha
     * voltaria para as somas carregando "descartada porque duplicada", e a
     * próxima varredura leria isso como decisão já tomada.
     */
    @Modifying
    @Transactional
    @Query("update BankTransaction t set t.ignored = false, t.ignoredReason = null "
            + "where t.user.id = :userId and t.id in :ids and t.ignoredDecidedAt is null")
    int clearIgnored(@Param("userId") UUID userId, @Param("ids") Collection<UUID> ids);

    // ------------------------------------------------------------------
    // O DESFAZER de uma passada do vigia do estorno. Aqui moram só as
    // consultas; quem as encadeia, e diz quanto cada crédito devolve de uma
    // compra, é o RefundReconciliationService.release, com a mesma conta da
    // varredura.
    //
    // As escritas são em massa e não passam pelas entidades já lidas. Por isso
    // gravam antes o que quem chama deixou pendente (flush) e esvaziam o
    // contexto depois (clear): a leitura seguinte vem do banco.
    // ------------------------------------------------------------------

    /** As compras para as quais estes créditos apontam. */
    @Query("select distinct t.refundOfId from BankTransaction t "
            + "where t.user.id = :userId and t.id in :ids and t.refundOfId is not null")
    List<UUID> findRefundTargets(@Param("userId") UUID userId, @Param("ids") Collection<UUID> ids);

    /**
     * Solta os CRÉDITOS: a marca e o vínculo. Só valor positivo — a compra da
     * mesma lista não é solta por aqui, é recalculada.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Transactional
    @Query("update BankTransaction t set t.refunded = false, t.refundOfId = null "
            + "where t.user.id = :userId and t.id in :ids and t.amount > 0")
    int releaseRefundCredits(@Param("userId") UUID userId, @Param("ids") Collection<UUID> ids);

    /** As COMPRAS da lista: só o valor negativo se recalcula. */
    @Query("select t from BankTransaction t "
            + "where t.user.id = :userId and t.id in :ids and t.amount < 0")
    List<BankTransaction> findPurchases(@Param("userId") UUID userId, @Param("ids") Collection<UUID> ids);

    /** Os créditos ainda marcados e ligados a estas compras. */
    @Query("select t from BankTransaction t "
            + "where t.user.id = :userId and t.refundOfId in :ids and t.refunded = true")
    List<BankTransaction> findLinkedRefunds(@Param("userId") UUID userId, @Param("ids") Collection<UUID> ids);

    /**
     * Compras cujos créditos ligados ainda devolvem tudo: o abate é o valor
     * delas. A marca de estorno inteiro fica como está — o desfazer a mantém
     * ou a solta, nunca a cria.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Transactional
    @Query("update BankTransaction t set t.refundedAmount = abs(t.amount) "
            + "where t.user.id = :userId and t.id in :ids")
    int keepFullyRefunded(@Param("userId") UUID userId, @Param("ids") Collection<UUID> ids);

    /** Compras que voltam a contar, pelo líquido deste abate. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Transactional
    @Query("update BankTransaction t set t.refunded = false, t.refundedAmount = :refundedAmount "
            + "where t.user.id = :userId and t.id in :ids")
    int setPartiallyRefunded(@Param("userId") UUID userId,
                             @Param("ids") Collection<UUID> ids,
                             @Param("refundedAmount") BigDecimal refundedAmount);

    /**
     * Abate um estorno PARCIAL na compra (V40). Soma em vez de atribuir: uma
     * compra pode receber dois créditos parciais em faturas diferentes.
     *
     * <p>Soma com TETO no valor da compra. A varredura já manda só o que
     * resta, mas decide com o que leu; duas passadas ao mesmo tempo leem a
     * mesma compra e cada uma manda um abate que cabe. O teto que vale nos
     * dois casos é o que está na própria escrita.
     */
    @Modifying
    @Transactional
    @Query("update BankTransaction t set t.refundedAmount = "
            + "case when t.refundedAmount + :amount > abs(t.amount) then abs(t.amount) "
            + "else t.refundedAmount + :amount end "
            + "where t.user.id = :userId and t.id = :compraId")
    int applyPartialRefund(@Param("userId") UUID userId,
                           @Param("compraId") UUID compraId,
                           @Param("amount") BigDecimal amount);

    /**
     * REIVINDICA o crédito para uma compra: marca e liga numa escrita só, e só
     * se ele ainda não tiver dono.
     *
     * <p>É a trava da varredura de estornos. Duas varreduras ao mesmo tempo (a
     * higiene e o botão) leem o mesmo crédito solto e decidem, as duas,
     * abatê-lo da compra: o estorno de 60 virava 100 abatidos. A condição
     * {@code refundOfId is null} mora no UPDATE, e não numa leitura anterior:
     * a segunda varredura espera a primeira confirmar, reavalia a condição e
     * altera ZERO linhas. Só quem alterou uma linha segue para o abate.
     *
     * <p>A condição é o vínculo, e não a marca: o crédito de cartão já chega
     * marcado e sem vínculo (o conector o grava neutro), e é justamente ele
     * que ainda procura a compra.
     *
     * @return 1 se o crédito ficou com esta varredura; 0 se já era de outra
     */
    @Modifying
    @Transactional
    @Query("update BankTransaction t set t.refunded = true, t.refundOfId = :compraId "
            + "where t.user.id = :userId and t.id = :creditoId and t.refundOfId is null")
    int claimRefund(@Param("userId") UUID userId,
                    @Param("creditoId") UUID creditoId,
                    @Param("compraId") UUID compraId);

    /**
     * Marca em bloco o lado descartado de pares duplicados (V26). O motivo viaja
     * junto porque distingue o que a varredura decidiu do que a pessoa decidiu —
     * e só o primeiro pode ser revisto por uma varredura futura.
     */
    @Modifying
    @Transactional
    @Query("update BankTransaction t set t.ignored = true, "
            + "t.ignoredReason = br.com.economize.model.BankTransaction$IgnoredReason.DUPLICATE "
            + "where t.user.id = :userId and t.id in :ids and t.ignoredDecidedAt is null")
    int markAsIgnoredDuplicate(@Param("userId") UUID userId, @Param("ids") Collection<UUID> ids);

    interface CategoryTotal {
        UUID getCategoryId();

        String getType();

        java.math.BigDecimal getTotal();

        long getTxCount();
    }
}
