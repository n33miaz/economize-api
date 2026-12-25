package br.com.economize.service.ai;

import br.com.economize.dto.ai.ChatTurn;
import io.netty.channel.ChannelOption;
import io.netty.channel.ConnectTimeoutException;
import io.netty.handler.timeout.ReadTimeoutException;
import io.netty.handler.timeout.WriteTimeoutHandler;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.DefaultAddressResolverGroup;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.PrematureCloseException;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Cliente mínimo do {@code /chat/completions} — o protocolo que Gemini, OpenAI,
 * Anthropic (camada de compatibilidade) e OpenRouter aceitam. Uma pergunta, uma
 * resposta em texto: sem streaming e sem ferramentas. É tudo o que os dois
 * consumidores de IA do produto usam hoje, na chave do servidor e na do usuário.
 *
 * <p>Chamada blocante de propósito, como o {@code PluggyClient}: quem chama já
 * está no {@code boundedElastic}.
 *
 * <p><b>Nada que venha do provedor sai daqui sem passar pela redação.</b> Corpo
 * de erro de terceiro é território onde uma chave ecoada apareceria — e o
 * handler global do projeto registra o corpo bruto de
 * {@code WebClientResponseException} em log. Por isso essa exceção é capturada
 * aqui, sempre, e convertida em {@link AiProviderException}.
 */
@Slf4j
@Component
public class OpenAiCompatibleChatClient {

    // teto do corpo de erro que vai para o log, depois de redigido: o suficiente
    // para reconhecer a falha, curto demais para virar despejo de dados
    private static final int ERROR_LOG_LIMIT = 300;

    private final WebClient webClient;
    private final WebClient serverWebClient;
    private final Duration serverConnectTimeout;

    /**
     * A chave do servidor tem limites próprios: conectar e ler mais curtos (a
     * leitura conta entre dois pedaços da resposta, não no total) e resposta sem
     * teto de tamanho. O de conectar vale para a fase inteira, e não para cada
     * endereço do nome: ver {@link #limitConnectPhase}.
     */
    @Autowired
    public OpenAiCompatibleChatClient(@Qualifier("aiWebClient") WebClient webClient,
                                      @Value("${spring.http.client.connect-timeout:3s}") Duration connectTimeout,
                                      @Value("${spring.http.client.read-timeout:25s}") Duration readTimeout) {
        this(webClient, connectTimeout, readTimeout, DefaultAddressResolverGroup.INSTANCE);
    }

