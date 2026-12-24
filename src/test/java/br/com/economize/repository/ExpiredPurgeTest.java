package br.com.economize.repository;

import br.com.economize.model.CategoryBudget;
import br.com.economize.model.FamilyGroup;
import br.com.economize.model.FamilyInvite;
import br.com.economize.model.FamilyMember;
import br.com.economize.model.PasswordResetToken;
import br.com.economize.model.TrustedDevice;
import br.com.economize.model.User;
import br.com.economize.model.UserMfa;
import br.com.economize.security.SessionVersionService;
import br.com.economize.service.family.FamilyService;
import br.com.economize.service.family.InviteCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A purga dos vencidos disputada por duas transações, no H2 da suíte. Cada uma
 * apaga o mesmo vencido e grava a própria linha nova: as duas têm de terminar.
 *
 * <p>O teste não abre transação: cada thread confirma a sua de verdade, e por
 * isso as linhas criadas são apagadas no fim. A mesma disputa contra o Postgres
 * está no {@code ExpiredPurgePostgresIT}.
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DisplayName("Purga dos vencidos: duas transações ao mesmo tempo")
class ExpiredPurgeTest {

    private static final long PATIENCE_SECONDS = 20;

    @Autowired private PasswordResetTokenRepository tokens;
    @Autowired private TrustedDeviceRepository devices;
    @Autowired private FamilyInviteRepository invites;
    @Autowired private FamilyGroupRepository groups;
    @Autowired private FamilyMemberRepository members;
    @Autowired private UserMfaRepository mfas;
    @Autowired private CategoryBudgetRepository budgets;
    @Autowired private UserRepository users;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;

    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private final CountDownLatch release = new CountDownLatch(1);
    private final OffsetDateTime now = OffsetDateTime.now();

