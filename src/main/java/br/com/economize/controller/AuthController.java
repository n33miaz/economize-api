package br.com.economize.controller;

import br.com.economize.config.ClientIpResolver;
import br.com.economize.dto.auth.AuthRequest;
import br.com.economize.dto.auth.AuthResponse;
import br.com.economize.dto.auth.ForgotPasswordRequest;
import br.com.economize.dto.auth.MfaChallengeRequest;
import br.com.economize.dto.auth.RegisterRequest;
import br.com.economize.dto.auth.ResetPasswordRequest;
import br.com.economize.exception.ResourceConflictException;
import br.com.economize.model.User;
import br.com.economize.repository.UserRepository;
import br.com.economize.security.JwtUtil;
import br.com.economize.security.SessionVersionService;
import br.com.economize.service.MfaService;
import br.com.economize.service.PasswordService;
import br.com.economize.service.TrustedDeviceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/auth")
@SuppressWarnings("null")
@Tag(name = "Autenticação", description = "Cadastro, login e recuperação de senha")
public class AuthController {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtUtil jwtUtil;
    private final PasswordService passwordService;
    private final MfaService mfaService;
    private final TrustedDeviceService deviceService;
    private final SessionVersionService sessionVersions;
    // Hash de uma senha que ninguém tem, feito pelo mesmo encoder (e, portanto,
    // com o mesmo custo) das senhas gravadas: é com ele que o login compara
    // quando não há conta
    private final String unknownAccountHash;

