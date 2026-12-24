package br.com.economize.postgres;

import br.com.economize.model.CategoryBudget;
import br.com.economize.model.FamilyGroup;
import br.com.economize.model.FamilyInvite;
import br.com.economize.model.FamilyMember;
import br.com.economize.model.PasswordResetToken;
import br.com.economize.model.TrustedDevice;
import br.com.economize.model.User;
import br.com.economize.model.UserMfa;
import br.com.economize.repository.CategoryBudgetRepository;
import br.com.economize.repository.FamilyGroupRepository;
import br.com.economize.repository.FamilyInviteRepository;
import br.com.economize.repository.FamilyMemberRepository;
import br.com.economize.repository.PasswordResetTokenRepository;
import br.com.economize.repository.TrustedDeviceRepository;
import br.com.economize.repository.UserMfaRepository;
import br.com.economize.security.SessionVersionService;
import br.com.economize.service.family.FamilyService;
import br.com.economize.service.family.InviteCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A purga dos vencidos disputada por duas transações: a segunda espera a trava
 * da linha, não encontra mais o vencido e segue. As duas linhas novas ficam.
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

    private final OffsetDateTime now = OffsetDateTime.now();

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
    @DisplayName("Convites da casa: as duas terminam e cada convite novo fica")
    void bothFamilyInvitesAreKept() throws Exception {
        User user = novoUsuario();
        FamilyGroup group = newHouse(user);
        saveInvite(user, group, now.minusDays(1));

        List<UUID> created = comTravaSegura(
                () -> purgeAndSaveInvite(user, group), () -> purgeAndSaveInvite(user, group));

        assertThat(idsOf("family_invites", "created_by", user)).containsExactlyInAnyOrderElementsOf(created);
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

    // --- apoio ---

    private void assertOnlyTheLastIssuedInviteIsLive(User user) throws Exception {
        FamilyService family = new FamilyService(groups, members, invites, userRepository, null, null, null, null);

        List<String> codes = comTravaSegura(() -> issueInvite(family, user), () -> issueInvite(family, user));

        assertThat(jdbc.queryForList("select code_hash from family_invites where created_by = ?",
                String.class, user.getId())).containsExactly(InviteCode.hash(codes.get(1)));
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
        return tokens.saveAndFlush(PasswordResetToken.builder()
                .user(user).tokenHash(UUID.randomUUID().toString()).expiresAt(expiresAt).build()).getId();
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
