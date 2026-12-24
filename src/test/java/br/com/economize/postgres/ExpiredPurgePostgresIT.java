package br.com.economize.postgres;

import br.com.economize.dto.family.FamilyRequests;
import br.com.economize.exception.ResourceConflictException;
import br.com.economize.exception.ResourceNotFoundException;
import br.com.economize.model.CategoryBudget;
import br.com.economize.model.FamilyGroup;
import br.com.economize.model.FamilyInvite;
import br.com.economize.model.FamilyMember;
import br.com.economize.model.PasswordResetToken;
import br.com.economize.model.TrustedDevice;
import br.com.economize.model.User;
import br.com.economize.model.UserMfa;
import br.com.economize.repository.BankTransactionRepository;
import br.com.economize.repository.CategoryBudgetRepository;
import br.com.economize.repository.FamilyGroupRepository;
import br.com.economize.repository.FamilyInviteRepository;
import br.com.economize.repository.FamilyMemberRepository;
import br.com.economize.repository.PasswordResetTokenRepository;
import br.com.economize.repository.TrustedDeviceRepository;
import br.com.economize.repository.UserMfaRepository;
import br.com.economize.security.SessionVersionService;
import br.com.economize.service.PasswordService;
import br.com.economize.service.TrustedDeviceService;
import br.com.economize.service.family.FamilyService;
import br.com.economize.service.family.FamilyTransferService;
import br.com.economize.service.family.InviteCode;
import br.com.economize.service.mail.EmailSender;
import br.com.economize.service.privacy.AccountDataEraser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * A purga dos vencidos disputada por duas transações: a segunda espera a trava
 * da linha, não encontra mais o vencido e segue. As duas linhas novas ficam.
 *
 * <p>E a ordem das travas de uma casa: emitir um convite, desfazer a casa e
 * excluir a conta do dono, com alguém entrando no meio, terminam todos.
 */
@DisplayName("Postgres: purga dos vencidos por duas transações")
class ExpiredPurgePostgresIT extends PostgresIntegrationBase {

    @Autowired
    private PasswordResetTokenRepository tokens;

    @Autowired
    private TrustedDeviceRepository devices;

    @Autowired
    private FamilyInviteRepository invites;

    @Autowired
    private FamilyGroupRepository groups;

    @Autowired
    private FamilyMemberRepository members;

    @Autowired
    private UserMfaRepository mfas;

    @Autowired
    private CategoryBudgetRepository budgets;

    @Autowired
    private BankTransactionRepository bankTransactions;

    @Autowired
    private AccountDataEraser eraser;

    private final OffsetDateTime now = OffsetDateTime.now();
    private final ExecutorService pool = Executors.newCachedThreadPool();

    @AfterEach
    void stopThreads() {
        pool.shutdownNow();
    }

    @Test
    @DisplayName("Tokens de recuperação: as duas terminam e cada token novo fica")
    void bothResetTokensAreKept() throws Exception {
        User user = novoUsuario();
        saveToken(user, now.minusDays(1));

        List<UUID> created = comTravaSegura(() -> purgeAndSaveToken(user), () -> purgeAndSaveToken(user));

        assertThat(idsOf("password_reset_tokens", "user_id", user)).containsExactlyInAnyOrderElementsOf(created);
    }

    @Test
    @DisplayName("Aparelhos conhecidos: as duas terminam e cada aparelho novo fica")
    void bothTrustedDevicesAreKept() throws Exception {
        User user = novoUsuario();
        saveDevice(user, now.minusDays(1));

        List<UUID> created = comTravaSegura(() -> purgeAndSaveDevice(user), () -> purgeAndSaveDevice(user));

        assertThat(idsOf("trusted_devices", "user_id", user)).containsExactlyInAnyOrderElementsOf(created);
    }

    @Test
    @DisplayName("Convites da casa: a segunda nem espera, as duas terminam e cada convite novo fica")
    void bothFamilyInvitesAreKept() throws Exception {
        User user = novoUsuario();
        FamilyGroup group = newHouse(user);
        saveInvite(user, group, now.minusDays(1));

        CountDownLatch written = new CountDownLatch(1);
        CountDownLatch confirm = new CountDownLatch(1);

        Future<UUID> first = pool.submit(() -> tx.execute(s -> {
            UUID created = purgeAndSaveInvite(user, group);
            written.countDown();
            hold(confirm);
            return created;
        }));
        hold(written);
        // a primeira ainda segura o vencido: a purga o deixa para ela
        UUID second = pool.submit(() -> tx.execute(s -> purgeAndSaveInvite(user, group)))
                .get(ESPERA_SEGUNDOS, TimeUnit.SECONDS);
        confirm.countDown();
        UUID held = first.get(ESPERA_SEGUNDOS, TimeUnit.SECONDS);

        assertThat(idsOf("family_invites", "created_by", user)).containsExactlyInAnyOrder(held, second);
    }