    private TransactionTemplate tx;
    private User user;
    private FamilyGroup group;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        user = users.save(User.builder().name("Ana").email("ana@example.com").password("x").build());
        group = groups.save(FamilyGroup.builder().name("Casa").owner(user).build());
    }

    @AfterEach
    void cleanUp() throws InterruptedException {
        release.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(PATIENCE_SECONDS, TimeUnit.SECONDS)).isTrue();
        invites.deleteAll();
        devices.deleteAll();
        tokens.deleteAll();
        mfas.deleteAll();
        budgets.deleteAll();
        members.deleteAll();
        groups.deleteAll();
        users.deleteAll();
    }

    @Test
    @DisplayName("tokens de recuperação: as duas terminam e cada token novo fica")
    void bothResetTokensAreKept() throws Exception {
        saveToken("vencido", now.minusDays(1));

        race(hash -> {
            tokens.deleteByExpiresAtBefore(now);
            saveToken(hash, now.plusDays(1));
        });

        assertThat(tokens.findAll()).extracting(PasswordResetToken::getTokenHash)
                .containsExactlyInAnyOrder("primeira", "segunda");
    }

    @Test
    @DisplayName("aparelhos conhecidos: as duas terminam e cada aparelho novo fica")
    void bothTrustedDevicesAreKept() throws Exception {
        saveDevice("vencido", now.minusDays(1));

        race(hash -> {
            devices.deleteByExpiresAtBefore(now);
            saveDevice(hash, now.plusDays(1));
        });

        assertThat(devices.findAll()).extracting(TrustedDevice::getTokenHash)
                .containsExactlyInAnyOrder("primeira", "segunda");
    }

    @Test
    @DisplayName("convites da casa: as duas terminam e cada convite novo fica")
    void bothFamilyInvitesAreKept() throws Exception {
        saveInvite("vencido", now.minusDays(1));

        race(hash -> {
            invites.deleteByExpiresAtBefore(now);
            saveInvite(hash, now.plusDays(1));
        });

        assertThat(invites.findAll()).extracting(FamilyInvite::getCodeHash)
                .containsExactlyInAnyOrder("primeira", "segunda");
    }

    @Test
    @DisplayName("purga de outra conta e revogação das sessões: as duas terminam")
    void revokingSessionsSurvivesThePurge() throws Exception {
        saveDevice("vencido", now.minusDays(1));
        saveDevice("vivo", now.plusDays(1));
        SessionVersionService sessions = new SessionVersionService(users, devices);

        race(() -> devices.deleteByExpiresAtBefore(now), () -> sessions.revokeAll(user));

        assertThat(devices.findAll()).isEmpty();
        assertThat(users.findSessionVersionByEmail(user.getEmail())).contains(1);
    }

    @Test
    @DisplayName("dois pedidos de senha nova: os dois terminam e o token anterior sai")
    void bothPasswordResetsFinish() throws Exception {
        saveToken("anterior", now.plusDays(1));

        race(hash -> {
            tokens.deleteByExpiresAtBefore(now);
            tokens.deleteByUserIdAndUsedAtIsNull(user.getId());
            saveToken(hash, now.plusDays(1));
        });

        assertThat(tokens.findAll()).extracting(PasswordResetToken::getTokenHash)
                .contains("segunda").doesNotContain("anterior");
    }

    @Test
    @DisplayName("duas trocas do mesmo convite: as duas terminam e o anterior sai")
    void bothInviteReplacementsFinish() throws Exception {
        saveInvite("anterior", now.plusDays(1));

        race(hash -> {
            invites.deleteByExpiresAtBefore(now);
            invites.deleteByGroupIdAndUsedAtIsNull(group.getId());
            saveInvite(hash, now.plusDays(1));
        });

        assertThat(invites.findAll()).extracting(FamilyInvite::getCodeHash)
                .contains("segunda").doesNotContain("anterior");
    }

    @Test
    @DisplayName("duas emissões com um convite vivo: só o código da última fica")
    void onlyTheLastInviteStaysLive() throws Exception {
        saveInvite("anterior", now.plusDays(1));

        assertOnlyTheLastIssuedInviteIsLive();
    }

    @Test
    @DisplayName("duas emissões na casa sem convite: só o código da última fica")
    void onlyTheLastFirstInviteStaysLive() throws Exception {
        assertOnlyTheLastIssuedInviteIsLive();
    }

    @Test
    @DisplayName("segundo fator desligado duas vezes: as duas terminam")
    void bothMfaRemovalsFinish() throws Exception {
        mfas.save(UserMfa.builder().user(user).secretCipher("x").build());

        race(label -> {
            mfas.deleteByUserId(user.getId());
            mfas.flush();
        });

        assertThat(mfas.findAll()).isEmpty();
    }

    @Test
    @DisplayName("teto de categoria retirado duas vezes: as duas terminam")
    void bothBudgetRemovalsFinish() throws Exception {
        UUID category = UUID.randomUUID();
        budgets.save(CategoryBudget.builder().user(user).categoryId(category).monthlyLimit(BigDecimal.TEN).build());

        race(label -> {
            budgets.deleteByUserIdAndCategoryId(user.getId(), category);
            budgets.flush();
        });

        assertThat(budgets.findAll()).isEmpty();
    }

    @Test
    @DisplayName("o que foi carregado e alterado antes da purga continua gerenciado")
    void entitiesLoadedBeforeThePurgeStayManaged() {
        UUID invite = saveInvite("vivo", now.plusDays(1)).getId();

        tx.executeWithoutResult(status -> {
            User loaded = users.findById(user.getId()).orElseThrow();
            FamilyInvite loadedInvite = invites.findById(invite).orElseThrow();
            loaded.setName("Antes");
            tokens.deleteByExpiresAtBefore(now);
            devices.deleteByExpiresAtBefore(now);
            invites.deleteByExpiresAtBefore(now);
            loadedInvite.setUsedAt(now);
        });

        assertThat(users.findById(user.getId()).orElseThrow().getName()).isEqualTo("Antes");
        assertThat(invites.findById(invite).orElseThrow().getUsedAt()).isNotNull();
    }

    // --- apoio ---

    private void assertOnlyTheLastIssuedInviteIsLive() throws Exception {
        members.save(FamilyMember.builder().group(group).user(user)
                .role(FamilyMember.Role.OWNER).shareScope(FamilyMember.ShareScope.TOTALS).build());
        FamilyService family = new FamilyService(groups, members, invites, users, null, null, null, null);
        Map<String, String> codes = new ConcurrentHashMap<>();

        race(label -> {
            codes.put(label, family.issueInvite(user.getEmail()).code());
            invites.flush();
        });

        assertThat(invites.findAll()).extracting(FamilyInvite::getCodeHash)
                .containsExactly(InviteCode.hash(codes.get("segunda")));
    }

    /**
     * A primeira transação escreve e segura a confirmação; só depois de o banco
     * mostrar a segunda parada na mesma linha é que a primeira confirma.
     */
    private void race(Consumer<String> purgeAndSave) throws Exception {
        race(() -> purgeAndSave.accept("primeira"), () -> purgeAndSave.accept("segunda"));
    }

    private void race(Runnable firstWork, Runnable secondWork) throws Exception {
        CountDownLatch written = new CountDownLatch(1);
        Future<?> first = pool.submit(() -> tx.executeWithoutResult(status -> {
            firstWork.run();
            written.countDown();
            await(release);
        }));
        await(written);
        Future<?> second = pool.submit(() -> tx.executeWithoutResult(status -> secondWork.run()));
        waitUntilOneIsBlocked();
        release.countDown();

        first.get(PATIENCE_SECONDS, TimeUnit.SECONDS);
        second.get(PATIENCE_SECONDS, TimeUnit.SECONDS);
    }

    private void waitUntilOneIsBlocked() throws InterruptedException {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS);
        while (System.nanoTime() < limit) {
            Integer blocked = jdbc.queryForObject(
                    "select count(*) from information_schema.sessions where blocker_id is not null", Integer.class);
            if (blocked != null && blocked > 0) return;
            Thread.sleep(10);
        }
        throw new AssertionError("nenhuma transação ficou esperando a trava da linha");
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(PATIENCE_SECONDS, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private void saveToken(String hash, OffsetDateTime expiresAt) {
        tokens.saveAndFlush(PasswordResetToken.builder().user(user).tokenHash(hash).expiresAt(expiresAt).build());
    }

    private void saveDevice(String hash, OffsetDateTime expiresAt) {
        devices.saveAndFlush(TrustedDevice.builder().user(user).tokenHash(hash).expiresAt(expiresAt).build());
    }

    private FamilyInvite saveInvite(String hash, OffsetDateTime expiresAt) {
        return invites.saveAndFlush(FamilyInvite.builder()
                .group(group).createdBy(user).codeHash(hash).expiresAt(expiresAt).build());
    }
}
