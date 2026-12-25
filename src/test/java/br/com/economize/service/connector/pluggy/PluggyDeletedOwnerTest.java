package br.com.economize.service.connector.pluggy;

import br.com.economize.model.User;
import br.com.economize.repository.PluggyItemRepository;
import br.com.economize.repository.UserRepository;
import br.com.economize.security.JwtUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A conta some enquanto o Pluggy ainda responde sobre o item: a conexão já não
 * tem onde ser gravada, e ninguém mais teria o id para revogá-la depois.
 *
 * <p>A outra janela, a do registro no meio da transação que apaga, depende da
 * trava de linha do Postgres e está no {@code AccountErasePostgresIT}.
 */
@AutoConfigureWebTestClient
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "economize.pluggy.enabled=true",
        "economize.pluggy.item-ids=" + PluggyDeletedOwnerTest.ENV_ITEM,
        "economize.pluggy.owner-email=" + PluggyDeletedOwnerTest.ENV_OWNER
})
@DisplayName("Pluggy: conta excluída enquanto a conexão é registrada")
class PluggyDeletedOwnerTest {

    static final String ENV_ITEM = "item-de-ambiente";
    static final String ENV_OWNER = "dono-da-semente@economize.test";

    private static final String PASSWORD = String.join("-", "senha", "forte", "123");
    private static final long PATIENCE_SECONDS = 20;

    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private final CountDownLatch itemRequested = new CountDownLatch(1);
    private final CountDownLatch itemReleased = new CountDownLatch(1);

    @Autowired private WebTestClient client;
    @Autowired private PluggyItemService itemService;
    @Autowired private UserRepository userRepository;
    @Autowired private PluggyItemRepository itemRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JwtUtil jwtUtil;
    @MockitoBean private PluggyClient pluggy;

    @BeforeEach
    void pluggyIsUp() {
        when(pluggy.isConfigured()).thenReturn(true);
        when(pluggy.authenticate()).thenReturn("api-key");
    }

    @AfterEach
    void stopThreads() {
        itemReleased.countDown();
        pool.shutdownNow();
    }

    @Test
    @DisplayName("registro que termina depois da exclusão revoga o item e responde 401")
    void registrationFinishedAfterDeletionRevokesTheItem() throws Exception {
        User user = newUser("titular-" + UUID.randomUUID() + "@economize.test");
        String token = jwtUtil.generateToken(user);
        String itemId = UUID.randomUUID().toString();
        holdItem(itemId, user);

        Future<Integer> registration = pool.submit(() -> client.post().uri("/api/v1/connectors/items")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("itemId", itemId))
                .exchange().returnResult(Void.class).getStatus().value());
        deleteAccountWhileItemIsHeld(token, user);

        int status = registration.get(PATIENCE_SECONDS, TimeUnit.SECONDS);
        verify(pluggy).deleteItem("api-key", itemId);
        assertThat(status).isEqualTo(401);
        assertThat(itemRepository.existsByItemId(itemId)).isFalse();
    }

    @Test
    @DisplayName("semente de env que termina depois da exclusão também revoga o item")
    void seedFinishedAfterDeletionRevokesTheItem() throws Exception {
        User user = newUser(ENV_OWNER);
        holdItem(ENV_ITEM, user);

        Future<?> seed = pool.submit(() -> itemService.seedFromEnv(user, "api-key"));
        deleteAccountWhileItemIsHeld(jwtUtil.generateToken(user), user);

        seed.get(PATIENCE_SECONDS, TimeUnit.SECONDS);
        verify(pluggy).deleteItem("api-key", ENV_ITEM);
        assertThat(itemRepository.existsByItemId(ENV_ITEM)).isFalse();
    }

    // --- apoio ---

    /** O Pluggy recebe a consulta do item e só responde quando o teste soltar. */
    private void holdItem(String itemId, User owner) {
        when(pluggy.item(anyString(), eq(itemId))).thenAnswer(call -> {
            itemRequested.countDown();
            assertThat(itemReleased.await(PATIENCE_SECONDS, TimeUnit.SECONDS)).isTrue();
            return Map.of("id", itemId, "clientUserId", owner.getId().toString());
        });
    }

    private void deleteAccountWhileItemIsHeld(String token, User user) throws InterruptedException {
        assertThat(itemRequested.await(PATIENCE_SECONDS, TimeUnit.SECONDS))
                .as("a API consultou o item").isTrue();
        client.method(HttpMethod.DELETE).uri("/api/v1/users/me")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("password", PASSWORD))
                .exchange().expectStatus().isNoContent();
        assertThat(userRepository.existsById(user.getId())).isFalse();
        itemReleased.countDown();
    }

    private User newUser(String email) {
        return userRepository.save(User.builder()
                .name("Titular").email(email).password(passwordEncoder.encode(PASSWORD)).build());
    }
}