    OpenAiCompatibleChatClient(WebClient webClient, Duration connectTimeout, Duration readTimeout,
                               AddressResolverGroup<InetSocketAddress> resolver) {
        this.webClient = webClient;
        this.serverConnectTimeout = connectTimeout;
        this.serverWebClient = webClient.mutate()
                .clientConnector(new ReactorClientHttpConnector(HttpClient.create()
                        .resolver(resolver)
                        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) connectTimeout.toMillis())
                        .responseTimeout(readTimeout)
                        // o mesmo teto da leitura vale para enviar o pedido
                        .doOnConnected(conn -> conn.addHandlerLast(
                                new WriteTimeoutHandler(readTimeout.toMillis(), TimeUnit.MILLISECONDS)))))
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(-1))
                .build();
    }

    /**
     * Envia system + user e devolve o texto da resposta.
     *
     * @param timeout teto da chamada inteira; nulo deixa só os limites da conexão
     * @throws AiProviderException qualquer falha do provedor, já classificada e
     *                             com mensagem escrita por nós
     */
    public String complete(AiCallTarget target, String systemPrompt, String userPrompt, Duration timeout) {
        return complete(target, systemPrompt, List.of(), userPrompt, timeout);
    }

    public String complete(AiCallTarget target, String systemPrompt, List<ChatTurn> history,
                           String userPrompt, Duration timeout) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", target.model());
        // sistema, a conversa ate aqui, e so entao a pergunta nova — a ordem e
        // o contrato do formato de chat de todos os provedores compativeis
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", systemPrompt));
        for (ChatTurn turn : history) {
            messages.add(Map.of("role", turn.role(), "content", turn.content()));
        }
        messages.add(Map.of("role", "user", "content", userPrompt));
        payload.put("messages", messages);
        if (target.maxTokens() != null) {
            payload.put("max_tokens", target.maxTokens());
        }
        if (!target.userOwned()) {
            payload.put("stream", false);
            payload.put("temperature", target.server().temperature());
            if (target.server().reasoningEffort() != null) {
                payload.put("reasoning_effort", target.server().reasoningEffort());
            }
        }

        Map<String, Object> body;
        try {
            AtomicBoolean connected = new AtomicBoolean();
            Mono<Map<String, Object>> call = (target.userOwned() ? webClient : serverWebClient).post()
                    // URI pronta: o endpoint vem inteiro das properties e não
                    // deve ser reinterpretado por template
                    .uri(URI.create(target.endpoint()))
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + target.apiKey())
                    .bodyValue(payload)
                    // só roda com a conexão pronta, na hora de escrever o pedido
                    .httpRequest(request -> connected.set(true))
                    .retrieve()
                    .bodyToMono(new ParameterizedTypeReference<Map<String, Object>>() {
                    });
            if (!target.userOwned()) call = limitConnectPhase(call, connected, target);
            body = timeout == null ? call.block() : call.block(timeout);
        } catch (Exception e) {
            if (e instanceof WebClientResponseException refusal
                    && (target.userOwned() || refusal.getStatusCode().isError())) {
                throw classify(target, refusal);
            }
            // sem stack: a cadeia de causas de um erro de transporte pode
            // carregar a requisição inteira, cabeçalho Authorization incluso
            log.warn("Falha de rede ao falar com o provedor de IA {} ({})",
                    target.label(), e.getClass().getSimpleName());
            throw target.userOwned() ? unreachable() : classifyServerTransport(e);
        }

        String content = extractContent(body);
        if (content == null || content.isBlank()) {
            log.warn("Provedor de IA {} respondeu sem conteúdo utilizável", target.label());
            throw AiProviderException.emptyResponse();
        }
        return content;
    }

    /**
     * Encerra a chamada que não conectou dentro do limite. O Reactor Netty dá o
     * {@code CONNECT_TIMEOUT_MILLIS} inteiro a CADA endereço do nome, e não tem
     * opção para a soma. Aqui o relógio cobre a resolução do nome, todos os
     * endereços e o TLS; com a conexão pronta ele não encerra mais nada, e a
     * resposta lenta fica só com o limite de leitura.
     */
    private <T> Mono<T> limitConnectPhase(Mono<T> call, AtomicBoolean connected, AiCallTarget target) {
        Mono<Long> expired = Mono.delay(serverConnectTimeout)
                .flatMap(tick -> connected.get() ? Mono.never() : Mono.just(tick));
        return call.timeout(expired, Mono.error(() -> new WebClientRequestException(
                new ConnectTimeoutException("connect phase over the limit"),
                HttpMethod.POST, URI.create(target.endpoint()), new HttpHeaders())));
    }

    private static AiProviderException unreachable() {
        return new AiProviderException(AiProviderException.Reason.NETWORK,
                "Não foi possível falar com o provedor de IA.");
    }

    /** Tempo esgotado e resposta fora do contrato têm texto próprio: mandam procurar em lugares diferentes. */
    private static AiProviderException classifyServerTransport(Exception e) {
        Throwable cause = NestedExceptionUtils.getMostSpecificCause(e);
        if (cause instanceof ReadTimeoutException) {
            return new AiProviderException(AiProviderException.Reason.NETWORK,
                    "O provedor de IA demorou demais para responder. Tente de novo.");
        }
        if (e instanceof WebClientRequestException && !(cause instanceof PrematureCloseException)) {
            return unreachable();
        }
        return new AiProviderException(AiProviderException.Reason.PROVIDER,
                "O provedor de IA respondeu num formato inesperado.");
    }

    private AiProviderException classify(AiCallTarget target, WebClientResponseException e) {
        int status = e.getStatusCode().value();
        // A redação é EXATA porque conhecemos o texto em claro da chave; o corte
        // depois dela é a segunda rede, para o caso de o provedor devolver a
        // chave em outro formato (mascarada, fragmentada, urlencoded)
        log.warn("Provedor de IA {} recusou a chamada: status={} corpo={}", target.label(), status,
                target.userOwned() ? redact(e.getResponseBodyAsString(), target.apiKey()) : "(omitido)");

        // Na chave do servidor o usuário não tem o que corrigir, então o texto
        // não fala de "sua conta". Na dele, "esta chave", e não "a chave
        // cadastrada": o mesmo texto atende o teste de uma chave DIGITADA, que
        // ainda não foi salva
        boolean own = target.userOwned();
        return switch (status) {
            case 401, 403 -> new AiProviderException(AiProviderException.Reason.AUTH,
                    own ? "O provedor recusou esta chave." : "O provedor de IA recusou a chave do servidor.");
            case 404 -> new AiProviderException(AiProviderException.Reason.MODEL,
                    own ? "O provedor não reconheceu o modelo escolhido."
                            : "O provedor de IA não reconheceu o modelo configurado no servidor.");
            case 429 -> new AiProviderException(AiProviderException.Reason.RATE_LIMIT,
                    own ? "O provedor recusou por limite de uso da sua conta."
                            : "O provedor de IA atingiu o limite de uso do servidor. Tente de novo mais tarde.");
            // 400 aqui quase sempre é modelo inválido ou parâmetro que aquele
            // modelo não aceita — é o que o usuário consegue corrigir
            case 400, 422 -> new AiProviderException(AiProviderException.Reason.MODEL,
                    own ? "O provedor recusou o pedido para este modelo."
                            : "O provedor de IA recusou o pedido para o modelo configurado no servidor.");
            default -> new AiProviderException(AiProviderException.Reason.PROVIDER,
                    "O provedor de IA falhou ao responder.");
        };
    }

    /** Nunca deixa a chave (nem um pedaço dela) chegar ao log. */
    static String redact(String body, String apiKey) {
        if (body == null || body.isBlank()) return "(vazio)";
        String cleaned = body.replace(apiKey, "***");
        if (apiKey.length() > 8) {
            // provedores costumam ecoar a chave mascarada no meio ("sk-...abcd");
            // o prefixo e o sufixo também somem
            cleaned = cleaned.replace(apiKey.substring(0, 8), "***")
                    .replace(apiKey.substring(apiKey.length() - 4), "***");
        }
        return cleaned.length() <= ERROR_LOG_LIMIT
                ? cleaned
                : cleaned.substring(0, ERROR_LOG_LIMIT) + "…";
    }

    /**
     * {@code choices[0].message.content}. O campo é texto em todos os quatro
     * provedores, mas o protocolo também admite lista de partes — tratar os dois
     * evita uma resposta vazia inexplicável se algum deles mudar de forma.
     */
    @SuppressWarnings("unchecked")
    private String extractContent(Map<String, Object> body) {
        if (body == null) return null;
        if (!(body.get("choices") instanceof List<?> choices) || choices.isEmpty()) return null;
        if (!(choices.get(0) instanceof Map<?, ?> choice)) return null;
        if (!(choice.get("message") instanceof Map<?, ?> message)) return null;

        Object content = message.get("content");
        if (content instanceof String text) return text;
        if (content instanceof List<?> parts) {
            List<String> texts = new ArrayList<>();
            for (Object part : parts) {
                if (part instanceof Map<?, ?> map && map.get("text") instanceof String text) {
                    texts.add(text);
                }
            }
            return texts.isEmpty() ? null : String.join("", texts);
        }
        return null;
    }
}
