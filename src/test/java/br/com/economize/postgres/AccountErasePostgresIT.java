package br.com.economize.postgres;

import br.com.economize.exception.ResourceConflictException;
import br.com.economize.model.BankTransaction;
import br.com.economize.model.User;
import br.com.economize.repository.BankTransactionRepository;
import br.com.economize.repository.ConnectorAccountRepository;
import br.com.economize.repository.PluggyItemRepository;
import br.com.economize.security.SessionVersionService;
import br.com.economize.service.MfaService;
import br.com.economize.service.connector.pluggy.PluggyClient;
import br.com.economize.service.connector.pluggy.PluggyItemRevoker;
import br.com.economize.service.connector.pluggy.PluggyItemService;
import br.com.economize.service.privacy.AccountDataEraser;
import br.com.economize.service.privacy.AccountDataExporter;
import br.com.economize.service.privacy.AccountPrivacyService;
import br.com.economize.service.privacy.SchemaTables;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Exclusão de conta (LGPD) contra as FKs de verdade.
 *
 * <p>O H2 da suíte não tem as FKs da produção (nem as CASCADE, nem as
 * auto-referências de categorias e lançamentos). Aqui as migrations rodam de
 * verdade: cada DELETE do {@link AccountDataEraser} enfrenta as mesmas
 * restrições do Postgres de produção, e a conferência final varre TODA coluna
 * que aponta para {@code users(id)} — tabela esquecida falha aqui.
 */
@DisplayName("Postgres: exclusão de conta apaga tudo da pessoa e nada dos outros")
class AccountErasePostgresIT extends PostgresIntegrationBase {

    private static final String ACCESS_CONTROLS = "- Controles internos de acesso";
    private static final String HASHES = "- Hashes de convites";
    private static final String AI_KEY = "- Chave de IA";
    private static final String MFA = "- Segredo do autenticador";

    /**
     * Toda coluna do schema que a exportação retém, e o item do LEIA-ME que
     * conta isso à pessoa. Coluna nova que caia no padrão de segredo falha aqui
     * até alguém descrevê-la no LEIA-ME e nesta lista.
     */
    private static final Map<String, String> WITHHELD = Map.ofEntries(
            Map.entry("family_invites.code_hash", HASHES),
            Map.entry("integration_keys.key_hash", HASHES),
            Map.entry("mfa_recovery_codes.code_hash", MFA),
            Map.entry("password_reset_tokens.token_hash", HASHES),
            Map.entry("statement_uploads.file_hash", "- Impressão digital (hash) dos arquivos de extrato"),
            Map.entry("trusted_devices.last_ip_hash", HASHES),
            Map.entry("trusted_devices.token_hash", HASHES),
            Map.entry("user_ai_settings.api_key_cipher", AI_KEY),
            Map.entry("user_ai_settings.api_key_last4", AI_KEY),
            Map.entry("user_ai_settings.master_key_id", AI_KEY),
            Map.entry("user_mfa.last_used_step", ACCESS_CONTROLS),
            Map.entry("user_mfa.secret_cipher", MFA),
            Map.entry("users.must_change_password", ACCESS_CONTROLS),
            Map.entry("users.password", "- Senha"),
            Map.entry("users.session_version", ACCESS_CONTROLS));

    @Autowired
    private AccountDataEraser eraser;

    @Autowired
    private PluggyItemRepository pluggyItemRepository;

    @Autowired
    private ConnectorAccountRepository connectorAccountRepository;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private SchemaTables tables;

    @Autowired
    private BankTransactionRepository bankTransactionRepository;

