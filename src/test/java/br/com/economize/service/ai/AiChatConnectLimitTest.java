package br.com.economize.service.ai;

import br.com.economize.model.User;
import br.com.economize.repository.UserAiSettingsRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** An address whose queue of connections is full: the connect limit is the one that ends the call. */
@SpringBootTest(properties = {
        "spring.ai.retry.max-attempts=1",
        "spring.http.client.connect-timeout=700ms",
        "spring.http.client.read-timeout=20s"
})
class AiChatConnectLimitTest {

    private static final List<Socket> FILLERS = new ArrayList<>();
    private static final ServerSocket FULL = fullSocket();

    @Autowired
    private AiChatCallerFactory factory;
    @MockitoBean
    private UserAiSettingsRepository repository;

    @DynamicPropertySource
    static void address(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", () -> "http://127.0.0.1:" + FULL.getLocalPort());
    }

    @AfterAll
    static void close() throws IOException {
        for (Socket socket : FILLERS) socket.close();
        FULL.close();
    }

    @Test
    @DisplayName("Server key: a connection that is never accepted ends in the connect limit")
    void slowConnection() {
        when(repository.findByUserId(any())).thenReturn(Optional.empty());
        AiChatCaller caller = factory.resolve(User.builder().id(UUID.randomUUID()).build(), true).orElseThrow();

        long start = System.nanoTime();
        AiProviderException error = catchThrowableOfType(() -> caller.complete("s", "u"), AiProviderException.class);

        assertThat(Duration.ofNanos(System.nanoTime() - start))
                .isBetween(Duration.ofMillis(600), Duration.ofSeconds(5));
        assertThat(error).hasMessage("Não foi possível falar com o provedor de IA.").hasNoCause();
        assertThat(error.getReason()).isEqualTo(AiProviderException.Reason.NETWORK);
    }

    private static ServerSocket fullSocket() {
        try {
            ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            for (int i = 0; i < 16; i++) {
                Socket socket = new Socket();
                FILLERS.add(socket);
                try {
                    socket.connect(server.getLocalSocketAddress(), 200);
                } catch (IOException queueIsFull) {
                    break;
                }
            }
            return server;
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