    @Test
    @DisplayName("Purga de outra conta e revogação das sessões: as duas terminam")
    void revokingSessionsSurvivesThePurge() throws Exception {
        User user = novoUsuario();
        saveDevice(user, now.minusDays(1));
        saveDevice(user, now.plusDays(1));
        SessionVersionService sessions = new SessionVersionService(userRepository, devices);

        comTravaSegura(() -> {
            devices.deleteByExpiresAtBefore(now);
            return true;
        }, () -> {
            sessions.revokeAll(user);
            return true;
        });

        assertThat(idsOf("trusted_devices", "user_id", user)).isEmpty();
        assertThat(userRepository.findSessionVersionByEmail(user.getEmail())).contains(1);
    }

    @Test
    @DisplayName("Dois pedidos de senha nova: os dois terminam e o token anterior sai")
    void bothPasswordResetsFinish() throws Exception {
        User user = novoUsuario();
        UUID previous = saveToken(user, now.plusDays(1));

        List<UUID> created = comTravaSegura(() -> replaceToken(user), () -> replaceToken(user));

        assertThat(idsOf("password_reset_tokens", "user_id", user))
                .contains(created.get(1)).doesNotContain(previous);
    }

    @Test
    @DisplayName("Duas trocas do mesmo convite: as duas terminam e o anterior sai")
    void bothInviteReplacementsFinish() throws Exception {
        User user = novoUsuario();
        FamilyGroup group = newHouse(user);
        UUID previous = saveInvite(user, group, now.plusDays(1));

        List<UUID> created = comTravaSegura(() -> replaceInvite(user, group), () -> replaceInvite(user, group));

        assertThat(idsOf("family_invites", "created_by", user))
                .contains(created.get(1)).doesNotContain(previous);
    }

    @Test
    @DisplayName("Duas emissões com um convite vivo: só o código da última fica")
    void onlyTheLastInviteStaysLive() throws Exception {
        User user = novoUsuario();
        saveInvite(user, newHouse(user), now.plusDays(1));

        assertOnlyTheLastIssuedInviteIsLive(user);
    }

    @Test
    @DisplayName("Duas emissões na casa sem convite: só o código da última fica")
    void onlyTheLastFirstInviteStaysLive() throws Exception {
        User user = novoUsuario();
        newHouse(user);

        assertOnlyTheLastIssuedInviteIsLive(user);
    }

    @Test
    @DisplayName("Segundo fator desligado duas vezes: as duas terminam")
    void bothMfaRemovalsFinish() throws Exception {
        User user = novoUsuario();
        mfas.save(UserMfa.builder().user(user).secretCipher("x").build());

        comTravaSegura(() -> removeMfa(user), () -> removeMfa(user));

        assertThat(idsOf("user_mfa", "user_id", user)).isEmpty();
    }

    @Test
    @DisplayName("Teto de categoria retirado duas vezes: as duas terminam")
    void bothBudgetRemovalsFinish() throws Exception {
        User user = novoUsuario();
        UUID category = jdbc.queryForObject("select id from categories where user_id is null limit 1", UUID.class);
        budgets.save(CategoryBudget.builder().user(user).categoryId(category).monthlyLimit(BigDecimal.TEN).build());

        comTravaSegura(() -> removeBudget(user, category), () -> removeBudget(user, category));

        assertThat(idsOf("category_budgets", "user_id", user)).isEmpty();
    }

    @Test
    @DisplayName("A casa é desfeita enquanto a purga de outra tira o convite vencido dela")
    void houseIsUndoneDuringThePurge() throws Exception {
        User user = novoUsuario();
        FamilyGroup group = newHouse(user);
        saveInvite(user, group, now.minusDays(1));

        comTravaSegura(() -> {
            invites.deleteByExpiresAtBefore(now);
            return true;
        }, () -> undo(user));

        assertHouseIsGone(group);
    }

