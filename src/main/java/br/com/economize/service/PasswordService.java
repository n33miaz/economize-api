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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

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
    private final ExpiredRowsPurge expiredRows;
    private final TransactionTemplate transaction;
    // Onde a recuperação roda, fora da requisição de quem pediu
    private final Scheduler recoveries;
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
                           ExpiredRowsPurge expiredRows,
                           PlatformTransactionManager transactionManager,
                           @Value("${economize.app.reset-url-base:https://economize-web.onrender.com/reset-password}") String resetUrlBase,
                           @Value("${economize.app.reset-email-interval:2m}") Duration resetEmailInterval) {
        this(userRepository, tokenRepository, passwordEncoder, emailSender, sessionVersions, expiredRows,
                transactionManager, resetUrlBase, resetEmailInterval, Ticker.systemTicker(),
                Schedulers.boundedElastic());
    }

    /** Com o relógio e o agendador na mão, para o teste não precisar esperar. */
    PasswordService(UserRepository userRepository,
                    PasswordResetTokenRepository tokenRepository,
                    PasswordEncoder passwordEncoder,
                    EmailSender emailSender,
                    SessionVersionService sessionVersions,
                    ExpiredRowsPurge expiredRows,
                    PlatformTransactionManager transactionManager,
                    String resetUrlBase,
                    Duration resetEmailInterval,
                    Ticker ticker,
                    Scheduler recoveries) {
        this.userRepository = userRepository;
        this.tokenRepository = tokenRepository;
        this.passwordEncoder = passwordEncoder;
        this.emailSender = emailSender;
        this.sessionVersions = sessionVersions;
        this.expiredRows = expiredRows;
        this.transaction = new TransactionTemplate(transactionManager);
        this.recoveries = recoveries;
        this.resetUrlBase = resetUrlBase;
        this.recentResets = Caffeine.newBuilder()
                .expireAfterWrite(resetEmailInterval)
                .ticker(ticker)
                .build();
    }

    /**
     * Agenda a recuperação e volta na hora. A requisição faz o mesmo para
     * qualquer e-mail: a consulta da conta, o token e a mensagem ficam para
     * depois dela, e a resposta ao cliente é sempre neutra (anti-enumeração de
     * contas).
     *
     * <p>No máximo uma mensagem por conta a cada
     * {@code economize.app.reset-email-interval}: dentro dele o pedido não faz
     * nada, e o link já enviado continua valendo.
     */
    public void forgotPassword(String email) {
        recoveries.schedule(() -> recover(email));
    }

    private void recover(String email) {
        try {
            userRepository.findForSignIn(email).ifPresentOrElse(this::sendResetLinkOncePerInterval,
                    PasswordService::logUnknownAccount);
        } catch (RuntimeException e) {
            // Só o tipo: a mensagem do servidor de e-mail pode repetir o destinatário
            log.error("Falha na recuperação de senha ({})", e.getClass().getSimpleName());
        }
    }

    private static void logUnknownAccount() {
        // sem dado do usuário no log para não virar canal de enumeração
        log.info("Recuperação de senha solicitada para e-mail não cadastrado; resposta neutra");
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

        // UPDATE condicional, não um set + save: se outro pedido usou, trocou ou
        // purgou o token depois da leitura acima, a resposta é a de token
        // inválido e a senha não muda (a exceção desfaz a transação)
        if (tokenRepository.claim(resetToken.getId(), OffsetDateTime.now()) != 1) {
            throw new IllegalArgumentException(INVALID_TOKEN_MESSAGE);
        }

        // Quem redefine pelo e-mail costuma estar desconfiado de alguém: todo
        // token emitido com a senha antiga cai aqui, junto com os aparelhos
        // que dispensavam o código. Vem por último para o UPDATE atômico da
        // versão não ser sobrescrito por nenhum save desta transação
        sessionVersions.revokeAll(user);
        releaseIntervalAfterCommit(user.getId());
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

    private void sendResetLinkOncePerInterval(User user) {
        // putIfAbsent é atômico: de dois pedidos simultâneos, só um envia
        Object request = new Object();
        if (recentResets.asMap().putIfAbsent(user.getId(), request) != null) {
            log.info("Recuperação de senha repetida dentro do intervalo para o usuário {}; nada enviado",
                    user.getId());
            return;
        }
        boolean sent = false;
        try {
            // Antes e fora da transação: a purga tira tokens de outras contas
            expiredRows.purge(ExpiredRowsPurge.Table.PASSWORD_RESET_TOKENS);
            // A mensagem só sai com o token já confirmado no banco: o link vale
            // desde que chega, e o SMTP não segura a transação
            String token = transaction.execute(status -> issueResetToken(user));
            if (token == null) {
                logUnknownAccount();
                return;
            }
            emailSender.sendPasswordResetEmail(user.getEmail(), resetUrlBase + "?token=" + token);
            sent = true;
        } finally {
            // Mensagem que não saiu não gasta o intervalo de quem a pediu
            if (!sent) recentResets.asMap().remove(user.getId(), request);
        }
    }

    /**
     * O link enviado já cumpriu o papel dele: quem redefiniu a senha e pede
     * outro recebe um novo. Só depois do commit, porque sem ele o link anterior
     * continua valendo.
     */
    private void releaseIntervalAfterCommit(UUID userId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            recentResets.invalidate(userId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                recentResets.invalidate(userId);
            }
        });
    }

    /**
     * A conta é travada antes de qualquer token dela, a mesma ordem da exclusão
     * da conta: as duas ao mesmo tempo vão uma de cada vez.
     *
     * @return o token em claro, que só existe no link; nulo se a conta foi
     *         excluída depois de lida, e aí o pedido é o de um e-mail sem conta
     */
    private String issueResetToken(User user) {
        if (tokenRepository.lockOwner(user.getId()).isEmpty()) return null;

        // Um token válido por vez: pedir de novo invalida os anteriores não usados
        tokenRepository.deleteByUserIdAndUsedAtIsNull(user.getId());

        String token = generateToken();
        tokenRepository.save(PasswordResetToken.builder()
                .user(user)
                .tokenHash(sha256Hex(token))
                .expiresAt(OffsetDateTime.now().plus(RESET_TOKEN_TTL))
                .build());
        return token;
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
