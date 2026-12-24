package br.com.economize.service.connector.pluggy;

import br.com.economize.model.PluggyItem;
import br.com.economize.model.User;
import br.com.economize.repository.PluggyItemRepository;
import br.com.economize.repository.UserRepository;
import br.com.economize.security.JwtUtil;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Fechar o app logo depois de confirmar não pode deixar o consentimento
 * bancário vivo no Pluggy: as linhas locais já foram apagadas, e ninguém mais
 * teria os ids para tentar de novo.
 *
 * <p>O Pluggy de mentira segura a resposta do {@code /auth} até o cliente
 * desconectar; só então as remoções podem acontecer.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:pluggy-revocation;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "economize.pluggy.enabled=true",
        "economize.pluggy.client-id=cliente-de-teste",
        "economize.pluggy.client-secret=nao-importa",
        "economize.pluggy.item-ids="
})
@DisplayName("Pluggy: a revogação sobrevive à desconexão do cliente")
class PluggyRevocationDisconnectTest {

    private static final String PASSWORD = String.join("-", "senha", "forte", "123");
    private static final Duration PATIENCE = Duration.ofSeconds(10);
    /** Folga para o servidor notar o socket fechado antes de o Pluggy responder. */
    private static final Duration DISCONNECT_NOTICED = Duration.ofSeconds(1);

    private static final Queue<String> REMOVED = new ConcurrentLinkedQueue<>();
    private static final ExecutorService STUB_THREADS = Executors.newCachedThreadPool();
    private static final HttpServer PLUGGY = startPluggy();

    private static volatile CountDownLatch authReceived;
    private static volatile CountDownLatch authReleased;

    @LocalServerPort private int port;
    @Autowired private UserRepository userRepository;
    @Autowired private PluggyItemRepository itemRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JwtUtil jwtUtil;

    @DynamicPropertySource
    static void pluggyAddress(DynamicPropertyRegistry registry) {
        registry.add("economize.pluggy.base-url", () -> "http://localhost:" + PLUGGY.getAddress().getPort());
    }

    @BeforeEach
    void resetPluggy() {
        REMOVED.clear();
        authReceived = new CountDownLatch(1);
        authReleased = new CountDownLatch(1);
    }

    @AfterAll
    static void stopPluggy() {
        PLUGGY.stop(0);
        STUB_THREADS.shutdownNow();
    }

    @Test
    @DisplayName("excluir a conta e fechar o app remove todas as conexões no Pluggy")
    void accountDeletionRevokesEveryItemAfterDisconnect() throws Exception {
        User user = newUser();
        List<String> items = Stream.generate(() -> newItem(user).getItemId()).limit(3).toList();

        sendAndDisconnect(user, "/api/v1/users/me", "{\"password\":\"" + PASSWORD + "\"}");

        assertThat(userRepository.findById(user.getId())).isEmpty();
        await().atMost(PATIENCE).untilAsserted(() ->
                assertThat(REMOVED).containsExactlyInAnyOrderElementsOf(items));
    }

    @Test
    @DisplayName("desvincular uma conexão e fechar o app a remove no Pluggy")
    void unlinkRevokesTheItemAfterDisconnect() throws Exception {
        User user = newUser();
        PluggyItem item = newItem(user);

        sendAndDisconnect(user, "/api/v1/connectors/items/" + item.getId(), "");

        assertThat(itemRepository.findById(item.getId())).isEmpty();
        await().atMost(PATIENCE).untilAsserted(() ->
                assertThat(REMOVED).containsExactly(item.getItemId()));
    }

    // --- apoio ---

    /** Pede o DELETE, espera a API chegar ao Pluggy, fecha o socket e só então deixa o Pluggy responder. */
    private void sendAndDisconnect(User user, String path, String body) throws Exception {
        try (Socket socket = new Socket("localhost", port)) {
            socket.getOutputStream().write(("DELETE " + path + " HTTP/1.1\r\nHost: localhost\r\n"
                    + "Authorization: Bearer " + jwtUtil.generateToken(user) + "\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: " + body.length() + "\r\n\r\n" + body)
                    .getBytes(StandardCharsets.US_ASCII));
            assertThat(authReceived.await(PATIENCE.toSeconds(), TimeUnit.SECONDS))
                    .as("a API chamou o Pluggy").isTrue();
        }
        Thread.sleep(DISCONNECT_NOTICED.toMillis());
        authReleased.countDown();
    }

    private static HttpServer startPluggy() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.setExecutor(STUB_THREADS);
            server.createContext("/auth", exchange -> {
                authReceived.countDown();
                try {
                    authReleased.await(PATIENCE.toSeconds(), TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                respond(exchange, "{\"apiKey\":\"chave-de-teste\"}");
            });
            server.createContext("/items/", exchange -> {
                if ("DELETE".equals(exchange.getRequestMethod())) {
                    REMOVED.add(exchange.getRequestURI().getPath().substring("/items/".length()));
                }
                respond(exchange, "{}");
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void respond(HttpExchange exchange, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private PluggyItem newItem(User user) {
        return itemRepository.save(PluggyItem.builder()
                .user(user)
                .itemId(UUID.randomUUID().toString())
                .connectorName("Banco de teste")
                .build());
    }

    private User newUser() {
        return userRepository.save(User.builder()
                .name("Titular")
                .email("revogacao-" + UUID.randomUUID() + "@economize.test")
                .password(passwordEncoder.encode(PASSWORD))
                .build());
    }
}