    @Test
    @DisplayName("Aparelho esquecido enquanto a purga o tira: é o mesmo não encontrado")
    void forgettingAPurgedDeviceIsNotFound() {
        User user = novoUsuario();
        UUID device = saveDevice(user, now.minusDays(1));
        TrustedDeviceService service = new TrustedDeviceService(userRepository, devices, mock(EmailSender.class));

        assertThatThrownBy(() -> comTravaSegura(() -> {
            devices.deleteByExpiresAtBefore(now);
            return true;
        }, () -> {
            service.forget(user.getEmail(), device);
            return true;
        })).hasCauseInstanceOf(ResourceNotFoundException.class);

        assertThat(idsOf("trusted_devices", "user_id", user)).isEmpty();
    }

    @Test
    @DisplayName("Aparelho conhecido entra enquanto se esquecem todos: o código é pedido, sem aviso")
    void aDeviceBeingForgottenIsNotTrusted() throws Exception {
        User user = novoUsuario();
        EmailSender mail = mock(EmailSender.class);
        TrustedDeviceService service = new TrustedDeviceService(userRepository, devices, mail);
        String secret = tx.execute(s -> service.remember(user, "celular", "200.1.2.3"));

        List<Boolean> answers = comTravaSegura(() -> {
            service.forgetAll(user.getEmail());
            return true;
        }, () -> service.isTrusted(user, new TrustedDeviceService.DeviceHint(secret, "celular", "191.9.9.9")));

        assertThat(answers.get(1)).isFalse();
        assertThat(idsOf("trusted_devices", "user_id", user)).isEmpty();
        verifyNoInteractions(mail);
    }

    @Test
    @DisplayName("Redefinir com um token que outro pedido acabou de trocar: token inválido, senha intacta")
    void resettingWithAReplacedTokenIsRefused() {
        User user = novoUsuario();
        String token = UUID.randomUUID().toString();
        saveToken(user, sha256(token), now.plusDays(1));
        PasswordService passwords = passwordService();

        assertThatThrownBy(() -> comTravaSegura(() -> replaceToken(user), () -> {
            passwords.resetPassword(token, "nova");
            return null;
        })).hasCauseInstanceOf(IllegalArgumentException.class);

        assertThat(passwordOf(user)).isEqualTo("nao-importa");
    }

    @Test
    @DisplayName("O mesmo token usado duas vezes ao mesmo tempo: só a primeira senha vale")
    void aTokenResetsThePasswordOnce() {
        User user = novoUsuario();
        String token = UUID.randomUUID().toString();
        saveToken(user, sha256(token), now.plusDays(1));
        PasswordService passwords = passwordService();

        assertThatThrownBy(() -> comTravaSegura(() -> {
            passwords.resetPassword(token, "primeira");
            return true;
        }, () -> {
            passwords.resetPassword(token, "segunda");
            return true;
        })).hasCauseInstanceOf(IllegalArgumentException.class);

        assertThat(passwordOf(user)).isEqualTo("hash de primeira");
    }

    // --- a ordem das travas: a casa, depois os convites dela ---

    /**
     * A segunda emissão espera a casa sem ter visto o convite da primeira, e só
     * encontra esse convite depois de travar a casa. É nesse intervalo que a
     * exclusão da conta começa.
     */
    @Test
    @DisplayName("Duas emissões e a exclusão da conta do dono: as três terminam")
    void twoIssuesAndTheAccountDeletionFinish() throws Exception {
        User user = novoUsuario();
        FamilyGroup group = newHouse(user);
        CountDownLatch firstIssued = new CountDownLatch(1);
        CountDownLatch confirmFirst = new CountDownLatch(1);
        AtomicReference<Future<?>> deletion = new AtomicReference<>();

        Future<?> first = pool.submit(() -> tx.executeWithoutResult(s -> {
            issueInvite(familyService(), user);
            firstIssued.countDown();
            hold(confirmFirst);
        }));
        hold(firstIssued);
        Future<?> second = pool.submit(() -> issue(afterLockingTheHouse(
                () -> deletion.set(startUntilItWaitsOrEnds(() -> eraser.eraseAll(user.getId())))), user));
        untilItWaitsOrEnds(second);
        confirmFirst.countDown();

        finish(first);
        finish(second);
        finish(deletion.get());
        assertHouseIsGone(group);
        assertThat(userRepository.findById(user.getId())).isEmpty();
    }

