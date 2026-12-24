package br.com.economize.service;

import br.com.economize.model.PasswordResetToken;
import br.com.economize.model.User;
import br.com.economize.repository.PasswordResetTokenRepository;
import br.com.economize.repository.UserRepository;
import br.com.economize.security.SessionVersionService;
import br.com.economize.service.mail.EmailSender;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

@Slf4j
@Service
public class PasswordService {

    private static final Duration RESET_TOKEN_TTL = Duration.ofMinutes(30);
    private static final int RESET_TOKEN_BYTES = 32;
    // Mensagem única para hash desconhecido, expirado ou já usado: detalhar o
    // motivo daria a um atacante um oráculo sobre o estado dos tokens
    private static final String INVALID_TOKEN_MESSAGE = "Token inválido ou expirado";

    private final UserRepository userRepository;
    private final PasswordResetTokenRepository tokenRepository;
    private final PasswordEncoder passwordEncoder;
    private final EmailSender emailSender;
    private final SessionVersionService sessionVersions;
    private final SecureRandom secureRandom = new SecureRandom();
    private final String resetUrlBase;
    // Contas que receberam a mensagem de recuperação há menos de um intervalo.
    // Em memória, por instância: reiniciar a API só libera um envio a mais.
    // O valor identifica o pedido, para cada um só devolver o próprio intervalo
    private final Cache<UUID, Object> recentResets;

    @Autowired
    public PasswordService(UserRepository userRepository,
                           PasswordResetTokenRepository tokenRepository,
                           PasswordEncoder passwordEncoder,
                           EmailSender emailSender,
                           SessionVersionService sessionVersions,
                           @Value("${economize.app.reset-url-base:https://economize-web.onrender.com/reset-password}") String resetUrlBase,
                           @Value("${economize.app.reset-email-interval:2m}") Duration resetEmailInterval) {
        this(userRepository, tokenRepository, passwordEncoder, emailSender, sessionVersions, resetUrlBase,
                resetEmailInterval, Ticker.systemTicker());
    }

    /** Com o relógio na mão, para o teste não precisar esperar o intervalo. */
    PasswordService(UserRepository userRepository,
                    PasswordResetTokenRepository tokenRepository,
                    PasswordEncoder passwordEncoder,
                    EmailSender emailSender,
                    SessionVersionService sessionVersions,
                    String resetUrlBase,
                    Duration resetEmailInterval,
                    Ticker ticker) {
        this.userRepository = userRepository;
        this.tokenRepository = tokenRepository;
        this.passwordEncoder = passwordEncoder;
        this.emailSender = emailSender;
        this.sessionVersions = sessionVersions;
        this.resetUrlBase = resetUrlBase;
        this.recentResets = Caffeine.newBuilder()
                .expireAfterWrite(resetEmailInterval)
                .ticker(ticker)
                .build();
    }

    /**
     * Gera e envia o token de recuperação quando o e-mail existe. Nunca lança
     * erro nem devolve nada distinguível para e-mail inexistente: a resposta
     * ao cliente é sempre neutra (anti-enumeração de contas).
     *
     * <p>No máximo uma mensagem por conta a cada
     * {@code economize.app.reset-email-interval}: dentro dele o pedido não faz
     * nada, e o link já enviado continua valendo.
     */
    @Transactional
    public void forgotPassword(String email) {
        userRepository.findForSignIn(email).ifPresentOrElse(this::issueResetTokenOncePerInterval,
                // sem dado do usuário no log para não virar canal de enumeração
                () -> log.info("Recuperação de senha solicitada para e-mail não cadastrado; resposta neutra"));
    }

    @Transactional
    public void resetPassword(String token, String newPassword) {
        PasswordResetToken resetToken = tokenRepository.findByTokenHash(sha256Hex(token))
                .filter(t -> t.getUsedAt() == null)
                .filter(t -> t.getExpiresAt().isAfter(OffsetDateTime.now()))
                .orElseThrow(() -> new IllegalArgumentException(INVALID_TOKEN_MESSAGE));

        User user = resetToken.getUser();
        user.setPassword(passwordEncoder.encode(newPassword));
        // Redefinir por e-mail também resolve a pendência da senha provisória
        // (V21): quem chegou aqui provou o acesso à caixa de entrada e acabou
        // de escolher uma senha que só ela conhece
        user.setMustChangePassword(false);
        userRepository.save(user);

        resetToken.setUsedAt(OffsetDateTime.now());
        tokenRepository.save(resetToken);

        // Quem redefine pelo e-mail costuma estar desconfiado de alguém: todo
        // token emitido com a senha antiga cai aqui, junto com os aparelhos
        // que dispensavam o código. Vem por último para o UPDATE atômico da
        // versão não ser sobrescrito por nenhum save desta transação
        sessionVersions.revokeAll(user);
        log.info("Senha redefinida via token de recuperação para o usuário {}", user.getId());
    }

