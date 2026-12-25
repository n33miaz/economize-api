package br.com.economize.repository;

import br.com.economize.exception.ResourceNotFoundException;
import br.com.economize.model.CategoryBudget;
import br.com.economize.model.FamilyGroup;
import br.com.economize.model.FamilyInvite;
import br.com.economize.model.FamilyMember;
import br.com.economize.model.PasswordResetToken;
import br.com.economize.model.TrustedDevice;
import br.com.economize.model.User;
import br.com.economize.model.UserMfa;
import br.com.economize.security.SessionVersionService;
import br.com.economize.service.ExpiredRowsPurge;
import br.com.economize.service.PasswordService;
import br.com.economize.service.TrustedDeviceService;
import br.com.economize.service.family.FamilyService;
import br.com.economize.service.family.InviteCode;
import br.com.economize.service.mail.EmailSender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * A purga dos vencidos disputada por duas transações, no H2 da suíte. Cada uma
 * apaga o mesmo vencido e grava a própria linha nova: as duas têm de terminar.
 *
 * <p>O teste não abre transação: cada thread confirma a sua de verdade, e por
 * isso as linhas criadas são apagadas no fim. A mesma disputa contra o Postgres
 * está no {@code ExpiredPurgePostgresIT}.
 */
@DataJpaTest
@Import({ExpiredRowsPurge.class, TrustedDeviceService.class})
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
    @Autowired private BankTransactionRepository bankTransactions;
    @Autowired private UserRepository users;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ExpiredRowsPurge expiredRows;
    /** O bean, com as transações que o Spring põe em volta: é ele que o login chama. */
    @Autowired private TrustedDeviceService deviceService;
    @MockitoBean private EmailSender mail;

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
    @DisplayName("tokens de recuperação: a segunda nem espera, as duas terminam e cada token novo fica")
    void bothResetTokensAreKept() throws Exception {
        saveToken("vencido", now.minusDays(1));

        purgeWhileAnotherHolds(ExpiredRowsPurge.Table.PASSWORD_RESET_TOKENS, "password_reset_tokens",
                hash -> saveToken(hash, now.plusDays(1)));

        assertThat(tokens.findAll()).extracting(PasswordResetToken::getTokenHash)
                .containsExactlyInAnyOrder("primeira", "segunda");
    }

    @Test
    @DisplayName("aparelhos conhecidos: a segunda nem espera, as duas terminam e cada aparelho novo fica")
    void bothTrustedDevicesAreKept() throws Exception {
        saveDevice("vencido", now.minusDays(1));

        purgeWhileAnotherHolds(ExpiredRowsPurge.Table.TRUSTED_DEVICES, "trusted_devices",
                hash -> saveDevice(hash, now.plusDays(1)));

        assertThat(devices.findAll()).extracting(TrustedDevice::getTokenHash)
                .containsExactlyInAnyOrder("primeira", "segunda");
    }

    @Test
    @DisplayName("convites da casa: a segunda nem espera, as duas terminam e cada convite novo fica")
    void bothFamilyInvitesAreKept() throws Exception {
        saveInvite("vencido", now.minusDays(1));

        purgeWhileAnotherHolds(ExpiredRowsPurge.Table.FAMILY_INVITES, "family_invites",
                hash -> saveInvite(hash, now.plusDays(1)));

        assertThat(invites.findAll()).extracting(FamilyInvite::getCodeHash)
                .containsExactlyInAnyOrder("primeira", "segunda");
    }

    @Test
    @DisplayName("purga de outra conta e revogação das sessões: as duas terminam")
    void revokingSessionsSurvivesThePurge() throws Exception {
        saveDevice("vencido", now.minusDays(1));
        saveDevice("vivo", now.plusDays(1));
        SessionVersionService sessions = new SessionVersionService(users, devices);

        race(() -> deleteExpired("trusted_devices"), () -> sessions.revokeAll(user));

        assertThat(devices.findAll()).isEmpty();
        assertThat(users.findSessionVersionByEmail(user.getEmail())).contains(1);
    }

    @Test
    @DisplayName("dois pedidos de senha nova: os dois terminam e o token anterior sai")
    void bothPasswordResetsFinish() throws Exception {
        saveToken("anterior", now.plusDays(1));

        race(hash -> {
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
    @DisplayName("a casa é desfeita enquanto a purga de outra tira o convite vencido dela")
    void houseIsUndoneDuringThePurge() throws Exception {
        saveOwner();
        saveInvite("vencido", now.minusDays(1));
        FamilyService family = familyService();

        race(() -> deleteExpired("family_invites"), () -> family.delete(user.getEmail()));

        assertThat(groups.findAll()).isEmpty();
        assertThat(members.findAll()).isEmpty();
        assertThat(invites.findAll()).isEmpty();
    }

    @Test
    @DisplayName("aparelho esquecido enquanto a purga o tira: é o mesmo não encontrado")
    void forgettingAPurgedDeviceIsNotFound() {
        UUID device = saveDevice("vencido", now.minusDays(1)).getId();

        assertThatThrownBy(() -> race(
                () -> deleteExpired("trusted_devices"), () -> deviceService.forget(user.getEmail(), device)))
                .hasCauseInstanceOf(ResourceNotFoundException.class);

        assertThat(devices.findAll()).isEmpty();
    }

    @Test
    @DisplayName("aparelho conhecido entra enquanto se esquecem todos: o código é pedido, sem aviso")
    void aDeviceBeingForgottenIsNotTrusted() throws Exception {
        String secret = deviceService.remember(user, "celular", "200.1.2.3");
        AtomicReference<Boolean> trusted = new AtomicReference<>();

        // sem transação em volta, como o login chama
        raceAlone(() -> deviceService.forgetAll(user.getEmail()), () -> trusted.set(deviceService.isTrusted(user,
                new TrustedDeviceService.DeviceHint(secret, "celular", "191.9.9.9"))));

        assertThat(trusted.get()).isFalse();
        assertThat(devices.findAll()).isEmpty();
        verifyNoInteractions(mail);
    }

    @Test
    @DisplayName("o último uso do aparelho fica gravado mesmo quando o que vem depois falha")
    void theLastUseIsKeptWhenWhatFollowsFails() {
        String secret = deviceService.remember(user, "celular", "200.1.2.3");
        jdbc.update("update trusted_devices set last_used_at = ?", now.minusDays(3));
        // Error, e não Exception: o serviço engole a falha comum do aviso
        doThrow(new NoClassDefFoundError("aviso")).when(mail).sendSecurityAlert(any(), any());

        assertThatThrownBy(() -> deviceService.isTrusted(user,
                new TrustedDeviceService.DeviceHint(secret, "celular", "191.9.9.9")))
                .isInstanceOf(NoClassDefFoundError.class);

        assertThat(devices.findAll()).singleElement()
                .satisfies(device -> assertThat(device.getLastUsedAt()).isAfter(now.minusMinutes(1)));
    }

    @Test
    @DisplayName("a purga confirma sozinha: a transação de quem chama desfeita não a desfaz")
    void thePurgeIsConfirmedOnItsOwn() {
        saveDevice("vencido", now.minusDays(1));
        saveDevice("vivo", now.plusDays(1));

        tx.executeWithoutResult(status -> {
            expiredRows.purge(ExpiredRowsPurge.Table.TRUSTED_DEVICES);
            status.setRollbackOnly();
        });

        assertThat(devices.findAll()).extracting(TrustedDevice::getTokenHash).containsExactly("vivo");
    }

    @Test
    @DisplayName("redefinir com um token que outro pedido acabou de trocar: token inválido, senha intacta")
    void resettingWithAReplacedTokenIsRefused() {
        saveToken(sha256("anterior"), now.plusDays(1));
        PasswordService passwords = passwordService();

        assertThatThrownBy(() -> race(
                () -> tokens.deleteByUserIdAndUsedAtIsNull(user.getId()),
                () -> passwords.resetPassword("anterior", "nova")))
                .hasCauseInstanceOf(IllegalArgumentException.class);

        assertThat(users.findById(user.getId()).orElseThrow().getPassword()).isEqualTo("x");
    }

    @Test
    @DisplayName("o mesmo token usado duas vezes ao mesmo tempo: só a primeira senha vale")
    void aTokenResetsThePasswordOnce() {
        saveToken(sha256("token"), now.plusDays(1));
        PasswordService passwords = passwordService();

        assertThatThrownBy(() -> race(label -> passwords.resetPassword("token", label)))
                .hasCauseInstanceOf(IllegalArgumentException.class);

        assertThat(users.findById(user.getId()).orElseThrow().getPassword()).isEqualTo("hash de primeira");
        assertThat(tokens.findAll()).singleElement()
                .extracting(PasswordResetToken::getUsedAt).isNotNull();
    }

    @Test
    @DisplayName("o que foi carregado e alterado antes da purga continua gerenciado")
    void entitiesLoadedBeforeThePurgeStayManaged() {
        UUID invite = saveInvite("vivo", now.plusDays(1)).getId();

        tx.executeWithoutResult(status -> {
            User loaded = users.findById(user.getId()).orElseThrow();
            FamilyInvite loadedInvite = invites.findById(invite).orElseThrow();
            loaded.setName("Antes");
            for (ExpiredRowsPurge.Table table : ExpiredRowsPurge.Table.values()) expiredRows.purge(table);
            loadedInvite.setUsedAt(now);
        });

        assertThat(users.findById(user.getId()).orElseThrow().getName()).isEqualTo("Antes");
        assertThat(invites.findById(invite).orElseThrow().getUsedAt()).isNotNull();
    }

    // --- apoio ---

    private void assertOnlyTheLastIssuedInviteIsLive() throws Exception {
        saveOwner();
        FamilyService family = familyService();
        Map<String, String> codes = new ConcurrentHashMap<>();

        race(label -> {
            codes.put(label, family.issueInvite(user.getEmail()).code());
            invites.flush();
        });

        assertThat(invites.findAll()).extracting(FamilyInvite::getCodeHash)
                .containsExactly(InviteCode.hash(codes.get("segunda")));
    }

    private FamilyService familyService() {
        return new FamilyService(groups, members, invites, users, null, null, bankTransactions, null, expiredRows, tx);
    }

    private PasswordService passwordService() {
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(encoder.encode(any())).thenAnswer(call -> "hash de " + call.getArgument(0));
        return new PasswordService(users, tokens, encoder, mock(EmailSender.class),
                new SessionVersionService(users, devices), expiredRows, transactionManager, "http://localhost",
                Duration.ofMinutes(2));
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * A primeira transação escreve e segura a confirmação; só depois de o banco
     * mostrar a segunda parada na mesma linha é que a primeira confirma.
     */
    private void race(Consumer<String> purgeAndSave) throws Exception {
        race(() -> purgeAndSave.accept("primeira"), () -> purgeAndSave.accept("segunda"));
    }

    private void race(Runnable firstWork, Runnable secondWork) throws Exception {
        raceAlone(firstWork, () -> tx.executeWithoutResult(status -> secondWork.run()));
    }

    /** A segunda sem transação em volta: ela abre as que precisar. */
    private void raceAlone(Runnable firstWork, Runnable secondWork) throws Exception {
        CountDownLatch written = new CountDownLatch(1);
        Future<?> first = pool.submit(() -> tx.executeWithoutResult(status -> {
            firstWork.run();
            written.countDown();
            await(release);
        }));
        await(written);
        Future<?> second = pool.submit(secondWork);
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

    /** A primeira segura o vencido apagado sem confirmar: a purga da segunda o deixa para ela. */
    private void purgeWhileAnotherHolds(ExpiredRowsPurge.Table table, String tableName, Consumer<String> save)
            throws Exception {
        CountDownLatch written = new CountDownLatch(1);
        Future<?> first = pool.submit(() -> tx.executeWithoutResult(status -> {
            deleteExpired(tableName);
            save.accept("primeira");
            written.countDown();
            await(release);
        }));
        await(written);
        pool.submit(() -> {
            expiredRows.purge(table);
            save.accept("segunda");
        }).get(PATIENCE_SECONDS, TimeUnit.SECONDS);
        release.countDown();
        first.get(PATIENCE_SECONDS, TimeUnit.SECONDS);
    }

    /** O que outra transação tira da tabela, na transação de quem chama, que segura as linhas. */
    private void deleteExpired(String tableName) {
        jdbc.update("delete from " + tableName + " where expires_at < ?", now);
    }

    private void saveToken(String hash, OffsetDateTime expiresAt) {
        tokens.saveAndFlush(PasswordResetToken.builder().user(user).tokenHash(hash).expiresAt(expiresAt).build());
    }

    private void saveOwner() {
        members.save(FamilyMember.builder().group(group).user(user)
                .role(FamilyMember.Role.OWNER).shareScope(FamilyMember.ShareScope.TOTALS).build());
    }

    private TrustedDevice saveDevice(String hash, OffsetDateTime expiresAt) {
        return devices.saveAndFlush(TrustedDevice.builder().user(user).tokenHash(hash).expiresAt(expiresAt).build());
    }

    private FamilyInvite saveInvite(String hash, OffsetDateTime expiresAt) {
        return invites.saveAndFlush(FamilyInvite.builder()
                .group(group).createdBy(user).codeHash(hash).expiresAt(expiresAt).build());
    }
}