    @Test
    @DisplayName("Quem marcou o convite entra, mesmo com a exclusão da conta já esperando: ela é recusada")
    void joiningWinsOverTheAccountDeletion() throws Exception {
        User owner = novoUsuario();
        User joining = novoUsuario();
        FamilyGroup group = newHouse(owner);
        String code = issue(familyService(), owner);
        AtomicReference<Future<?>> deletion = new AtomicReference<>();

        join(afterClaiming(() -> deletion.set(startUntilItWaitsOrEnds(() -> eraser.eraseAll(owner.getId())))),
                joining, code);

        assertThatThrownBy(() -> finish(deletion.get())).hasCauseInstanceOf(ResourceConflictException.class);
        assertThat(membersOf(group)).containsExactlyInAnyOrder(owner.getId(), joining.getId());
    }

    @Test
    @DisplayName("Quem tenta entrar com a conta do dono sendo excluída: o convite já não vale")
    void theAccountDeletionWinsOverJoining() {
        User owner = novoUsuario();
        User joining = novoUsuario();
        FamilyGroup group = newHouse(owner);
        String code = issue(familyService(), owner);

        assertThatThrownBy(() -> comTravaSegura(() -> {
            eraser.eraseAll(owner.getId());
            return true;
        }, () -> familyService().join(joining.getEmail(), new FamilyRequests.JoinFamily(code)) != null))
                .hasCauseInstanceOf(ResourceNotFoundException.class);

        assertHouseIsGone(group);
    }

    @Test
    @DisplayName("Quem marcou o convite entra enquanto a casa é desfeita: os dois terminam e a casa sai inteira")
    void joiningWhileTheHouseIsUndone() throws Exception {
        User owner = novoUsuario();
        User joining = novoUsuario();
        FamilyGroup group = newHouse(owner);
        String code = issue(familyService(), owner);
        AtomicReference<Future<?>> undoing = new AtomicReference<>();

        join(afterClaiming(() -> undoing.set(startUntilItWaitsOrEnds(
                () -> tx.executeWithoutResult(s -> undo(owner))))), joining, code);

        finish(undoing.get());
        assertHouseIsGone(group);
    }

    @Test
    @DisplayName("Quem tenta entrar com a casa sendo desfeita: o convite já não vale")
    void undoingTheHouseWinsOverJoining() {
        User owner = novoUsuario();
        User joining = novoUsuario();
        FamilyGroup group = newHouse(owner);
        String code = issue(familyService(), owner);

        assertThatThrownBy(() -> comTravaSegura(() -> {
            undo(owner);
            groups.flush();
            return true;
        }, () -> familyService().join(joining.getEmail(), new FamilyRequests.JoinFamily(code)) != null))
                .hasCauseInstanceOf(ResourceNotFoundException.class);

        assertHouseIsGone(group);
    }

    @Test
    @DisplayName("Emissão na casa com um vencido dela e a exclusão da conta: as duas terminam")
    void issuingWithAnExpiredInviteAndTheAccountDeletionFinish() throws Exception {
        User user = novoUsuario();
        FamilyGroup group = newHouse(user);
        saveInvite(user, group, now.minusDays(1));

        issueAgainst(user, () -> eraser.eraseAll(user.getId()));

        assertHouseIsGone(group);
    }

    @Test
    @DisplayName("Emissão na casa com um vencido dela e a casa sendo desfeita: as duas terminam")
    void issuingWithAnExpiredInviteAndUndoingTheHouseFinish() throws Exception {
        User user = novoUsuario();
        FamilyGroup group = newHouse(user);
        saveInvite(user, group, now.minusDays(1));

        issueAgainst(user, () -> tx.executeWithoutResult(s -> undo(user)));

        assertHouseIsGone(group);
    }

    @Test
    @DisplayName("Duas casas com um vencido cada: emitir em uma não espera a outra ser desfeita")
    void issuingDoesNotWaitForAnotherHouseBeingUndone() throws Exception {
        User issuing = novoUsuario();
        User undoing = novoUsuario();
        FamilyGroup kept = newHouse(issuing);
        FamilyGroup undone = newHouse(undoing);
        UUID ownExpired = saveInvite(issuing, kept, now.minusDays(1));
        saveInvite(undoing, undone, now.minusDays(1));
        CountDownLatch deleted = new CountDownLatch(1);
        CountDownLatch confirm = new CountDownLatch(1);
        Future<?> undo = pool.submit(() -> tx.executeWithoutResult(s -> {
            undo(undoing);
            groups.flush();
            deleted.countDown();
            hold(confirm);
        }));
        hold(deleted);

        try {
            Future<?> issue = startUntilItWaitsOrEnds(() -> issue(familyService(), issuing));
            assertThat(issue.isDone()).as("a emissão não espera a outra casa").isTrue();
            finish(issue);
        } finally {
            confirm.countDown();
        }

        finish(undo);
        assertHouseIsGone(undone);
        assertThat(idsOf("family_invites", "created_by", issuing)).hasSize(1).doesNotContain(ownExpired);
    }

