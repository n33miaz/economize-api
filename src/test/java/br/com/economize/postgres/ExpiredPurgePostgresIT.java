package br.com.economize.postgres;

import br.com.economize.model.FamilyGroup;
import br.com.economize.model.FamilyInvite;
import br.com.economize.model.PasswordResetToken;
import br.com.economize.model.TrustedDevice;
import br.com.economize.model.User;
import br.com.economize.repository.FamilyGroupRepository;
import br.com.economize.repository.FamilyInviteRepository;
import br.com.economize.repository.PasswordResetTokenRepository;
import br.com.economize.repository.TrustedDeviceRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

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
        FamilyGroup group = tx.execute(s ->
                groups.save(FamilyGroup.builder().name("Casa").owner(user).build()));
        saveInvite(user, group, now.minusDays(1));

        List<UUID> created = comTravaSegura(
                () -> purgeAndSaveInvite(user, group), () -> purgeAndSaveInvite(user, group));

        assertThat(idsOf("family_invites", "created_by", user)).containsExactlyInAnyOrderElementsOf(created);
    }

    // --- apoio ---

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