    @Test
    @DisplayName("apaga em todas as tabelas, com as dependências cruzadas, e preserva o outro usuário")
    void erasesEverythingAndKeepsOthers() {
        User me = novoUsuario();
        User other = novoUsuario();
        UUID myTx = lancamento(me, "MEU");
        UUID otherTx = lancamento(other, "DO OUTRO");

        tx.executeWithoutResult(s -> {
            UUID me_ = me.getId();
            // categoria com filha (auto-referência) e regra
            UUID parent = uuid();
            UUID child = uuid();
            jdbc.update("insert into categories (id, user_id, name, slug) values (?, ?, 'Casa', ?)",
                    parent, me_, "casa-" + parent);
            jdbc.update("insert into categories (id, user_id, name, slug, parent_id) values (?, ?, 'Luz', ?, ?)",
                    child, me_, "luz-" + child, parent);
            jdbc.update("insert into category_rules (id, user_id, category_id, pattern, origin) values (?, ?, ?, 'ENEL', 'USER')",
                    uuid(), me_, child);
            // cartão, reserva de fatura e limite compartilhado por OUTRA pessoa com ele
            UUID card = conta(me_, "CREDIT_CARD");
            UUID otherCard = conta(other.getId(), "CREDIT_CARD");
            jdbc.update("update connector_accounts set credit_limit_shared_with = ? where id = ?", card, otherCard);
            jdbc.update("insert into invoice_reserves (id, user_id, card_account_id, reference, amount) "
                    + "values (?, ?, ?, '2026-11', 10)", uuid(), me_, card);
            // recorrência ligada a um lançamento
            UUID series = uuid();
            jdbc.update("insert into recurring_series (id, user_id, merchant_key, flow, cadence, amount_type, source) "
                    + "values (?, ?, 'NETFLIX', 'EXPENSE', 'MONTHLY', 'FIXED', 'USER')", series, me_);
            jdbc.update("insert into recurring_series_links (id, series_id, bank_transaction_id) values (?, ?, ?)",
                    uuid(), series, myTx);
            // meta com aporte
            UUID wish = uuid();
            jdbc.update("insert into wishes (id, user_id, name, target_amount) values (?, ?, 'Bicicleta', 100)",
                    wish, me_);
            jdbc.update("insert into wish_contributions (id, wish_id, user_id, amount) values (?, ?, ?, 5)",
                    uuid(), wish, me_);
            // arrumação automática que tocou um lançamento
            UUID run = uuid();
            jdbc.update("insert into sweep_runs (id, user_id, kind) values (?, ?, 'INTERNAL_TRANSFER')", run, me_);
            jdbc.update("insert into sweep_run_items (run_id, transaction_id) values (?, ?)", run, myTx);
            // casa só minha, com categoria escondida
            UUID group = uuid();
            UUID member = uuid();
            jdbc.update("insert into family_groups (id, name, owner_user_id) values (?, 'Só eu', ?)", group, me_);
            jdbc.update("insert into family_members (id, group_id, user_id, role, share_scope) "
                    + "values (?, ?, ?, 'OWNER', 'TOTALS')", member, group, me_);
            jdbc.update("insert into family_member_hidden_categories (member_id, category_id) values (?, ?)",
                    member, child);
            // minha lista de compras, e um item que eu pus na lista de outra pessoa
            UUID myTrip = viagem(me_);
            item(myTrip, me_);
            UUID otherTrip = viagem(other.getId());
            UUID foreignItem = item(otherTrip, me_);
            // o outro usuário mantém o item, sem autor (SET NULL)
            assertThat(foreignItem).isNotNull();
        });

        tx.executeWithoutResult(s -> eraser.eraseAll(me.getId()));

        assertThat(rowsReferencing(me.getId())).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from users where id = ?", Integer.class, me.getId()))
                .isZero();
        // o outro segue inteiro: lançamento, cartão (sem o vínculo) e a lista com o item que eu pus
        assertThat(bankTransactionRepository.findById(otherTx)).isPresent();
        assertThat(jdbc.queryForObject("select count(*) from connector_accounts where user_id = ? "
                + "and credit_limit_shared_with is null", Integer.class, other.getId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from shopping_items i join shopping_trips t "
                + "on t.id = i.trip_id where t.user_id = ? and i.added_by is null", Integer.class, other.getId()))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("dono de casa com outros membros: recusa antes de apagar qualquer coisa")
    void ownerWithMembersIsRefused() {
        User owner = novoUsuario();
        User member = novoUsuario();
        lancamento(owner, "FICA");
        tx.executeWithoutResult(s -> {
            UUID group = uuid();
            jdbc.update("insert into family_groups (id, name, owner_user_id) values (?, 'Casa', ?)",
                    group, owner.getId());
            jdbc.update("insert into family_members (id, group_id, user_id, role, share_scope) "
                    + "values (?, ?, ?, 'OWNER', 'TOTALS')", uuid(), group, owner.getId());
            jdbc.update("insert into family_members (id, group_id, user_id, role, share_scope) "
                    + "values (?, ?, ?, 'MEMBER', 'TOTALS')", uuid(), group, member.getId());
        });

        assertThatThrownBy(() -> tx.executeWithoutResult(s -> eraser.eraseAll(owner.getId())))
                .isInstanceOf(ResourceConflictException.class);

        assertThat(bankTransactionRepository.countByUserId(owner.getId())).isEqualTo(1);
    }

    @Test
    @DisplayName("quem entra na casa durante a exclusão não a perde: a exclusão espera e recusa")
    void joinInProgressMakesTheDeletionWaitAndRefuse() throws Exception {
        User owner = novoUsuario();
        User joining = novoUsuario();
        UUID group = uuid();
        UUID invite = uuid();
        tx.executeWithoutResult(s -> {
            jdbc.update("insert into family_groups (id, name, owner_user_id) values (?, 'Casa', ?)",
                    group, owner.getId());
            jdbc.update("insert into family_members (id, group_id, user_id, role, share_scope) "
                    + "values (?, ?, ?, 'OWNER', 'TOTALS')", uuid(), group, owner.getId());
            jdbc.update("insert into family_invites (id, group_id, created_by, code_hash, expires_at) "
                    + "values (?, ?, ?, ?, now() + interval '1 day')", invite, group, owner.getId(), "h-" + invite);
        });

        // os mesmos dois passos do aceite de convite, na mesma ordem
        assertThatThrownBy(() -> comTravaSegura(() -> {
            jdbc.update("update family_invites set used_at = now() where id = ?", invite);
            jdbc.update("insert into family_members (id, group_id, user_id, role, share_scope) "
                    + "values (?, ?, ?, 'MEMBER', 'TOTALS')", uuid(), group, joining.getId());
            return "entrou";
        }, () -> {
            eraser.eraseAll(owner.getId());
            return "apagou";
        })).hasCauseInstanceOf(ResourceConflictException.class);

        assertThat(jdbc.queryForObject("select count(*) from family_members where group_id = ?",
                Integer.class, group)).isEqualTo(2);
    }

    @Test
    @DisplayName("exportação lê todas as tabelas do schema real, inclusive as que só existem no Postgres")
    void exportReadsEveryTable() throws Exception {
        User me = novoUsuario();
        UUID myTx = lancamento(me, "MEU");
        UUID run = uuid();
        tx.executeWithoutResult(s -> {
            jdbc.update("insert into sweep_runs (id, user_id, kind) values (?, ?, 'INTERNAL_TRANSFER')",
                    run, me.getId());
            jdbc.update("insert into sweep_run_items (run_id, transaction_id) values (?, ?)", run, myTx);
        });

        Map<String, String> files = exportar(me);

        assertThat(files.get("limpezas_lancamentos.csv")).contains(run.toString()).contains(myTx.toString());
        assertThat(files.get("lancamentos.csv")).contains("MEU");
    }

    @Test
    @DisplayName("toda coluna retida do schema real está descrita no LEIA-ME")
    void everyWithheldColumnIsDescribed() throws Exception {
        List<String> withheld = jdbc.query("""
                select c.table_name, c.column_name
                  from information_schema.columns c
                  join information_schema.tables t
                    on t.table_schema = c.table_schema and t.table_name = c.table_name
                 where c.table_schema = 'public' and t.table_type = 'BASE TABLE'
                """, (rs, i) -> AccountDataExporter.isWithheld(rs.getString("column_name"))
                ? rs.getString("table_name") + "." + rs.getString("column_name") : "")
                .stream().filter(name -> !name.isEmpty()).toList();

        assertThat(withheld).containsExactlyInAnyOrderElementsOf(WITHHELD.keySet());
        String readme = exportar(novoUsuario()).get("LEIA-ME.txt");
        assertThat(new TreeMap<>(WITHHELD)).allSatisfy((column, item) ->
                assertThat(readme).as(column).contains("\r\n" + item));
    }

    /**
     * O registro começa depois de a exclusão ler as conexões e antes de ela
     * apagar as linhas. Ou ele termina antes (e a exclusão o revoga), ou espera
     * a trava, não tem mais dono e revoga o próprio item.
     */
    @Test
    @DisplayName("banco conectado no meio da exclusão é revogado no agregador")
    void bankLinkedDuringTheDeletionIsRevoked() throws Exception {
        User me = novoUsuario();
        String itemId = uuid().toString();
        PluggyClient pluggy = mock(PluggyClient.class);
        when(pluggy.isConfigured()).thenReturn(true);
        when(pluggy.authenticate()).thenReturn("api-key");
        when(pluggy.item("api-key", itemId)).thenReturn(Map.of("clientUserId", me.getId().toString()));
        PluggyItemRevoker revoker = new PluggyItemRevoker(pluggy);
        PluggyItemService items = new PluggyItemService(
                pluggy, userRepository, pluggyItemRepository, connectorAccountRepository, revoker);
        PasswordEncoder passwords = mock(PasswordEncoder.class);
        when(passwords.matches(any(), any())).thenReturn(true);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            AtomicReference<Future<?>> registration = new AtomicReference<>();
            // revokeAll é o passo entre a leitura das conexões e o apagar das linhas
            SessionVersionService sessions = mock(SessionVersionService.class);
            doAnswer(call -> {
                registration.set(pool.submit(() -> items.register(me.getEmail(), itemId)));
                await().atMost(ESPERA_SEGUNDOS, TimeUnit.SECONDS)
                        .until(() -> registration.get().isDone() || alguemEsperaTrava());
                return null;
            }).when(sessions).revokeAll(any());

            new AccountPrivacyService(userRepository, passwords, mock(MfaService.class), sessions, eraser,
                    new NamedParameterJdbcTemplate(jdbc), entityManager, tx.getTransactionManager(),
                    new StaticListableBeanFactory(Map.of("revoker", revoker)).getBeanProvider(PluggyItemRevoker.class))
                    .deleteAccount(me.getEmail(), "qualquer", null);

            Throwable refused = catchThrowable(() -> registration.get().get(ESPERA_SEGUNDOS, TimeUnit.SECONDS));
            verify(pluggy).deleteItem("api-key", itemId);
            assertThat(refused).hasCauseInstanceOf(ResponseStatusException.class);
            assertThat(rowsReferencing(me.getId())).isEmpty();
        } finally {
            pool.shutdownNow();
        }
    }