    /** A outra ordem: a purga da emissão acontece antes de a outra casa ser desfeita. */
    @Test
    @DisplayName("Duas casas com um vencido cada: a outra é desfeita no meio da emissão e as duas terminam")
    void anotherHouseIsUndoneWhileIssuing() throws Exception {
        User issuing = novoUsuario();
        User undoing = novoUsuario();
        FamilyGroup kept = newHouse(issuing);
        FamilyGroup undone = newHouse(undoing);
        saveInvite(issuing, kept, now.minusDays(1));
        saveInvite(undoing, undone, now.minusDays(1));
        AtomicReference<Future<?>> undo = new AtomicReference<>();

        issue(afterLockingTheHouse(() -> undo.set(startUntilItWaitsOrEnds(
                () -> tx.executeWithoutResult(s -> undo(undoing))))), issuing);

        assertThat(undo.get().isDone()).as("a emissão não segura a outra").isTrue();
        finish(undo.get());
        assertHouseIsGone(undone);
        assertThat(idsOf("family_invites", "created_by", issuing)).hasSize(1);
    }

    // --- apoio ---

    private void assertOnlyTheLastIssuedInviteIsLive(User user) throws Exception {
        FamilyService family = familyService();

        List<String> codes = comTravaSegura(() -> issueInvite(family, user), () -> issueInvite(family, user));

        assertThat(jdbc.queryForList("select code_hash from family_invites where created_by = ?",
                String.class, user.getId())).containsExactly(InviteCode.hash(codes.get(1)));
    }

    private FamilyService familyService() {
        return familyService(groups, invites);
    }

    private FamilyService familyService(FamilyGroupRepository houses, FamilyInviteRepository codes) {
        return new FamilyService(houses, members, codes, userRepository, null, null, bankTransactions,
                mock(FamilyTransferService.class), tx);
    }

    /** O serviço de verdade, com uma pausa assim que a casa é travada. */
    private FamilyService afterLockingTheHouse(Runnable pause) {
        FamilyGroupRepository paused = mock(FamilyGroupRepository.class, delegatesTo(groups));
        doAnswer(call -> {
            Object house = groups.lockById(call.getArgument(0));
            pause.run();
            return house;
        }).when(paused).lockById(any());
        return familyService(paused, invites);
    }

    /** O serviço de verdade, com uma pausa entre marcar o convite e gravar o membro. */
    private FamilyService afterClaiming(Runnable pause) {
        FamilyInviteRepository paused = mock(FamilyInviteRepository.class, delegatesTo(invites));
        doAnswer(call -> {
            int claimed = invites.claim(call.getArgument(0), call.getArgument(1));
            pause.run();
            return claimed;
        }).when(paused).claim(any(), any());
        return familyService(groups, paused);
    }

    /** Emite e, logo depois da purga dos vencidos, começa a outra operação. A casa pode já não existir. */
    private void issueAgainst(User user, Runnable other) throws Exception {
        AtomicReference<Future<?>> running = new AtomicReference<>();
        FamilyInviteRepository paused = mock(FamilyInviteRepository.class, delegatesTo(invites));
        doAnswer(call -> {
            invites.deleteByExpiresAtBefore(call.getArgument(0));
            running.set(startUntilItWaitsOrEnds(other));
            return null;
        }).when(paused).deleteByExpiresAtBefore(any());

        try {
            issue(familyService(groups, paused), user);
        } catch (ResourceNotFoundException | IllegalArgumentException houseIsGone) {
            // a outra terminou antes: não há mais casa, ou conta, para convidar
        }
        finish(running.get());
    }

    private String issue(FamilyService family, User user) {
        return family.issueInvite(user.getEmail()).code();
    }

    private void join(FamilyService family, User user, String code) {
        tx.executeWithoutResult(s -> family.join(user.getEmail(), new FamilyRequests.JoinFamily(code)));
    }

    private boolean undo(User owner) {
        familyService().delete(owner.getEmail());
        return true;
    }

    private Future<?> startUntilItWaitsOrEnds(Runnable work) {
        Future<?> running = pool.submit(work);
        untilItWaitsOrEnds(running);
        return running;
    }

