package br.com.economize.config;

import io.netty.channel.ConnectTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Encerra a chamada que não conectou dentro do limite. O Reactor Netty dá o
 * {@code CONNECT_TIMEOUT_MILLIS} inteiro a CADA endereço do nome, e não tem
 * opção para a soma. Aqui o relógio cobre a resolução do nome, todos os
 * endereços e o TLS; com a conexão pronta ele não encerra mais nada, e a
 * resposta lenta fica só com o limite de leitura.
 *
 * <p>É para o {@code WebClient} de quem espera com {@code block()} sem prazo:
 * ali nada mais limita a soma dos endereços.
 */
public record ConnectPhaseLimit(Duration limit) implements ExchangeFilterFunction {

    @Override
    public Mono<ClientResponse> filter(ClientRequest request, ExchangeFunction next) {
        return Mono.defer(() -> {
            AtomicBoolean connected = new AtomicBoolean();
            ClientRequest watched = ClientRequest.from(request)
                    // só roda com a conexão pronta, na hora de escrever o pedido;
                    // o builder já soma ao callback que o pedido trazia
                    .httpRequest(outgoing -> connected.set(true))
                    .build();
            Mono<Long> expired = Mono.delay(limit)
                    .flatMap(tick -> connected.get() ? Mono.never() : Mono.just(tick));
            // Sem os cabeçalhos do pedido: eles podem levar credencial
            return next.exchange(watched).timeout(expired, Mono.error(() -> new WebClientRequestException(
                    new ConnectTimeoutException("connect phase over the limit"),
                    request.method(), request.url(), new HttpHeaders())));
        });
    }
}
