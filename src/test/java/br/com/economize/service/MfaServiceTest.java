package br.com.economize.service;

import br.com.economize.dto.auth.MfaRecoveryCodesResponse;
import br.com.economize.dto.auth.MfaSetupResponse;
import br.com.economize.dto.auth.MfaStatusResponse;
import br.com.economize.model.User;
import br.com.economize.model.MfaRecoveryCode;
import br.com.economize.model.UserMfa;
import br.com.economize.repository.MfaRecoveryCodeRepository;
import br.com.economize.repository.TrustedDeviceRepository;
import br.com.economize.repository.UserMfaRepository;
import br.com.economize.repository.UserRepository;
import br.com.economize.security.MfaSecretCipher;
import br.com.economize.security.TotpGenerator;
import br.com.economize.service.mail.EmailSender;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionSynchronizationUtils;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.scheduler.Schedulers;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * O ciclo do segundo fator.
 *
 * <p>Os testes que mais importam aqui são os dois de "não se trancar para
 * fora": cadastro pendente NÃO exige código no login, e um código de
 * recuperação entra mesmo quando o segredo TOTP virou ilegível. Depois deles
 * vêm as duas recusas que dão sentido ao fator — replay do mesmo código e
 * reúso de um código de recuperação já gasto.
 */
@DataJpaTest
@DisplayName("Segundo fator (TOTP)")
class MfaServiceTest {

    private static final String JWT_SECRET = "chave-de-teste-longa-o-bastante-para-derivar-256-bits-aqui";
    private static final String SENHA = "senha-da-ana";
    private static final Duration PRAZO_DO_CADASTRO = Duration.ofMinutes(10);
    private static final int SENHAS_POR_MINUTO = 10;

    @Autowired
    private TestEntityManager entityManager;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private UserMfaRepository mfaRepository;

    @Autowired
    private MfaRecoveryCodeRepository recoveryCodeRepository;

    // Desligar o fator leva junto os aparelhos que só existiam para dispensá-lo
    @Autowired
    private TrustedDeviceRepository deviceRepository;

    private final EmailSender emailSender = mock(EmailSender.class);

    private MfaService service;
    private PasswordEncoder encoder;
    private RelogioDeTeste relogio;
    private User ana;

    @BeforeEach
    void setUp() {
        // Encoder de custo mínimo: o teste cria 10 hashes por lote de códigos, e
        // o custo padrão do bcrypt transformaria a suíte num minuto de espera
        encoder = new BCryptPasswordEncoder(4);
        // Parte de agora porque a hora do cadastro é carimbada pela entidade; daí
        // em diante só anda quando o teste manda
        relogio = new RelogioDeTeste(Instant.now());
        service = serviceWith(JWT_SECRET);
        ana = userRepository.save(User.builder()
                .name("Ana")
                .email("ana@example.com")
                .password(encoder.encode(SENHA))
                .build());
        entityManager.flush();
    }

    @Test
    @DisplayName("conta sem cadastro nenhum não tem fator")
    void reportsAbsent() {
        MfaStatusResponse status = service.status(ana.getEmail());

        assertThat(status.enabled()).isFalse();
        assertThat(status.pendingConfirmation()).isFalse();
        assertThat(status.recoveryCodesRemaining()).isZero();
    }

    @Test
    @DisplayName("o cadastro começado ainda NÃO vale — é o que impede trancar-se para fora")
    void setupDoesNotEnableTheFactor() {
        MfaSetupResponse setup = service.startSetup(ana.getEmail(), SENHA);

        assertThat(setup.secret()).isNotBlank();
        assertThat(setup.otpauthUri()).contains("ana%40example.com");
        // Se o setup já ativasse, quem errasse a leitura do QR levaria um login
        // pedindo um código que o aparelho dele nunca geraria
        assertThat(service.isEnabledFor(ana)).isFalse();
        MfaStatusResponse status = service.status(ana.getEmail());
        assertThat(status.enabled()).isFalse();
        assertThat(status.pendingConfirmation()).isTrue();
    }