    public AuthController(UserRepository userRepository, PasswordEncoder passwordEncoder, JwtUtil jwtUtil,
                          PasswordService passwordService, MfaService mfaService,
                          TrustedDeviceService deviceService, SessionVersionService sessionVersions) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtUtil = jwtUtil;
        this.passwordService = passwordService;
        this.mfaService = mfaService;
        this.deviceService = deviceService;
        this.sessionVersions = sessionVersions;
        this.unknownAccountHash = passwordEncoder.encode(UUID.randomUUID().toString());
    }

    @Operation(summary = "Criar conta",
            description = "Devolve o token já pronto para uso — cadastrar e entrar são o mesmo passo. "
                    + "Responde 409 quando o e-mail já existe e 400 quando nome, e-mail ou senha não passam "
                    + "na validação (a senha tem piso de 8 caracteres, o mesmo da troca e da recuperação).")
    @PostMapping("/register")
    public Mono<ResponseEntity<AuthResponse>> register(@Valid @RequestBody RegisterRequest request) {
        return Mono.fromCallable(() -> {
            // Conta nova nasce em minúsculas; a conferência ignora a caixa e
            // os espaços em volta por causa das contas antigas, gravadas como
            // foram digitadas
            String email = request.getEmail().strip().toLowerCase(Locale.ROOT);
            if (!userRepository.findAllBySimilarEmail(email).isEmpty()) {
                throw new ResourceConflictException("Email já cadastrado");
            }

            User user = User.builder()
                    .name(request.getName())
                    .email(email)
                    .password(passwordEncoder.encode(request.getPassword()))
                    .build();

            userRepository.save(user);
            String token = jwtUtil.generateToken(user);
            return ResponseEntity.ok(new AuthResponse(token, user.getName()));

        }).subscribeOn(Schedulers.boundedElastic())
                // Só a duplicidade de e-mail vira o 409 vazio. Antes era qualquer
                // IllegalArgumentException — e o BCrypt lança essa mesma classe
                // para senha acima de 72 bytes, então o app dizia "e-mail já
                // cadastrado" para um e-mail novo. O resto segue para o handler.
                .onErrorResume(ResourceConflictException.class,
                        e -> Mono.just(ResponseEntity.status(HttpStatus.CONFLICT).build()));
    }

    @Operation(summary = "Entrar",
            description = "Com segundo fator ativo a resposta NÃO traz token: vem `mfaRequired: true` e um "
                    + "`mfaToken` de 5 minutos, que só serve para POST /auth/login/mfa. Sem segundo fator a "
                    + "resposta é a de sempre — token e nome, e nenhum campo novo. "
                    + "Com `deviceToken` de um aparelho já lembrado, o segundo passo é DISPENSADO: o código "
                    + "só é pedido em aparelho desconhecido.")
    @PostMapping("/login")
    public Mono<ResponseEntity<AuthResponse>> login(@Valid @RequestBody AuthRequest request,
                                                    ServerWebExchange exchange) {
        return Mono.fromCallable(() -> {
            User user = userRepository.findForSignIn(request.getEmail()).orElse(null);

            // A comparação roda com ou sem conta: o trabalho é o mesmo nos dois casos
            boolean passwordMatches = passwordEncoder.matches(request.getPassword(),
                    user == null ? unknownAccountHash : user.getPassword());
            if (user == null || !passwordMatches) {
                throw new IllegalArgumentException("Credenciais inválidas");
            }

            // O fator entra ANTES do carimbo de último acesso: senha certa com
            // segundo passo pendente não é acesso, e registrar como se fosse
            // apagaria justamente o sinal que denuncia o vazamento da senha.
            //
            // Aparelho já conhecido dispensa o segundo passo. Sem isso o código
            // seria pedido dez vezes por dia no celular do dono — e fator que
            // atrapalha o dono é fator que o dono desliga.
            if (mfaService.isEnabledFor(user)
                    && !deviceService.isTrusted(user, hintFrom(request, exchange))) {
                return ResponseEntity.ok(AuthResponse.challenge(jwtUtil.generateMfaChallenge(user)));
            }

            return ResponseEntity.ok(new AuthResponse(jwtUtil.generateToken(user), completeLogin(user)));

        }).subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(IllegalArgumentException.class,
                        e -> Mono.just(ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()));
    }

    @Operation(operationId = "loginMfa", summary = "Segundo passo do login",
            description = "Troca o desafio + o código (do autenticador ou de recuperação) pela sessão. "
                    + "Desafio expirado, adulterado ou código errado respondem o MESMO 401: a resposta não "
                    + "pode dizer qual das duas coisas falhou.")
    @PostMapping("/login/mfa")
    public Mono<ResponseEntity<AuthResponse>> loginMfa(@Valid @RequestBody MfaChallengeRequest request,
                                                        ServerWebExchange exchange) {
        return Mono.fromCallable(() -> {
            JwtUtil.MfaChallenge challenge = jwtUtil.parseMfaChallenge(request.mfaToken());
            if (challenge == null) throw new IllegalArgumentException("Desafio inválido");

            User user = userRepository.findByEmail(challenge.email())
                    .orElseThrow(() -> new IllegalArgumentException("Desafio inválido"));

            // Desafio de antes de uma revogação não vira sessão: quem passou pela
            // senha ANTIGA não pode completar o segundo passo depois de a vítima
            // trocá-la ou mandar sair de todos os aparelhos
            if (challenge.sessionVersion() != user.getSessionVersion()) {
                throw new IllegalArgumentException("Desafio inválido");
            }

            if (!mfaService.verify(user, request.code())) {
                throw new IllegalArgumentException("Código inválido");
            }

            // Lembrar o aparelho só depois de o código conferir: é o segundo
            // fator que autoriza a dispensa dele nas próximas vezes
            String deviceToken = request.rememberDevice()
                    ? deviceService.remember(user, request.deviceLabel(), clientIp(exchange))
                    : null;

            AuthResponse resposta = new AuthResponse(
                    jwtUtil.generateToken(user), completeLogin(user));
            resposta.setDeviceToken(deviceToken);
            return ResponseEntity.ok(resposta);

        }).subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(IllegalArgumentException.class,
                        e -> Mono.just(ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()));
    }

    private TrustedDeviceService.DeviceHint hintFrom(AuthRequest request, ServerWebExchange exchange) {
        return new TrustedDeviceService.DeviceHint(
                request.getDeviceToken(), request.getDeviceLabel(), clientIp(exchange));
    }

    /**
     * O IP de quem chamou, pelo MESMO resolvedor do limite de requisições
     * ({@link ClientIpResolver}): atrás do proxy do Render o endereço do
     * soquete é o do proxy, e o do cliente é o primeiro endereço público da
     * cadeia {@code X-Forwarded-For} lida da direita para a esquerda.
     *
     * <p>Aqui ele alimenta o AVISO de acesso de lugar novo (o hash guardado no
     * dispositivo confiável). Antes era o primeiro da lista, que é a ponta que
     * o cliente escreve: quem forjasse o cabeçalho escolhia o "lugar" de onde
     * dizia estar entrando.
     */
    private String clientIp(ServerWebExchange exchange) {
        if (exchange == null) return null;
        return ClientIpResolver.resolve(exchange.getRequest());
    }

    /** Carimba o último acesso e devolve o nome que a resposta do login leva. */
    private String completeLogin(User user) {
        // alimenta o "último acesso" da tela de informações do usuário
        user.setLastLoginAt(java.time.OffsetDateTime.now());
        userRepository.save(user);
        return user.getName();
    }

    @Operation(operationId = "forgotPassword", summary = "Solicitar recuperação de senha",
            description = "Resposta sempre neutra (202), exista ou não a conta, para impedir enumeração de e-mails.")
    @PostMapping("/forgot-password")
    public Mono<ResponseEntity<Map<String, String>>> forgotPassword(@Valid @RequestBody ForgotPasswordRequest request) {
        return Mono.fromCallable(() -> {
            passwordService.forgotPassword(request.email());
            return ResponseEntity.accepted().body(
                    Map.of("message", "Se o e-mail existir, enviaremos instruções para redefinir a senha."));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    @Operation(operationId = "resetPassword", summary = "Redefinir senha com token de recuperação",
            description = "Token inválido, expirado ou já usado retorna 400 com mensagem neutra.")
    @PostMapping("/reset-password")
    public Mono<ResponseEntity<Void>> resetPassword(@Valid @RequestBody ResetPasswordRequest request) {
        return Mono.fromCallable(() -> {
            passwordService.resetPassword(request.token(), request.newPassword());
            return ResponseEntity.noContent().<Void>build();
        }).subscribeOn(Schedulers.boundedElastic());
    }

    @Operation(operationId = "logoutAll", summary = "Sair de todos os aparelhos",
            description = "Derruba TODAS as sessões da conta, inclusive a que fez o pedido: todo token emitido "
                    + "até agora passa a responder 401, e os aparelhos lembrados voltam a pedir o código do "
                    + "segundo fator. Para continuar usando o app é preciso entrar de novo.")
    @PostMapping("/logout-all")
    public Mono<ResponseEntity<Void>> logoutAll(@AuthenticationPrincipal String email) {
        // A rota está sob /auth/**, que é pública; o SecurityConfig a exige
        // autenticada. A conferência aqui é a segunda trava, para o dia em que
        // alguém reordenar as regras de lá
        if (email == null) return Mono.just(ResponseEntity.status(HttpStatus.UNAUTHORIZED).<Void>build());
        return Mono.fromCallable(() -> {
            User user = userRepository.findByEmail(email)
                    .orElseThrow(() -> new IllegalArgumentException("Usuário não encontrado"));
            sessionVersions.revokeAll(user);
            return ResponseEntity.noContent().<Void>build();
        }).subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(IllegalArgumentException.class,
                        e -> Mono.just(ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()));
    }
}
