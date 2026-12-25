package br.com.economize.security;

import br.com.economize.model.User;
import br.com.economize.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Conta cujo e-mail foi gravado com espaço em volta, com a aplicação inteira:
 * consulta, token e filtro de verdade. Cada teste usa um e-mail próprio porque
 * o banco em memória é compartilhado entre os testes do mesmo contexto.
 */
@AutoConfigureWebTestClient
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Conta gravada com espaço em volta do e-mail")
class StoredEmailWithSpacesTest {

    private static final String PASSWORD = "senha-da-ana-123";

    @Autowired
    private WebTestClient client;

    @Autowired
    private UserRepository users;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JdbcTemplate jdbc;

    private final String email = "ana-" + UUID.randomUUID() + "@economize.test";

    private User storeWithSpace() {
        return users.save(User.builder().name("Ana").email(email + " ")
                .password(passwordEncoder.encode(PASSWORD)).build());
    }

    private WebTestClient.ResponseSpec post(String route, Map<String, String> body) {
        return client.post().uri("/api/v1/auth/" + route)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchange();
    }

    @Test
    @DisplayName("entra, e o token abre a API")
    void signsInAndTheTokenWorks() {
        storeWithSpace();

        Map<?, ?> body = post("login", Map.of("email", email, "password", PASSWORD))
                .expectStatus().isOk()
                .expectBody(Map.class).returnResult().getResponseBody();

        client.get().uri("/api/v1/users/me")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + body.get("token"))
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    @DisplayName("pede a recuperação de senha e o link é gerado")
    void asksForPasswordRecovery() {
        User ana = storeWithSpace();

        post("forgot-password", Map.of("email", email)).expectStatus().isAccepted();

        // o token nasce fora da requisição, logo depois da resposta
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("select count(*) from password_reset_tokens where user_id = ?",
                        Integer.class, ana.getId())).isEqualTo(1));
    }

    @Test
    @DisplayName("o cadastro com o mesmo e-mail responde 409")
    void registrationAnswers409() {
        storeWithSpace();

        post("register", Map.of("name", "Ana", "email", email, "password", PASSWORD))
                .expectStatus().isEqualTo(409);
    }
}
