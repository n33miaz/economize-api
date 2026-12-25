package br.com.economize.service.ai;

import com.sun.net.httpserver.HttpServer;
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
 * One host name with several addresses. The last address always answers, so the
 * result alone says whether the client got that far: no assertion on elapsed time.
 */
class AiChatConnectAddressesTest {

    private static final Duration CONNECT = Duration.ofMillis(500);
    private static final Duration READ = Duration.ofSeconds(20);

    private final List<AutoCloseable> open = new ArrayList<>();
    private HttpServer answering;

    @BeforeEach
    void start() throws IOException {
        answering = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        answering.createContext("/", exchange -> {
            byte[] body = "{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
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
    @DisplayName("Server key: the connect limit covers all the addresses of the name together")
    void silentAddressesShareOneLimit() throws IOException {
        OpenAiCompatibleChatClient client = clientFor(silent(), silent(), silent(), silent(), answering.getAddress());

        AiProviderException error = catchThrowableOfType(() -> call(client), AiProviderException.class);

        assertThat(error).isNotNull();
        assertThat(error).hasMessage("Não foi possível falar com o provedor de IA.");
        assertThat(error.getReason()).isEqualTo(AiProviderException.Reason.NETWORK);
    }

    @Test
    @DisplayName("Server key: an address that refuses still gives way to the next one")
    void refusedAddressGivesWay() throws IOException {
        assertThat(call(clientFor(refused(), answering.getAddress()))).isEqualTo("ok");
    }

    private static OpenAiCompatibleChatClient clientFor(InetSocketAddress... addresses) {
        return new OpenAiCompatibleChatClient(WebClient.create(), CONNECT, READ, resolvingTo(List.of(addresses)));
    }

    private static String call(OpenAiCompatibleChatClient client) {
        return client.complete(new AiCallTarget(null, "server-model", "http://provider.test/chat/completions",
                "fake-key", null, new AiCallTarget.ServerOptions(0.7, null)), "s", "u", null);
    }

    /** An address whose queue of connections is full: it never answers the attempt. */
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
