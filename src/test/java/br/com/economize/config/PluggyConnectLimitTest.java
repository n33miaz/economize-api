package br.com.economize.config;

import br.com.economize.service.connector.pluggy.PluggyClient;
import com.sun.net.httpserver.HttpServer;
import io.netty.channel.ConnectTimeoutException;
import io.netty.resolver.AbstractAddressResolver;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * Um nome com vários endereços. O último sempre responde, então o resultado
 * sozinho diz se o cliente chegou até ele: nenhuma asserção sobre tempo.
 */
@DisplayName("Pluggy: o limite de conectar vale para o nome inteiro")
class PluggyConnectLimitTest {

    private static final Duration CONNECT = Duration.ofMillis(500);

    private final List<AutoCloseable> open = new ArrayList<>();
    private HttpServer answering;
    /** Espera do servidor antes do cabeçalho e, de novo, no meio do corpo. */
    private volatile Duration pause = Duration.ZERO;

    @BeforeEach
    void start() throws IOException {
        answering = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        answering.createContext("/", exchange -> {
            byte[] body = "{\"apiKey\":\"chave-de-teste\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getRequestBody().readAllBytes();
            pause();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body, 0, 5);
            exchange.getResponseBody().flush();
            pause();
            exchange.getResponseBody().write(body, 5, body.length - 5);
            exchange.close();
        });
        answering.start();
    }

    @AfterEach
    void stop() throws Exception {
        answering.stop(0);
        for (AutoCloseable socket : open) socket.close();
    }

    @Test
    @DisplayName("endereços mudos dividem um limite só")
    void silentAddressesShareOneLimit() throws IOException {
        PluggyClient client = clientFor(silent(), silent(), silent(), silent(), answering.getAddress());

        WebClientRequestException error = catchThrowableOfType(client::authenticate, WebClientRequestException.class);

        assertThat(error).isNotNull().hasCauseInstanceOf(ConnectTimeoutException.class);
    }

    @Test
    @DisplayName("endereço que recusa ainda dá lugar ao seguinte")
    void refusedAddressGivesWay() throws IOException {
        assertThat(clientFor(refused(), answering.getAddress()).authenticate()).isEqualTo("chave-de-teste");
    }

    @Test
    @DisplayName("com a conexão pronta, a resposta pode passar do limite de conectar")
    void slowAnswerStillArrives() {
        pause = CONNECT.multipliedBy(2);

        assertThat(clientFor(answering.getAddress()).authenticate()).isEqualTo("chave-de-teste");
    }

    private static PluggyClient clientFor(InetSocketAddress... addresses) {
        return new PluggyClient(
                WebClientConfig.pluggyWebClient(WebClient.builder(), CONNECT, resolvingTo(List.of(addresses))),
                "http://pluggy.test", "id", "segredo");
    }

    private void pause() {
        try {
            Thread.sleep(pause.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Endereço com a fila de conexões cheia: nunca responde à tentativa. */
    private InetSocketAddress silent() throws IOException {
        ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        open.add(server);
        for (int i = 0; i < 16; i++) {
            Socket filler = new Socket();
            open.add(filler);
            try {
                filler.connect(server.getLocalSocketAddress(), 200);
            } catch (IOException queueIsFull) {
                break;
            }
        }
        return (InetSocketAddress) server.getLocalSocketAddress();
    }

    private static InetSocketAddress refused() throws IOException {
        try (ServerSocket closed = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return (InetSocketAddress) closed.getLocalSocketAddress();
        }
    }

    private static AddressResolverGroup<InetSocketAddress> resolvingTo(List<InetSocketAddress> addresses) {
        return new AddressResolverGroup<>() {
            @Override
            protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
                return new AbstractAddressResolver<>(executor, InetSocketAddress.class) {
                    @Override
                    protected boolean doIsResolved(InetSocketAddress address) {
                        return !address.isUnresolved();
                    }

                    @Override
                    protected void doResolve(InetSocketAddress name, Promise<InetSocketAddress> promise) {
                        promise.setSuccess(addresses.get(0));
                    }

                    @Override
                    protected void doResolveAll(InetSocketAddress name, Promise<List<InetSocketAddress>> promise) {
                        promise.setSuccess(addresses);
                    }
                };
            }
        };
    }
}
