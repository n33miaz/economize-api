package br.com.economize.service;

import br.com.economize.dto.auth.MfaRecoveryCodesResponse;
import br.com.economize.dto.auth.MfaSetupResponse;
import br.com.economize.dto.auth.MfaStatusResponse;
import br.com.economize.exception.ResourceNotFoundException;
import br.com.economize.model.MfaRecoveryCode;
import br.com.economize.model.User;
import br.com.economize.model.UserMfa;
import br.com.economize.repository.MfaRecoveryCodeRepository;
import br.com.economize.repository.TrustedDeviceRepository;
import br.com.economize.repository.UserMfaRepository;
import br.com.economize.repository.UserRepository;
import br.com.economize.security.MfaSecretCipher;
import br.com.economize.security.SecretCipher;
import br.com.economize.security.TotpGenerator;
import br.com.economize.service.mail.EmailSender;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.TimeMeter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Segundo fator por TOTP — cadastro, confirmação, verificação e desligamento.
 *
 * <p>O ciclo tem três estados, e a diferença entre os dois primeiros é o que
 * impede alguém de se trancar para fora: <b>ausente</b> (nenhuma linha),
 * <b>pendente</b> (segredo gerado, QR na tela, ainda NÃO exigido no login) e
 * <b>ativo</b> (um código já conferiu). Só o terceiro muda o login.
 *
 * <p>Refazer o cadastro enquanto pendente gera um segredo novo de propósito: é
 * o caminho de quem leu o QR num aparelho e quer refazer noutro. Com o fator já
 * ativo, o cadastro é recusado — trocar de aparelho passa por desligar (com
 * senha) e ligar de novo.
 *
 * <p>Começar o cadastro, trocar os códigos e desligar pedem a senha atual, pela
 * mesma conferência ({@link #requirePassword}). Confirmar não pede: só completa
 * um cadastro que já pediu, e que vale por pouco tempo.
 */
@Slf4j
@Service
public class MfaService {

    /**
     * Dez códigos de 10 caracteres em Base32 (50 bits cada). Dez é o número que
     * o usuário consegue guardar num papel; 50 bits é o que torna adivinhar um
     * deles indistinguível de adivinhar a senha.
     */
    private static final int RECOVERY_CODE_COUNT = 10;
    private static final int RECOVERY_CODE_CHARS = 10;

    /** Sem I, O, 0 e 1: o código é lido de um papel e digitado à mão. */
    private static final String RECOVERY_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private static final String ISSUER = "Economize!";

    private static final Duration PASSWORD_CHECK_WINDOW = Duration.ofMinutes(1);
    private static final int MAX_TRACKED_ACCOUNTS = 10_000;

    private final UserRepository userRepository;
    private final UserMfaRepository mfaRepository;
    private final MfaRecoveryCodeRepository recoveryCodeRepository;
    private final MfaSecretCipher cipher;
    private final TrustedDeviceRepository deviceRepository;
    private final PasswordEncoder passwordEncoder;
    private final SecureRandom random = new SecureRandom();

    /**
     * O relógio existe como campo porque a proteção contra replay é uma regra
     * SOBRE O TEMPO: "o mesmo código não entra duas vezes" só é demonstrável
     * fazendo o tempo andar. Em produção é sempre o do sistema.
     */
    private final Clock clock;

    private final EmailSender emailSender;
    /** Onde o aviso é enviado, fora da requisição de quem fez a mudança. */
    private final Scheduler notices;
    private final Duration setupTtl;
    private final long passwordChecksPerMinute;
    // Em memória, por instância, como os baldes do RateLimitFilter. A expiração é
    // maior que a janela: balde parado por uma janela inteira já está cheio, e
    // descartá-lo não perdoa ninguém
    private final Cache<UUID, Bucket> passwordChecks;

    // Explícito porque a classe tem DOIS construtores (o de baixo recebe o
    // relógio): com mais de um, o Spring não escolhe sozinho e o contexto nem
    // sobe — "No default constructor found"
    @Autowired
    public MfaService(UserRepository userRepository,
                      UserMfaRepository mfaRepository,
                      MfaRecoveryCodeRepository recoveryCodeRepository,
                      MfaSecretCipher cipher,
                      TrustedDeviceRepository deviceRepository,
                      PasswordEncoder passwordEncoder,
                      EmailSender emailSender,
                      @Value("${economize.mfa.setup-ttl:10m}") Duration setupTtl,
                      @Value("${economize.rate-limit.expensive-per-minute:10}") long passwordChecksPerMinute) {
        this(userRepository, mfaRepository, recoveryCodeRepository, cipher, deviceRepository,
                passwordEncoder, emailSender, setupTtl, passwordChecksPerMinute,
                Clock.systemUTC(), Schedulers.boundedElastic());
    }

    MfaService(UserRepository userRepository,
               UserMfaRepository mfaRepository,
               MfaRecoveryCodeRepository recoveryCodeRepository,
               MfaSecretCipher cipher,
               TrustedDeviceRepository deviceRepository,
               PasswordEncoder passwordEncoder,
               EmailSender emailSender,
               Duration setupTtl,
               long passwordChecksPerMinute,
               Clock clock,
               Scheduler notices) {
        this.userRepository = userRepository;
        this.mfaRepository = mfaRepository;
        this.recoveryCodeRepository = recoveryCodeRepository;
        this.cipher = cipher;
        this.deviceRepository = deviceRepository;
        this.passwordEncoder = passwordEncoder;
        this.emailSender = emailSender;
        this.setupTtl = setupTtl;
        this.passwordChecksPerMinute = passwordChecksPerMinute;
        this.clock = clock;
        this.notices = notices;
        this.passwordChecks = Caffeine.newBuilder()
                .maximumSize(MAX_TRACKED_ACCOUNTS)
                .expireAfterAccess(PASSWORD_CHECK_WINDOW.multipliedBy(2))
                .ticker(this::nanos)
                .build();
    }

    public MfaStatusResponse status(String email) {
        User user = requireUser(email);
        Optional<UserMfa> mfa = mfaRepository.findByUserId(user.getId());
        boolean enabled = mfa.map(UserMfa::isEnabled).orElse(false);
        return new MfaStatusResponse(
                enabled,
                // cadastro vencido não tem mais o que confirmar: a tela volta a
                // oferecer o começo, em vez de pedir um código que seria recusado
                mfa.isPresent() && !enabled && !isSetupExpired(mfa.get()),
                mfa.map(UserMfa::getConfirmedAt).orElse(null),
                enabled ? recoveryCodeRepository.countByUserIdAndUsedAtIsNull(user.getId()) : 0);
    }

    /**
     * Gera (ou regenera) o segredo e devolve o que a tela mostra uma única vez.
     * Enquanto não confirmado, o login segue exigindo só a senha. Exige a senha
     * atual e vale por {@code economize.mfa.setup-ttl}.
     */
    @Transactional
    public MfaSetupResponse startSetup(String email, String password) {
        User user = requireUser(email);
        requirePassword(user, password);
        UserMfa existing = mfaRepository.findByUserId(user.getId()).orElse(null);
        if (existing != null && existing.isEnabled()) {
            throw new IllegalArgumentException(
                    "O segundo fator já está ativo — desligue-o antes de cadastrar outro aparelho");
        }

        String secret = TotpGenerator.newSecret();
        String envelope = cipher.encrypt(secret, user.getId().toString());
        if (existing == null) {
            mfaRepository.save(UserMfa.builder()
                    .user(user)
                    .secretCipher(envelope)
                    .enabled(false)
                    .build());
        } else {
            // segredo novo zera o passo consumido: ele pertencia ao anterior
            existing.setSecretCipher(envelope);
            existing.setLastUsedStep(null);
            mfaRepository.save(existing);
        }
        return new MfaSetupResponse(secret, TotpGenerator.otpauthUri(ISSUER, user.getEmail(), secret));
    }

    /**
     * Confirma o cadastro com o primeiro código. É aqui que o fator passa a
     * valer — e é aqui que nascem os códigos de recuperação, que a resposta
     * mostra em claro pela única vez.
     */
    @Transactional
    public MfaRecoveryCodesResponse activate(String email, String code) {
        User user = requireUser(email);
        UserMfa mfa = mfaRepository.findByUserId(user.getId())
                .orElseThrow(() -> new IllegalArgumentException(
                        "Nenhum cadastro de segundo fator em andamento"));
        if (mfa.isEnabled()) {
            throw new IllegalArgumentException("O segundo fator já está ativo");
        }
        if (isSetupExpired(mfa)) {
            throw new IllegalArgumentException(
                    "O cadastro do segundo fator expirou. Comece de novo para gerar outro código QR");
        }
        String secret;
        try {
            secret = decrypt(mfa, user);
        } catch (SecretCipher.Unreadable e) {
            // A chave-mestra mudou entre o cadastro e a ativação: o segredo do
            // QR lido não é mais recuperável. Era 500; o caminho de volta é
            // gerar outro segredo, então a resposta diz exatamente isso
            log.warn("Segredo TOTP pendente ilegível para user={} — cadastro precisa ser refeito. {}",
                    user.getId(), e.getMessage());
            throw new IllegalArgumentException(
                    "Não foi possível confirmar o código. Refaça o cadastro do autenticador");
        }
        Long step = TotpGenerator.matchingStep(secret, code, now());
        if (step == null) {
            throw new IllegalArgumentException(
                    "Código inválido — confira o relógio do aparelho e tente de novo");
        }
        mfa.setEnabled(true);
        mfa.setConfirmedAt(OffsetDateTime.now(clock));
        mfa.setLastUsedStep(step);
        mfaRepository.save(mfa);
        List<String> codes = regenerateRecoveryCodes(user);
        log.info("Segundo fator ativado para user={}", user.getId());
        noticeAfterCommit(user, "A verificação em duas etapas da sua conta foi ativada.");
        return new MfaRecoveryCodesResponse(codes);
    }

    /**
     * Confere o código do login. Aceita o TOTP ou um código de recuperação —
     * quem perdeu o aparelho não teria outro caminho de volta.
     *
     * @return true se conferiu; o consumo (passo gasto, código riscado) já foi gravado
     */
    @Transactional
    public boolean verify(User user, String code) {
        UserMfa mfa = mfaRepository.findByUserId(user.getId()).orElse(null);
        if (mfa == null || !mfa.isEnabled()) return false;

        String secret;
        try {
            secret = decrypt(mfa, user);
        } catch (SecretCipher.Unreadable e) {
            // JWT_SECRET trocado desde o cadastro: o TOTP virou ilegível, mas os
            // códigos de recuperação são hash e não dependem de chave nenhuma —
            // é exatamente para isto que eles existem
            log.warn("Segredo TOTP ilegível para user={} — só os códigos de recuperação entram. {}",
                    user.getId(), e.getMessage());
            return consumeRecoveryCode(user, code);
        }

        Long step = TotpGenerator.matchingStep(secret, code, now());
        if (step == null) return consumeRecoveryCode(user, code);
        // Não basta comparar na entidade: duas requisições podem ler o mesmo
        // passo antes de qualquer save. O UPDATE condicional decide a corrida.
        return mfaRepository.consumeStepIfNewer(mfa.getId(), step) == 1;
    }

    /** Novo lote de códigos; o lote anterior deixa de valer. Exige a senha atual. */
    @Transactional
    public MfaRecoveryCodesResponse rotateRecoveryCodes(String email, String password) {
        User user = requireUser(email);
        requirePassword(user, password);
        UserMfa mfa = mfaRepository.findByUserId(user.getId()).orElse(null);
        if (mfa == null || !mfa.isEnabled()) {
            throw new IllegalArgumentException("O segundo fator não está ativo");
        }
        List<String> codes = regenerateRecoveryCodes(user);
        log.info("Códigos de recuperação trocados para user={}", user.getId());
        noticeAfterCommit(user, "Os códigos de recuperação da sua conta foram trocados, "
                + "e os anteriores deixaram de valer.");
        return new MfaRecoveryCodesResponse(codes);
    }

    /** Desligar exige a SENHA — ver MfaDisableRequest. */
    @Transactional
    public void disable(String email, String password) {
        User user = requireUser(email);
        requirePassword(user, password);
        boolean wasEnabled = isEnabledFor(user);
        recoveryCodeRepository.deleteAllByUserId(user.getId());
        mfaRepository.deleteByUserId(user.getId());
        // Os aparelhos conhecidos só existiam para dispensar ESTE fator: sem
        // ele, guardá-los é manter um segredo que não abre mais nada
        deviceRepository.deleteAllByUserId(user.getId());
        log.info("Segundo fator desligado para user={}", user.getId());
        if (wasEnabled) {
            noticeAfterCommit(user, "A verificação em duas etapas da sua conta foi desativada.");
        }
    }

    public boolean isEnabledFor(User user) {
        return mfaRepository.findByUserId(user.getId()).map(UserMfa::isEnabled).orElse(false);
    }

    /**
     * A conferência da senha atual, única para tudo o que muda o fator.
     *
     * <p>Recusa com {@link IllegalArgumentException}, que vira 400, e não 401: o
     * app encerra a sessão no 401, e errar a senha aqui não é sessão inválida.
     *
     * <p>O limite é o mesmo valor das rotas de senha do {@code RateLimitFilter},
     * mas por conta e somando as operações. Gasta a tentativa antes de conferir,
     * para o bcrypt também ficar dentro dele.
     */
    private void requirePassword(User user, String password) {
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException(
                    "Informe sua senha atual para continuar. Se o app não pediu a senha, atualize-o");
        }
        Bucket checks = passwordChecks.get(user.getId(), id -> newPasswordCheckBucket());
        if (!checks.tryConsume(1)) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "limite de conferências de senha do segundo fator");
        }
        if (!passwordEncoder.matches(password, user.getPassword())) {
            throw new IllegalArgumentException("Senha incorreta");
        }
    }

    private Bucket newPasswordCheckBucket() {
        return Bucket.builder()
                .withCustomTimePrecision(new TimeMeter() {
                    @Override
                    public long currentTimeNanos() {
                        return nanos();
                    }

                    @Override
                    public boolean isWallClockBased() {
                        return true;
                    }
                })
                .addLimit(Bandwidth.builder()
                        .capacity(passwordChecksPerMinute)
                        .refillGreedy(passwordChecksPerMinute, PASSWORD_CHECK_WINDOW)
                        .build())
                .build();
    }

    /**
     * O cadastro pendente passou do prazo? A hora dele é a {@code updated_at}:
     * enquanto pendente, só {@link #startSetup} grava a linha, e sempre com um
     * segredo novo.
     */
    private boolean isSetupExpired(UserMfa mfa) {
        return mfa.getUpdatedAt().toInstant().plus(setupTtl).isBefore(now());
    }

    /**
     * Avisa a pessoa por e-mail que o fator mudou. Só depois do commit, para não
     * avisar do que não aconteceu, e fora da requisição: quem acabou de ativar
     * espera por códigos que aparecem uma única vez, e um SMTP lento não pode
     * segurar essa resposta. Falha no envio não desfaz a mudança.
     */
    private void noticeAfterCommit(User user, String change) {
        UUID userId = user.getId();
        String to = user.getEmail();
        String message = change + " Se foi você, não há nada a fazer. Se não foi, troque sua senha e "
                + "revise a verificação em duas etapas em Perfil › Segurança.";
        Runnable schedule = () -> {
            try {
                notices.schedule(() -> sendNotice(userId, to, message));
            } catch (RuntimeException e) {
                logNoticeFailure(userId, e);
            }
        };
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            schedule.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                schedule.run();
            }
        });
    }

    private void sendNotice(UUID userId, String to, String message) {
        try {
            emailSender.sendSecurityAlert(to, message);
        } catch (RuntimeException e) {
            logNoticeFailure(userId, e);
        }
    }

    /** Só o tipo do erro: a mensagem do servidor de e-mail pode repetir o destinatário. */
    private static void logNoticeFailure(UUID userId, RuntimeException e) {
        log.warn("Aviso de mudança no segundo fator não enviado para user={} ({})",
                userId, e.getClass().getSimpleName());
    }

    private List<String> regenerateRecoveryCodes(User user) {
        recoveryCodeRepository.deleteAllByUserId(user.getId());
        List<String> plain = new ArrayList<>(RECOVERY_CODE_COUNT);
        List<MfaRecoveryCode> rows = new ArrayList<>(RECOVERY_CODE_COUNT);
        for (int i = 0; i < RECOVERY_CODE_COUNT; i++) {
            String code = randomRecoveryCode();
            plain.add(code);
            rows.add(MfaRecoveryCode.builder()
                    .user(user)
                    .codeHash(passwordEncoder.encode(normalize(code)))
                    .build());
        }
        recoveryCodeRepository.saveAll(rows);
        return plain;
    }

    private boolean consumeRecoveryCode(User user, String code) {
        String normalized = normalize(code);
        // 10 caracteres é o formato; qualquer outro tamanho nem chega a custar
        // um bcrypt — e o custo do bcrypt é justamente o que um atacante mediria
        if (normalized.length() != RECOVERY_CODE_CHARS) return false;
        for (MfaRecoveryCode candidate : recoveryCodeRepository.findAllByUserIdAndUsedAtIsNull(user.getId())) {
            if (passwordEncoder.matches(normalized, candidate.getCodeHash())) {
                // bcrypt só identifica o hash; o UPDATE condicional decide o
                // uso único quando duas abas chegam ao mesmo tempo.
                if (recoveryCodeRepository.consumeIfUnused(candidate.getId(), OffsetDateTime.now(clock)) != 1) {
                    continue;
                }
                log.info("Entrada por código de recuperação para user={} — restam {}",
                        user.getId(),
                        recoveryCodeRepository.countByUserIdAndUsedAtIsNull(user.getId()));
                return true;
            }
        }
        return false;
    }

    /** Hífen e caixa são cosmética da tela: o mesmo código vale nos dois jeitos. */
    private static String normalize(String code) {
        return code == null ? "" : code.replaceAll("[\\s-]", "").toUpperCase();
    }

    private String randomRecoveryCode() {
        StringBuilder out = new StringBuilder(RECOVERY_CODE_CHARS);
        for (int i = 0; i < RECOVERY_CODE_CHARS; i++) {
            out.append(RECOVERY_ALPHABET.charAt(random.nextInt(RECOVERY_ALPHABET.length())));
        }
        return out.toString();
    }

    private String decrypt(UserMfa mfa, User user) {
        return cipher.decrypt(mfa.getSecretCipher(), user.getId().toString());
    }

    private Instant now() {
        return clock.instant();
    }

    private long nanos() {
        Instant now = now();
        return TimeUnit.SECONDS.toNanos(now.getEpochSecond()) + now.getNano();
    }

    private User requireUser(String email) {
        return userRepository.findByEmail(email)
                .orElseThrow(() -> new ResourceNotFoundException("Usuário não encontrado"));
    }
}