    private void untilItWaitsOrEnds(Future<?> running) {
        await().atMost(ESPERA_SEGUNDOS, TimeUnit.SECONDS).pollInterval(Duration.ofMillis(20))
                .until(() -> running.isDone() || Boolean.TRUE.equals(jdbc.queryForObject(
                        "select exists (select 1 from pg_stat_activity where datname = current_database() "
                                + "and wait_event_type = 'Lock')", Boolean.class)));
    }

    private static void finish(Future<?> running) throws Exception {
        running.get(ESPERA_SEGUNDOS, TimeUnit.SECONDS);
    }

    private static void hold(CountDownLatch latch) {
        try {
            assertThat(latch.await(ESPERA_SEGUNDOS, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private void assertHouseIsGone(FamilyGroup group) {
        assertThat(groups.findById(group.getId())).isEmpty();
        assertThat(membersOf(group)).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from family_invites where group_id = ?",
                Integer.class, group.getId())).isZero();
    }

    private List<UUID> membersOf(FamilyGroup group) {
        return jdbc.queryForList("select user_id from family_members where group_id = ?", UUID.class, group.getId());
    }

    private PasswordService passwordService() {
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(encoder.encode(any())).thenAnswer(call -> "hash de " + call.getArgument(0));
        return new PasswordService(userRepository, tokens, encoder, mock(EmailSender.class),
                new SessionVersionService(userRepository, devices), tx.getTransactionManager(), "http://localhost",
                Duration.ofMinutes(2));
    }

    private String passwordOf(User user) {
        return jdbc.queryForObject("select password from users where id = ?", String.class, user.getId());
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private String issueInvite(FamilyService family, User user) {
        String code = family.issueInvite(user.getEmail()).code();
        invites.flush();
        return code;
    }

    private FamilyGroup newHouse(User owner) {
        return tx.execute(s -> {
            FamilyGroup group = groups.save(FamilyGroup.builder().name("Casa").owner(owner).build());
            members.save(FamilyMember.builder().group(group).user(owner)
                    .role(FamilyMember.Role.OWNER).shareScope(FamilyMember.ShareScope.TOTALS).build());
            return group;
        });
    }

    private UUID replaceToken(User user) {
        tokens.deleteByExpiresAtBefore(now);
        tokens.deleteByUserIdAndUsedAtIsNull(user.getId());
        return saveToken(user, now.plusDays(1));
    }

    private UUID replaceInvite(User user, FamilyGroup group) {
        invites.deleteByExpiresAtBefore(now);
        invites.deleteByGroupIdAndUsedAtIsNull(group.getId());
        return saveInvite(user, group, now.plusDays(1));
    }

    private boolean removeMfa(User user) {
        mfas.deleteByUserId(user.getId());
        mfas.flush();
        return true;
    }

    private boolean removeBudget(User user, UUID category) {
        budgets.deleteByUserIdAndCategoryId(user.getId(), category);
        budgets.flush();
        return true;
    }

    private UUID purgeAndSaveToken(User user) {
        tokens.deleteByExpiresAtBefore(now);
        return saveToken(user, now.plusDays(1));
    }

    private UUID purgeAndSaveDevice(User user) {
        devices.deleteByExpiresAtBefore(now);
        return saveDevice(user, now.plusDays(1));
    }

    private UUID purgeAndSaveInvite(User user, FamilyGroup group) {
        invites.deleteByExpiresAtBefore(now);
        return saveInvite(user, group, now.plusDays(1));
    }

    private UUID saveToken(User user, OffsetDateTime expiresAt) {
        return saveToken(user, UUID.randomUUID().toString(), expiresAt);
    }

    private UUID saveToken(User user, String hash, OffsetDateTime expiresAt) {
        return tokens.saveAndFlush(PasswordResetToken.builder()
                .user(user).tokenHash(hash).expiresAt(expiresAt).build()).getId();
    }

    private UUID saveDevice(User user, OffsetDateTime expiresAt) {
        return devices.saveAndFlush(TrustedDevice.builder()
                .user(user).tokenHash(UUID.randomUUID().toString()).expiresAt(expiresAt).build()).getId();
    }

    private UUID saveInvite(User user, FamilyGroup group, OffsetDateTime expiresAt) {
        return invites.saveAndFlush(FamilyInvite.builder().group(group).createdBy(user)
                .codeHash(UUID.randomUUID().toString()).expiresAt(expiresAt).build()).getId();
    }

    private List<UUID> idsOf(String table, String ownerColumn, User user) {
        return jdbc.queryForList("select id from " + table + " where " + ownerColumn + " = ?",
                UUID.class, user.getId());
    }
}