    /**
     * Troca a senha e devolve o usuário JÁ na versão de sessão nova, para quem
     * chama emitir o token que mantém a pessoa logada neste aparelho.
     */
    @Transactional
    public User changePassword(String email, String currentPassword, String newPassword) {
        User user = userRepository.findByEmail(email)
                .orElseThrow(() -> new IllegalArgumentException("Usuário não encontrado"));

        if (!passwordEncoder.matches(currentPassword, user.getPassword())) {
            throw new IllegalArgumentException("Senha atual incorreta");
        }

        user.setPassword(passwordEncoder.encode(newPassword));
        // A troca cumpre a pendencia da senha provisoria (V21): daqui em diante
        // a unica pessoa que sabe a senha e o dono da conta
        user.setMustChangePassword(false);
        userRepository.save(user);
        // Trocar a senha derruba TODAS as sessões, inclusive a de quem trocou:
        // não há como distinguir "o meu token" de "a cópia do meu token". Quem
        // trocou não é expulso porque a resposta leva um token novo, emitido
        // já na versão nova; os outros aparelhos ficam de fora
        sessionVersions.revokeAll(user);
        // A versão foi somada por UPDATE no banco e a entidade não grava a
        // coluna: relê o valor (na mesma transação) só para o token sair certo
        user.setSessionVersion(userRepository.findSessionVersionByEmail(email)
                .orElseThrow(() -> new IllegalArgumentException("Usuário não encontrado")));
        log.info("Senha alterada pelo próprio usuário {}", user.getId());
        return user;
    }

    private void issueResetTokenOncePerInterval(User user) {
        // putIfAbsent é atômico: de dois pedidos simultâneos, só um envia
        Object request = new Object();
        if (recentResets.asMap().putIfAbsent(user.getId(), request) != null) {
            log.info("Recuperação de senha repetida dentro do intervalo para o usuário {}; nada enviado",
                    user.getId());
            return;
        }
        releaseIntervalUnlessCommitted(user.getId(), request);
        boolean sent = false;
        try {
            sent = issueResetToken(user);
        } finally {
            // Mensagem que não saiu não gasta o intervalo de quem a pediu
            if (!sent) recentResets.asMap().remove(user.getId(), request);
        }
    }

    /**
     * Sem commit, o token do link enviado não existe no banco: o intervalo volta
     * para a pessoa poder pedir outro. Vale para o rollback e para o commit que
     * falhou sem o Spring saber o desfecho.
     */
    private void releaseIntervalUnlessCommitted(UUID userId, Object request) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED) recentResets.asMap().remove(userId, request);
            }
        });
    }

    /** @return se a mensagem saiu */
    private boolean issueResetToken(User user) {
        // Purga oportunista: sem job agendado no projeto, é este o momento em que
        // tokens vencidos (usados inclusive, o TTL já passou) saem da tabela —
        // sem isso ela cresceria para sempre
        tokenRepository.deleteByExpiresAtBefore(OffsetDateTime.now());

        // Um token válido por vez: pedir de novo invalida os anteriores não usados
        tokenRepository.deleteByUserIdAndUsedAtIsNull(user.getId());

        String token = generateToken();
        tokenRepository.save(PasswordResetToken.builder()
                .user(user)
                .tokenHash(sha256Hex(token))
                .expiresAt(OffsetDateTime.now().plus(RESET_TOKEN_TTL))
                .build());

        try {
            emailSender.sendPasswordResetEmail(user.getEmail(), resetUrlBase + "?token=" + token);
            return true;
        } catch (RuntimeException e) {
            // Falha no envio não pode virar 5xx só quando a conta existe:
            // isso reabriria o canal de enumeração que a resposta neutra fecha
            log.error("Falha ao enviar e-mail de recuperação de senha", e);
            return false;
        }
    }

    private String generateToken() {
        byte[] bytes = new byte[RESET_TOKEN_BYTES];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 é obrigatório em toda JVM; se faltar, o ambiente está quebrado
            throw new IllegalStateException("SHA-256 indisponível", e);
        }
    }
}
