package br.com.economize.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.client.reactive.MockClientHttpRequest;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** O filtro sozinho, sem rede: a troca só aplica o que o pedido manda fazer na conexão. */
@DisplayName("Limite de conectar: o que o pedido já trazia continua valendo")
class ConnectPhaseLimitTest {

    private static final URI ADDRESS = URI.create("http://conector.test");

    private final ConnectPhaseLimit filter = new ConnectPhaseLimit(Duration.ofMinutes(1));

    @Test
    @DisplayName("o callback do pedido roda uma vez só")
    void requestCallbackRunsOnce() {
        AtomicInteger calls = new AtomicInteger();
        ClientRequest request = ClientRequest.create(HttpMethod.GET, ADDRESS)
                .httpRequest(outgoing -> calls.incrementAndGet())
                .build();

        assertThat(answerTo(request).statusCode()).isEqualTo(HttpStatus.OK);
        assertThat(calls).hasValue(1);
    }

    @Test
    @DisplayName("pedido sem callback também responde")
    void requestWithoutCallbackAnswers() {
        ClientRequest request = ClientRequest.create(HttpMethod.GET, ADDRESS).build();

        assertThat(answerTo(request).statusCode()).isEqualTo(HttpStatus.OK);
    }

    private ClientResponse answerTo(ClientRequest request) {
        return filter.filter(request, watched -> {
            watched.httpRequest().accept(new MockClientHttpRequest(watched.method(), watched.url()));
            return Mono.just(ClientResponse.create(HttpStatus.OK).build());
        }).block();
    }
}