    @Test
    @DisplayName("refazer o setup antes de confirmar troca o segredo")
    void setupCanBeRedoneWhilePending() {
        String first = service.startSetup(ana.getEmail(), SENHA).secret();
        String second = service.startSetup(ana.getEmail(), SENHA).secret();

        assertThat(second).isNotEqualTo(first);
        // o código do QR abandonado não pode mais ativar nada
        assertThatThrownBy(() -> service.activate(ana.getEmail(), codeFor(first)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(service.activate(ana.getEmail(), codeFor(second)).codes()).hasSize(10);
    }

    @Test
    @DisplayName("o primeiro código correto ativa e devolve os códigos de recuperação")
    void activateTurnsItOn() {
        String secret = service.startSetup(ana.getEmail(), SENHA).secret();

        MfaRecoveryCodesResponse codes = service.activate(ana.getEmail(), codeFor(secret));

        assertThat(service.isEnabledFor(ana)).isTrue();
        assertThat(codes.codes()).hasSize(10).doesNotHaveDuplicates();
        assertThat(codes.codes()).allSatisfy(code -> assertThat(code).hasSize(10));
        assertThat(service.status(ana.getEmail()).recoveryCodesRemaining()).isEqualTo(10);
    }

    @Test
    @DisplayName("código errado não ativa")
    void activateRejectsWrongCode() {
        service.startSetup(ana.getEmail(), SENHA);

        assertThatThrownBy(() -> service.activate(ana.getEmail(), "000000"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(service.isEnabledFor(ana)).isFalse();
    }

    @Test
    @DisplayName("ativar sem ter começado o cadastro é erro, não um fator ligado do nada")
    void activateRequiresSetup() {
        assertThatThrownBy(() -> service.activate(ana.getEmail(), "123456"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("com o fator ativo, começar outro cadastro é recusado")
    void setupRefusedWhileActive() {
        String secret = service.startSetup(ana.getEmail(), SENHA).secret();
        service.activate(ana.getEmail(), codeFor(secret));

        assertThatThrownBy(() -> service.startSetup(ana.getEmail(), SENHA))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("desligue");
    }

    @Test
    @DisplayName("o código do autenticador entra")
    void verifyAcceptsTotp() {
        String secret = activate();

        assertThat(service.verify(ana, codeFor(secret))).isTrue();
    }

    @Test
    @DisplayName("o MESMO código não entra duas vezes — replay barrado")
    void verifyBlocksReplay() {
        String secret = activate();
        String code = codeFor(secret);

        assertThat(service.verify(ana, code)).isTrue();
        // trinta segundos de vida não podem ser trinta segundos de tentativas
        assertThat(service.verify(ana, code)).isFalse();
    }

    @Test
    @DisplayName("um código de recuperação entra e é riscado")
    void verifyAcceptsRecoveryCodeOnce() {
        String secret = service.startSetup(ana.getEmail(), SENHA).secret();
        List<String> codes = service.activate(ana.getEmail(), codeFor(secret)).codes();

        assertThat(service.verify(ana, codes.get(0))).isTrue();
        assertThat(service.status(ana.getEmail()).recoveryCodesRemaining()).isEqualTo(9);
        // uso único: o papel que vazou já não abre nada
        assertThat(service.verify(ana, codes.get(0))).isFalse();
    }

    @Test
    @DisplayName("duas tentativas de consumir o mesmo código deixam só a primeira riscar a linha")
    void consumesRecoveryCodeOnlyOnceInDatabase() {
        MfaRecoveryCode code = recoveryCodeRepository.save(MfaRecoveryCode.builder()
                .user(ana).codeHash(encoder.encode("ABCDEFGHJK")).build());
        entityManager.flush();

        int primeira = recoveryCodeRepository.consumeIfUnused(code.getId(), OffsetDateTime.now(relogio));
        int segunda = recoveryCodeRepository.consumeIfUnused(code.getId(), OffsetDateTime.now(relogio));

        assertThat(primeira).isOne();
        assertThat(segunda).isZero();
        entityManager.clear();
        assertThat(recoveryCodeRepository.findById(code.getId()).orElseThrow().getUsedAt()).isNotNull();
    }

    @Test
    @DisplayName("O mesmo passo TOTP só é consumido uma vez; um passo posterior entra")
    void consumesTotpStepOnlyOnceAndAcceptsNewerStep() {
        UserMfa mfa = mfaRepository.save(UserMfa.builder()
                .user(ana).secretCipher("envelope-de-teste").enabled(true).build());
        entityManager.flush();

        int primeira = mfaRepository.consumeStepIfNewer(mfa.getId(), 100L);
        int repetida = mfaRepository.consumeStepIfNewer(mfa.getId(), 100L);
        int posterior = mfaRepository.consumeStepIfNewer(mfa.getId(), 101L);

        assertThat(primeira).isOne();
        assertThat(repetida).isZero();
        assertThat(posterior).isOne();
        entityManager.clear();
        assertThat(mfaRepository.findById(mfa.getId()).orElseThrow().getLastUsedStep()).isEqualTo(101L);
    }

    @Test
    @DisplayName("hífen e caixa no código de recuperação são cosmética")
    void recoveryCodeIsCaseAndDashInsensitive() {
        String secret = service.startSetup(ana.getEmail(), SENHA).secret();
        String code = service.activate(ana.getEmail(), codeFor(secret)).codes().get(0);

        String digitado = (code.substring(0, 5) + "-" + code.substring(5)).toLowerCase();

        assertThat(service.verify(ana, digitado)).isTrue();
    }

    @Test
    @DisplayName("com o segredo ilegível, o código de recuperação ainda entra")
    void recoveryCodeSurvivesAKeyRotation() {
        String secret = service.startSetup(ana.getEmail(), SENHA).secret();
        List<String> codes = service.activate(ana.getEmail(), codeFor(secret)).codes();

        // é o cenário do JWT_SECRET trocado: o TOTP morreu, o papel não
        MfaService depoisDaRotacao = serviceWith(JWT_SECRET + "-outro");

        assertThat(depoisDaRotacao.verify(ana, codeFor(secret))).isFalse();
        assertThat(depoisDaRotacao.verify(ana, codes.get(0))).isTrue();
    }

    @Test
    @DisplayName("fator não ativo não verifica nada")
    void verifyFailsWithoutActiveFactor() {
        assertThat(service.verify(ana, "123456")).isFalse();

        String secret = service.startSetup(ana.getEmail(), SENHA).secret();
        // pendente também não: o login desta conta ainda nem pede código
        assertThat(service.verify(ana, codeFor(secret))).isFalse();
    }

    @Test
    @DisplayName("gerar um lote novo apaga o anterior")
    void rotatingCodesInvalidatesTheOldBatch() {
        String secret = service.startSetup(ana.getEmail(), SENHA).secret();
        List<String> antigos = service.activate(ana.getEmail(), codeFor(secret)).codes();

        List<String> novos = service.rotateRecoveryCodes(ana.getEmail(), SENHA).codes();

        assertThat(novos).hasSize(10).doesNotContainAnyElementsOf(antigos);
        assertThat(service.verify(ana, antigos.get(0))).isFalse();
        assertThat(service.verify(ana, novos.get(0))).isTrue();
    }

    @Test
    @DisplayName("sem fator ativo não há lote a girar")
    void rotatingRequiresAnActiveFactor() {
        assertThatThrownBy(() -> service.rotateRecoveryCodes(ana.getEmail(), SENHA))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("desligar exige a senha e leva os códigos junto")
    void disableRequiresThePassword() {
        activate();

        assertThatThrownBy(() -> service.disable(ana.getEmail(), "senha-errada"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(service.isEnabledFor(ana)).isTrue();

        service.disable(ana.getEmail(), SENHA);
        entityManager.flush();
        entityManager.clear();

        assertThat(service.isEnabledFor(ana)).isFalse();
        assertThat(recoveryCodeRepository.countByUserIdAndUsedAtIsNull(ana.getId())).isZero();
    }

    @Test
    @DisplayName("o segredo nunca fica em claro no banco")
    void secretIsStoredEncrypted() {
        String secret = service.startSetup(ana.getEmail(), SENHA).secret();
        entityManager.flush();

        String stored = mfaRepository.findByUserId(ana.getId()).orElseThrow().getSecretCipher();

        assertThat(stored).doesNotContain(secret).startsWith("v1:");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   ", "senha-errada"})
    @DisplayName("sem a senha certa o cadastro não começa e nada é gravado")
    void setupRequiresThePassword(String senha) {
        assertThatThrownBy(() -> service.startSetup(ana.getEmail(), senha))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("enha");

        assertThat(mfaRepository.findByUserId(ana.getId())).isEmpty();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   ", "senha-errada"})
    @DisplayName("sem a senha certa um cadastro pendente guarda o segredo que já tinha")
    void refusedSetupKeepsThePendingSecret(String senha) {
        String secret = service.startSetup(ana.getEmail(), SENHA).secret();

        assertThatThrownBy(() -> service.startSetup(ana.getEmail(), senha))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(service.activate(ana.getEmail(), codeFor(secret)).codes()).hasSize(10);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   ", "senha-errada"})
    @DisplayName("sem a senha certa os códigos de recuperação continuam os mesmos")
    void rotatingRequiresThePassword(String senha) {
        String secret = service.startSetup(ana.getEmail(), SENHA).secret();
        List<String> codes = service.activate(ana.getEmail(), codeFor(secret)).codes();

        assertThatThrownBy(() -> service.rotateRecoveryCodes(ana.getEmail(), senha))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("enha");

        assertThat(service.status(ana.getEmail()).recoveryCodesRemaining()).isEqualTo(10);
        assertThat(service.verify(ana, codes.get(0))).isTrue();
    }

    @Test
    @DisplayName("cadastro vencido não ativa; refazer com a senha volta a valer")
    void expiredSetupCannotBeActivated() {
        String vencido = service.startSetup(ana.getEmail(), SENHA).secret();
        entityManager.flush();
        relogio.avancar(PRAZO_DO_CADASTRO.plusSeconds(30));

        assertThat(service.status(ana.getEmail()).pendingConfirmation()).isFalse();
        assertThatThrownBy(() -> service.activate(ana.getEmail(), codeFor(vencido)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expirou");
        assertThat(service.isEnabledFor(ana)).isFalse();
    }

    @Test
    @DisplayName("refazer o cadastro recomeça o prazo")
    void redoingTheSetupRestartsTheDeadline() {
        service.startSetup(ana.getEmail(), SENHA);
        entityManager.flush();
        UserMfa mfa = mfaRepository.findByUserId(ana.getId()).orElseThrow();
        // empurra o primeiro cadastro para trás, como se tivesse vencido
        entityManager.getEntityManager()
                .createQuery("update UserMfa m set m.updatedAt = :antes where m.id = :id")
                .setParameter("antes", OffsetDateTime.now().minusHours(1))
                .setParameter("id", mfa.getId())
                .executeUpdate();
        entityManager.clear();
        assertThat(service.status(ana.getEmail()).pendingConfirmation()).isFalse();

        String novo = service.startSetup(ana.getEmail(), SENHA).secret();
        entityManager.flush();
        entityManager.clear();

        assertThat(service.activate(ana.getEmail(), codeFor(novo)).codes()).hasSize(10);
    }

    @Test
    @DisplayName("dentro do prazo o cadastro ainda ativa")
    void setupIsValidUntilTheDeadline() {
        String secret = service.startSetup(ana.getEmail(), SENHA).secret();
        entityManager.flush();
        relogio.avancar(PRAZO_DO_CADASTRO.minusMinutes(1));

        assertThat(service.status(ana.getEmail()).pendingConfirmation()).isTrue();
        assertThat(service.activate(ana.getEmail(), codeFor(secret)).codes()).hasSize(10);
    }

    @Test
    @DisplayName("ligar, trocar os códigos e desligar avisam uma vez cada, só depois do commit")
    void eachChangeSendsOneNotice() {
        activate();
        service.rotateRecoveryCodes(ana.getEmail(), SENHA);
        service.disable(ana.getEmail(), SENHA);
        verifyNoInteractions(emailSender);

        TransactionSynchronizationUtils.triggerAfterCommit();

        ArgumentCaptor<String> avisos = ArgumentCaptor.forClass(String.class);
        verify(emailSender, times(3)).sendSecurityAlert(eq("ana@example.com"), avisos.capture());
        assertThat(avisos.getAllValues()).satisfiesExactly(
                ligado -> assertThat(ligado).contains("ativada"),
                codigos -> assertThat(codigos).contains("códigos de recuperação"),
                desligado -> assertThat(desligado).contains("desativada"));
    }

    @Test
    @DisplayName("o que não muda o fator não gera aviso")
    void nothingChangedSendsNoNotice() {
        service.startSetup(ana.getEmail(), SENHA);
        assertThatThrownBy(() -> service.activate(ana.getEmail(), "000000"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.disable(ana.getEmail(), "senha-errada"))
                .isInstanceOf(IllegalArgumentException.class);
        // só havia um cadastro pendente: nada estava ligado para ser desligado
        service.disable(ana.getEmail(), SENHA);

        TransactionSynchronizationUtils.triggerAfterCommit();

        verifyNoInteractions(emailSender);
    }

    @Test
    @DisplayName("falha no envio mantém a mudança e não põe o e-mail da pessoa no log")
    void mailFailureKeepsTheChange() {
        doThrow(new IllegalStateException("recusado: ana@example.com"))
                .when(emailSender).sendSecurityAlert(anyString(), anyString());
        Logger logger = (Logger) LoggerFactory.getLogger(MfaService.class);
        ListAppender<ILoggingEvent> linhas = new ListAppender<>();
        linhas.start();
        logger.addAppender(linhas);
        try {
            activate();
            TransactionSynchronizationUtils.triggerAfterCommit();
        } finally {
            logger.detachAppender(linhas);
        }

        verify(emailSender).sendSecurityAlert(anyString(), anyString());
        assertThat(service.isEnabledFor(ana)).isTrue();
        assertThat(service.status(ana.getEmail()).recoveryCodesRemaining()).isEqualTo(10);
        assertThat(linhas.list).anySatisfy(linha -> assertThat(linha.getLevel()).isEqualTo(Level.WARN));
        assertThat(linhas.list).allSatisfy(linha -> {
            assertThat(linha.getFormattedMessage()).doesNotContain("ana@example.com");
            assertThat(linha.getThrowableProxy()).isNull();
        });
    }

    @Test
    @DisplayName("as três operações dividem um só limite de senhas por conta, que volta com o tempo")
    void passwordChecksShareOneLimit() {
        String secret = service.startSetup(ana.getEmail(), SENHA).secret();
        service.activate(ana.getEmail(), codeFor(secret));
        for (int i = 1; i < SENHAS_POR_MINUTO; i++) {
            assertThatThrownBy(() -> service.rotateRecoveryCodes(ana.getEmail(), "senha-errada"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        // esgotado, nem a senha certa é conferida
        assertThatThrownBy(() -> service.startSetup(ana.getEmail(), SENHA)).satisfies(this::isTooManyRequests);
        assertThatThrownBy(() -> service.rotateRecoveryCodes(ana.getEmail(), SENHA))
                .satisfies(this::isTooManyRequests);
        assertThatThrownBy(() -> service.disable(ana.getEmail(), SENHA)).satisfies(this::isTooManyRequests);
        assertThat(service.isEnabledFor(ana)).isTrue();

        relogio.avancar(Duration.ofMinutes(1));
        assertThat(service.rotateRecoveryCodes(ana.getEmail(), SENHA).codes()).hasSize(10);
    }

    private void isTooManyRequests(Throwable error) {
        assertThat(error).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
    }

    private MfaService serviceWith(String jwtSecret) {
        return new MfaService(userRepository, mfaRepository, recoveryCodeRepository,
                new MfaSecretCipher(jwtSecret), deviceRepository, encoder, emailSender,
                PRAZO_DO_CADASTRO, SENHAS_POR_MINUTO, relogio, Schedulers.immediate());
    }

    /**
     * Ativa o fator e devolve o segredo. O relógio anda um passo depois de
     * ativar porque ativar CONSOME o passo atual — no uso real o login vem
     * minutos depois, e sem andar aqui todo teste de verify esbarraria na
     * proteção de replay em vez de testar o que se propõe.
     */
    private String activate() {
        String secret = service.startSetup(ana.getEmail(), SENHA).secret();
        service.activate(ana.getEmail(), codeFor(secret));
        relogio.avancarUmPasso();
        return secret;
    }

    private String codeFor(String secret) {
        return TotpGenerator.codeAt(secret, TotpGenerator.stepAt(relogio.instant()));
    }

    /** Relógio que anda quando o teste manda. */
    private static final class RelogioDeTeste extends Clock {

        private Instant agora;

        private RelogioDeTeste(Instant inicio) {
            this.agora = inicio;
        }

        void avancarUmPasso() {
            avancar(Duration.ofSeconds(TotpGenerator.STEP_SECONDS));
        }

        void avancar(Duration tempo) {
            agora = agora.plus(tempo);
        }

        @Override
        public Instant instant() {
            return agora;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    @Test
    @DisplayName("chave trocada entre o setup e a ativação é 400 pedindo para refazer, e não 500")
    void activateWithUnreadableSecretAsksToRedoSetup() {
        String secret = service.startSetup(ana.getEmail(), SENHA).secret();
        entityManager.flush();
        MfaService outraChave = serviceWith(JWT_SECRET + "-trocada");

        assertThatThrownBy(() -> outraChave.activate(ana.getEmail(), codeFor(secret)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Refaça o cadastro do autenticador");
        assertThat(service.isEnabledFor(ana)).isFalse();
    }
}
