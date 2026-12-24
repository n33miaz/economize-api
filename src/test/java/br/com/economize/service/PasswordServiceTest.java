package br.com.economize.service;

import br.com.economize.controller.AuthController;
import br.com.economize.model.PasswordResetToken;
import br.com.economize.model.User;
import br.com.economize.repository.PasswordResetTokenRepository;
import br.com.economize.repository.UserRepository;
import br.com.economize.security.SessionVersionService;
import br.com.economize.service.mail.EmailSender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PasswordServiceTest {

    private static final String EMAIL = "ana@economize.dev";
    private static final String RESET_URL_BASE = "https://app.test/reset-password";

    private static final Duration INTERVAL = Duration.ofMinutes(2);

    /** Relógio do intervalo entre recuperações, em nanossegundos. */
    private final AtomicLong now = new AtomicLong();

    @Mock
    private UserRepository userRepository;

    @Mock
    private PasswordResetTokenRepository tokenRepository;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private EmailSender emailSender;

    @Mock
    private SessionVersionService sessionVersions;

    private PasswordService service;

    private final User user = User.builder()
            .id(UUID.randomUUID()).name("Ana").email(EMAIL).password("$2a$10$hashAtual").build();

    @BeforeEach
    void setUp() {
        service = new PasswordService(userRepository, tokenRepository, passwordEncoder, emailSender, sessionVersions,
                RESET_URL_BASE, INTERVAL, () -> now.get());
    }

    @Test
    @DisplayName("forgot-password: gera token aleatório, persiste só o SHA-256 e envia o link por e-mail")
    void forgotPasswordGeneratesTokenAndPersistsOnlyHash() {
        when(userRepository.findForSignIn(EMAIL)).thenReturn(Optional.of(user));
        when(tokenRepository.save(any(PasswordResetToken.class))).thenAnswer(inv -> inv.getArgument(0));

        service.forgotPassword(EMAIL);

        ArgumentCaptor<PasswordResetToken> tokenCaptor = ArgumentCaptor.forClass(PasswordResetToken.class);
        verify(tokenRepository).save(tokenCaptor.capture());
        ArgumentCaptor<String> linkCaptor = ArgumentCaptor.forClass(String.class);
        verify(emailSender).sendPasswordResetEmail(eq(EMAIL), linkCaptor.capture());

        PasswordResetToken saved = tokenCaptor.getValue();
        String link = linkCaptor.getValue();
        assertThat(link).startsWith(RESET_URL_BASE + "?token=");
        String rawToken = link.substring((RESET_URL_BASE + "?token=").length());

        // 32 bytes em base64url sem padding = 43 caracteres
        assertThat(rawToken).hasSize(43);
        assertThat(saved.getTokenHash()).hasSize(64).matches("[0-9a-f]{64}").isNotEqualTo(rawToken);
        assertThat(saved.getTokenHash()).isEqualTo(PasswordService.sha256Hex(rawToken));
        assertThat(saved.getUser()).isEqualTo(user);
        assertThat(saved.getUsedAt()).isNull();
        assertThat(saved.getExpiresAt()).isBetween(
                OffsetDateTime.now().plusMinutes(29), OffsetDateTime.now().plusMinutes(31));
    }

    @Test
    @DisplayName("forgot-password: invalida tokens anteriores não usados do mesmo usuário")
    void forgotPasswordInvalidatesPreviousUnusedTokens() {
        when(userRepository.findForSignIn(EMAIL)).thenReturn(Optional.of(user));
        when(tokenRepository.save(any(PasswordResetToken.class))).thenAnswer(inv -> inv.getArgument(0));

        service.forgotPassword(EMAIL);

        verify(tokenRepository).deleteByUserIdAndUsedAtIsNull(user.getId());
    }

    @Test
    @DisplayName("forgot-password: e-mail inexistente não gera token, não envia e-mail e não lança erro")
    void forgotPasswordIsNeutralForUnknownEmail() {
        when(userRepository.findForSignIn("nao-existe@economize.dev")).thenReturn(Optional.empty());

        service.forgotPassword("nao-existe@economize.dev");

        verify(tokenRepository, never()).save(any());
        verify(tokenRepository, never()).deleteByUserIdAndUsedAtIsNull(any());
        verify(emailSender, never()).sendPasswordResetEmail(anyString(), anyString());
    }

    @Test
    @DisplayName("forgot-password: segundo pedido dentro do intervalo não envia nada e responde o mesmo 202")
    void forgotPasswordSendsOneMessagePerInterval() {
        when(userRepository.findForSignIn(EMAIL)).thenReturn(Optional.of(user));
        WebTestClient client = WebTestClient.bindToController(new AuthController(
                userRepository, passwordEncoder, null, service, null, null, sessionVersions)).build();

        String first = askForReset(client);
        now.addAndGet(INTERVAL.minusSeconds(1).toNanos());
        String second = askForReset(client);

        assertThat(second).isEqualTo(first);
        verify(emailSender, times(1)).sendPasswordResetEmail(eq(EMAIL), anyString());
        // o link que já está na caixa de entrada continua valendo
        verify(tokenRepository, times(1)).deleteByUserIdAndUsedAtIsNull(user.getId());
        verify(tokenRepository, times(1)).save(any());
    }

    private String askForReset(WebTestClient client) {
        return client.post().uri("/api/v1/auth/forgot-password")
                .bodyValue(Map.of("email", EMAIL))
                .exchange()
                .expectStatus().isAccepted()
                .expectBody(String.class).returnResult().getResponseBody();
    }

    @Test
    @DisplayName("forgot-password: passado o intervalo, um novo pedido envia de novo")
    void forgotPasswordSendsAgainAfterTheInterval() {
        when(userRepository.findForSignIn(EMAIL)).thenReturn(Optional.of(user));

        service.forgotPassword(EMAIL);
        now.addAndGet(INTERVAL.toNanos());
        service.forgotPassword(EMAIL);

        verify(emailSender, times(2)).sendPasswordResetEmail(eq(EMAIL), anyString());
    }

    @Test
    @DisplayName("forgot-password: o intervalo é por conta, uma não segura a outra")
    void forgotPasswordIntervalIsPerAccount() {
        User other = User.builder().id(UUID.randomUUID()).name("Bia").email("bia@economize.dev").build();
        when(userRepository.findForSignIn(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.findForSignIn(other.getEmail())).thenReturn(Optional.of(other));

        service.forgotPassword(EMAIL);
        service.forgotPassword(other.getEmail());

        verify(emailSender).sendPasswordResetEmail(eq(EMAIL), anyString());
        verify(emailSender).sendPasswordResetEmail(eq(other.getEmail()), anyString());
    }

    @Test
    @DisplayName("forgot-password: envio que falhou não gasta o intervalo")
    void forgotPasswordCanRetryAfterAFailedDelivery() {
        when(userRepository.findForSignIn(EMAIL)).thenReturn(Optional.of(user));
        doThrow(new IllegalStateException("smtp fora do ar")).doNothing()
                .when(emailSender).sendPasswordResetEmail(anyString(), anyString());

        service.forgotPassword(EMAIL);
        service.forgotPassword(EMAIL);

        verify(emailSender, times(2)).sendPasswordResetEmail(eq(EMAIL), anyString());
    }

    @Test
    @DisplayName("forgot-password: transação desfeita devolve o intervalo")
    void forgotPasswordGivesTheIntervalBackOnRollback() {
        when(userRepository.findForSignIn(EMAIL)).thenReturn(Optional.of(user));
        TransactionTemplate tx = new TransactionTemplate(new FakeTransactions(false));

        tx.executeWithoutResult(status -> {
            service.forgotPassword(EMAIL);
            status.setRollbackOnly();
        });
        // o link da primeira mensagem não foi gravado: a pessoa pode pedir outro
        tx.executeWithoutResult(status -> service.forgotPassword(EMAIL));

        verify(emailSender, times(2)).sendPasswordResetEmail(eq(EMAIL), anyString());
    }

    @Test
    @DisplayName("forgot-password: commit que falhou devolve o intervalo")
    void forgotPasswordGivesTheIntervalBackWhenTheCommitFails() {
        when(userRepository.findForSignIn(EMAIL)).thenReturn(Optional.of(user));

        assertThatThrownBy(() -> new TransactionTemplate(new FakeTransactions(true))
                .executeWithoutResult(status -> service.forgotPassword(EMAIL)))
                .isInstanceOf(TransactionSystemException.class);
        service.forgotPassword(EMAIL);

        verify(emailSender, times(2)).sendPasswordResetEmail(eq(EMAIL), anyString());
    }

    @Test
    @DisplayName("forgot-password: transação confirmada mantém o intervalo")
    void forgotPasswordKeepsTheIntervalAfterCommit() {
        when(userRepository.findForSignIn(EMAIL)).thenReturn(Optional.of(user));
        TransactionTemplate tx = new TransactionTemplate(new FakeTransactions(false));

        tx.executeWithoutResult(status -> service.forgotPassword(EMAIL));
        tx.executeWithoutResult(status -> service.forgotPassword(EMAIL));

        verify(emailSender, times(1)).sendPasswordResetEmail(eq(EMAIL), anyString());
    }

    /** O ciclo de transação do Spring de verdade, sem banco; o commit pode falhar. */
    private static class FakeTransactions extends AbstractPlatformTransactionManager {

        private final boolean failOnCommit;

        FakeTransactions(boolean failOnCommit) {
            this.failOnCommit = failOnCommit;
        }

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            // nada a abrir: só o ciclo interessa
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            if (failOnCommit) throw new TransactionSystemException("commit falhou");
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            // nada a desfazer
        }
    }

    @Test
    @DisplayName("reset-password: token válido troca a senha com BCrypt e marca used_at")
    void resetPasswordUpdatesPasswordAndMarksTokenUsed() {
        String rawToken = "token-valido";
        PasswordResetToken resetToken = PasswordResetToken.builder()
                .id(UUID.randomUUID()).user(user)
                .tokenHash(PasswordService.sha256Hex(rawToken))
                .expiresAt(OffsetDateTime.now().plusMinutes(10))
                .build();
        when(tokenRepository.findByTokenHash(PasswordService.sha256Hex(rawToken)))
                .thenReturn(Optional.of(resetToken));
        when(passwordEncoder.encode("NovaSenha123")).thenReturn("$2a$10$novoHash");

        service.resetPassword(rawToken, "NovaSenha123");

        assertThat(user.getPassword()).isEqualTo("$2a$10$novoHash");
        assertThat(resetToken.getUsedAt()).isNotNull();
        verify(userRepository).save(user);
        verify(tokenRepository).save(resetToken);
        // redefinir pelo e-mail derruba as sessões emitidas com a senha antiga
        verify(sessionVersions).revokeAll(user);
    }

    @Test
    @DisplayName("reset-password: token expirado é rejeitado com mensagem neutra")
    void resetPasswordRejectsExpiredToken() {
        String rawToken = "token-expirado";
        PasswordResetToken resetToken = PasswordResetToken.builder()
                .id(UUID.randomUUID()).user(user)
                .tokenHash(PasswordService.sha256Hex(rawToken))
                .expiresAt(OffsetDateTime.now().minusMinutes(1))
                .build();
        when(tokenRepository.findByTokenHash(PasswordService.sha256Hex(rawToken)))
                .thenReturn(Optional.of(resetToken));

        assertThatThrownBy(() -> service.resetPassword(rawToken, "NovaSenha123"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Token inválido ou expirado");
        verify(userRepository, never()).save(any());
    }

    @Test
    @DisplayName("reset-password: token já usado não pode ser reutilizado")
    void resetPasswordRejectsAlreadyUsedToken() {
        String rawToken = "token-usado";
        PasswordResetToken resetToken = PasswordResetToken.builder()
                .id(UUID.randomUUID()).user(user)
                .tokenHash(PasswordService.sha256Hex(rawToken))
                .expiresAt(OffsetDateTime.now().plusMinutes(10))
                .usedAt(OffsetDateTime.now().minusMinutes(5))
                .build();
        when(tokenRepository.findByTokenHash(PasswordService.sha256Hex(rawToken)))
                .thenReturn(Optional.of(resetToken));

        assertThatThrownBy(() -> service.resetPassword(rawToken, "NovaSenha123"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Token inválido ou expirado");
        verify(userRepository, never()).save(any());
    }

    @Test
    @DisplayName("reset-password: token desconhecido é rejeitado com a mesma mensagem neutra")
    void resetPasswordRejectsUnknownToken() {
        when(tokenRepository.findByTokenHash(anyString())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.resetPassword("nao-existe", "NovaSenha123"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Token inválido ou expirado");
        verify(userRepository, never()).save(any());
    }

    @Test
    @DisplayName("change-password: senha atual incorreta é rejeitada sem alterar nada")
    void changePasswordRejectsWrongCurrentPassword() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("errada", user.getPassword())).thenReturn(false);

        assertThatThrownBy(() -> service.changePassword(EMAIL, "errada", "NovaSenha123"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Senha atual incorreta");
        verify(userRepository, never()).save(any());
    }

    @Test
    @DisplayName("change-password: senha atual correta troca a senha com BCrypt")
    void changePasswordUpdatesPasswordWhenCurrentMatches() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("SenhaAtual1", "$2a$10$hashAtual")).thenReturn(true);
        when(passwordEncoder.encode("NovaSenha123")).thenReturn("$2a$10$novoHash");
        // a versão que o UPDATE da revogação deixou no banco
        when(userRepository.findSessionVersionByEmail(EMAIL)).thenReturn(Optional.of(1));

        User changed = service.changePassword(EMAIL, "SenhaAtual1", "NovaSenha123");

        // o usuário devolvido já está na versão nova: é dela que sai o token da resposta
        assertThat(changed.getSessionVersion()).isEqualTo(1);
        assertThat(user.getPassword()).isEqualTo("$2a$10$novoHash");
        verify(userRepository).save(user);
        // trocar a senha derruba as sessões emitidas com a antiga
        verify(sessionVersions).revokeAll(user);
    }

    @Test
    @DisplayName("change-password: senha atual errada não derruba sessão nenhuma")
    void changePasswordWithWrongCurrentDoesNotRevoke() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("errada", user.getPassword())).thenReturn(false);

        assertThatThrownBy(() -> service.changePassword(EMAIL, "errada", "NovaSenha123"))
                .isInstanceOf(IllegalArgumentException.class);
        verify(sessionVersions, never()).revokeAll(any());
    }
}
