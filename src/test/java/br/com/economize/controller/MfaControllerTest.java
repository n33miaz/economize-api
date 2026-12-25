package br.com.economize.controller;

import br.com.economize.config.CorsConfig;
import br.com.economize.model.User;
import br.com.economize.model.UserMfa;
import br.com.economize.repository.MfaRecoveryCodeRepository;
import br.com.economize.repository.TrustedDeviceRepository;
import br.com.economize.repository.UserMfaRepository;
import br.com.economize.repository.UserRepository;
import br.com.economize.security.JwtAuthenticationFilter;
import br.com.economize.security.JwtUtil;
import br.com.economize.security.MfaSecretCipher;
import br.com.economize.security.SecurityConfig;
import br.com.economize.service.MfaService;
import br.com.economize.service.TrustedDeviceService;
import br.com.economize.service.mail.EmailSender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.WebFluxTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * As rotas do segundo fator que pedem a senha, com o serviço de verdade.
 *
 * <p>O que só aparece por HTTP: senha ausente ou errada é 400 com uma frase que
 * a pessoa entende, e nunca 401, que faria o app encerrar a sessão dela.
 */
@WebFluxTest(MfaController.class)
@Import({ CorsConfig.class, SecurityConfig.class, JwtUtil.class, JwtAuthenticationFilter.class,
        MfaService.class, MfaSecretCipher.class })
@TestPropertySource(properties = "economize.rate-limit.expensive-per-minute=3")
@DisplayName("Rotas do segundo fator que pedem a senha")
class MfaControllerTest {

    private static final String SETUP = "/api/v1/mfa/setup";
    private static final String RECOVERY_CODES = "/api/v1/mfa/recovery-codes";
    private static final String PASSWORD = "senha-da-ana";

    @Autowired
    private WebTestClient webTestClient;

    @Autowired
    private JwtUtil jwtUtil;

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private UserMfaRepository mfaRepository;

    @MockitoBean
    private MfaRecoveryCodeRepository recoveryCodeRepository;

    @MockitoBean
    private TrustedDeviceRepository deviceRepository;

    @MockitoBean
    private TrustedDeviceService deviceService;

    @MockitoBean
    private EmailSender emailSender;

    private User ana;

    @BeforeEach
    void setUp() {
        // conta nova a cada teste: o limite de senhas é por conta
        UUID id = UUID.randomUUID();
        ana = User.builder()
                .id(id)
                .name("Ana")
                .email(id + "@example.com")
                .password(new BCryptPasswordEncoder(4).encode(PASSWORD))
                .build();
        when(userRepository.findByEmail(ana.getEmail())).thenReturn(Optional.of(ana));
    }

    @ParameterizedTest
    @ValueSource(strings = { SETUP, RECOVERY_CODES })
    @DisplayName("app antigo, sem corpo: 400 dizendo que falta a senha")
    void missingBodyIsReadable(String route) {
        post(route).exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.detail").value(containsString("Informe sua senha"));

        assertNothingChanged();
    }

    @ParameterizedTest
    @ValueSource(strings = { SETUP, RECOVERY_CODES })
    @DisplayName("corpo JSON vazio ou sem o campo: a mesma resposta")
    void emptyJsonIsReadable(String route) {
        post(route).contentType(MediaType.APPLICATION_JSON).exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.detail").value(containsString("Informe sua senha"));
        post(route).contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.detail").value(containsString("Informe sua senha"));

        assertNothingChanged();
    }

    @ParameterizedTest
    @ValueSource(strings = { SETUP, RECOVERY_CODES })
    @DisplayName("senha errada é 400, e não 401")
    void wrongPasswordIsBadRequest(String route) {
        post(route).bodyValue(Map.of("password", "senha-errada")).exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.detail").isEqualTo("Senha incorreta");

        assertNothingChanged();
    }

    @Test
    @DisplayName("com a senha certa o cadastro começa")
    void rightPasswordStartsTheSetup() {
        post(SETUP).bodyValue(Map.of("password", PASSWORD)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.secret").isNotEmpty()
                .jsonPath("$.otpauthUri").isNotEmpty();
    }

    @Test
    @DisplayName("com a senha certa saem códigos novos")
    void rightPasswordRotatesTheCodes() {
        when(mfaRepository.findByUserId(ana.getId())).thenReturn(Optional.of(
                UserMfa.builder().user(ana).secretCipher("envelope-de-teste").enabled(true).build()));

        post(RECOVERY_CODES).bodyValue(Map.of("password", PASSWORD)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.codes.length()").isEqualTo(10);
    }

    @Test
    @DisplayName("passado o limite de senhas, a resposta é 429")
    void tooManyPasswordsIs429() {
        for (int i = 0; i < 3; i++) {
            post(SETUP).bodyValue(Map.of("password", "senha-errada")).exchange()
                    .expectStatus().isBadRequest();
        }

        post(SETUP).bodyValue(Map.of("password", PASSWORD)).exchange()
                .expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        assertNothingChanged();
    }

    private void assertNothingChanged() {
        verify(mfaRepository, never()).save(any());
        verify(recoveryCodeRepository, never()).deleteAllByUserId(any());
        verify(recoveryCodeRepository, never()).saveAll(any());
    }

    private WebTestClient.RequestBodySpec post(String route) {
        return webTestClient.post().uri(route)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtUtil.generateToken(ana));
    }
}