    // --- apoio ---

    private Map<String, String> exportar(User user) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new AccountDataExporter(jdbc.getDataSource(), tx.getTransactionManager(), tables).write(user.getId(), out);
        Map<String, String> files = new HashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(out.toByteArray()))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                files.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return files;
    }

    private boolean alguemEsperaTrava() {
        return Boolean.TRUE.equals(jdbc.queryForObject("select exists (select 1 from pg_stat_activity "
                + "where datname = current_database() and wait_event_type = 'Lock')", Boolean.class));
    }

    /** Toda coluna com FK para users(id), em todo o schema — e quantas linhas ainda apontam para a pessoa. */
    private Map<String, Integer> rowsReferencing(UUID userId) {
        List<Map<String, Object>> columns = jdbc.queryForList("""
                select kcu.table_name, kcu.column_name
                  from information_schema.table_constraints tc
                  join information_schema.key_column_usage kcu
                    on kcu.constraint_name = tc.constraint_name and kcu.table_schema = tc.table_schema
                  join information_schema.constraint_column_usage ccu
                    on ccu.constraint_name = tc.constraint_name and ccu.table_schema = tc.table_schema
                 where tc.constraint_type = 'FOREIGN KEY' and ccu.table_name = 'users'
                """);
        assertThat(columns).hasSizeGreaterThan(25);
        Map<String, Integer> found = new HashMap<>();
        for (Map<String, Object> column : columns) {
            String table = column.get("table_name").toString();
            String name = column.get("column_name").toString();
            Integer count = jdbc.queryForObject(
                    "select count(*) from " + table + " where " + name + " = ?", Integer.class, userId);
            if (count != null && count > 0) found.put(table + "." + name, count);
        }
        return found;
    }

    private UUID lancamento(User user, String description) {
        return tx.execute(s -> bankTransactionRepository.save(BankTransaction.builder()
                .user(user)
                .transactionId(UUID.randomUUID().toString())
                .type("DEBIT")
                .amount(new BigDecimal("-10"))
                .description(description)
                .date(OffsetDateTime.now())
                .build()).getId());
    }

    private UUID conta(UUID userId, String type) {
        UUID id = uuid();
        jdbc.update("insert into connector_accounts (id, user_id, provider_account_id, name, type) "
                + "values (?, ?, ?, 'Cartão', ?)", id, userId, "acc-" + id, type);
        return id;
    }

    private UUID viagem(UUID userId) {
        UUID id = uuid();
        jdbc.update("insert into shopping_trips (id, user_id, client_id) values (?, ?, ?)", id, userId, "c-" + id);
        return id;
    }

    private UUID item(UUID tripId, UUID addedBy) {
        UUID id = uuid();
        jdbc.update("insert into shopping_items (id, trip_id, client_id, name, normalized_name, client_updated_at, "
                + "added_by) values (?, ?, ?, 'Leite', 'leite', now(), ?)", id, tripId, "i-" + id, addedBy);
        return id;
    }

    private static UUID uuid() {
        return UUID.randomUUID();
    }
}
