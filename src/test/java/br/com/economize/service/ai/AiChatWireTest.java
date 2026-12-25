package br.com.economize.service.ai;

import br.com.economize.dto.ai.ChatTurn;
import br.com.economize.model.Category;
import br.com.economize.model.User;
import br.com.economize.model.UserAiSettings;
import br.com.economize.repository.UserAiSettingsRepository;
import br.com.economize.security.SecretCipher;
import br.com.economize.service.statement.category.AiCategorySuggester;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * What goes out on the wire and how each answer is treated, through the real
 * beans and a local HTTP server. No assertion depends on the HTTP library in use.
 */
@SpringBootTest(properties = {
        "spring.ai.openai.api-key=" + AiChatWireTest.SERVER_KEY,
        "spring.ai.openai.chat.options.model=server-model",
        "spring.ai.openai.chat.options.reasoning-effort=low",
        "spring.ai.openai.chat.completions-path=/chat/completions",
        "spring.ai.retry.max-attempts=1",
        "spring.http.client.connect-timeout=500ms",
        "spring.http.client.read-timeout=800ms",
        "economize.ai.timeout=1500ms",
        "economize.ai.categorization.enabled=true"
})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("AI calls on the wire")
class AiChatWireTest {

    static final String SERVER_KEY = "fake-server-fake-server";
    private static final String USER_KEY = "fake-user-fake-user-fake";
    private static final String OK = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"olá ✓\"},"
            + "\"finish_reason\":\"stop\"}]}";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<Received> RECEIVED = new CopyOnWriteArrayList<>();
    private static final HttpServer SERVER = startServer();
    private static volatile Answer answer;

    private record Received(String method, String path, Map<String, List<String>> headers, String body) {
        String header(String name) {
            return headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(name))
                    .map(e -> String.join(",", e.getValue())).findFirst().orElse(null);
        }
    }

    private interface Answer {
        void write(HttpExchange exchange) throws IOException, InterruptedException;
    }

    @Autowired
    private AiChatCallerFactory factory;
    @Autowired
    private OpenAiCompatibleChatClient client;
    @Autowired
    private AiCategorySuggester suggester;
    @Autowired
    private SecretCipher cipher;
    @MockitoBean
    private UserAiSettingsRepository repository;

    private final User user = User.builder().id(UUID.randomUUID()).email("user@example.test").build();

    @DynamicPropertySource
    static void addresses(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", () -> url("/v1beta/openai/"));
        for (AiProvider provider : AiProvider.values()) {
            registry.add("economize.ai.providers." + provider.key() + ".endpoint",
                    () -> url("/" + provider.key() + "/chat/completions"));
        }
    }

    @BeforeEach
    void reset() {
        RECEIVED.clear();
        reply(200, OK);
        useServerKey();
    }

    @AfterAll
    static void stop() {
        SERVER.stop(0);
    }

    // ---- what goes out

    @Test
    @DisplayName("Server key: address, headers and the whole body")
    void serverRequest() throws Exception {
        String text = caller().complete("sistema {a} \"ç\"\n", List.of(new ChatTurn("user", "oi"),
                new ChatTurn("assistant", "olá")), "pergunta \\ 😀");

        assertThat(text).isEqualTo("olá ✓");
        Received sent = onlyRequest();
        assertThat(sent.method()).isEqualTo("POST");
        assertThat(sent.path()).isEqualTo("/v1beta/openai/chat/completions");
        assertThat(sent.header("Authorization")).isEqualTo("Bearer " + SERVER_KEY);
        assertThat(sent.header("Content-Type")).isEqualTo("application/json");
        assertThat(sent.header("Accept")).as("JSON is accepted").containsAnyOf("application/json", "*/*");
        assertThat(JSON.readTree(sent.body())).isEqualTo(JSON.readTree("""
                {"model":"server-model","stream":false,"temperature":0.7,"reasoning_effort":"low","messages":[
                {"role":"system","content":"sistema {a} \\"ç\\"\\n"},{"role":"user","content":"oi"},
                {"role":"assistant","content":"olá"},{"role":"user","content":"pergunta \\\\ 😀"}]}"""));
    }

    @ParameterizedTest
    @EnumSource(AiProvider.class)
    @DisplayName("User key: address, headers and the whole body, for each provider")
    void userRequest(AiProvider provider) throws Exception {
        useKeyOf(provider);

        assertThat(caller().complete("s", List.of(new ChatTurn("user", "a"), new ChatTurn("assistant", "b")), "c"))
                .isEqualTo("olá ✓");

        Received sent = onlyRequest();
        assertThat(sent.method()).isEqualTo("POST");
        assertThat(sent.path()).isEqualTo("/" + provider.key() + "/chat/completions");
        assertThat(sent.header("Authorization")).isEqualTo("Bearer " + USER_KEY);
        assertThat(sent.header("Content-Type")).isEqualTo("application/json");
        assertThat(sent.header("Accept")).isEqualTo("application/json");
        String limit = provider == AiProvider.ANTHROPIC ? ",\"max_tokens\":4096" : "";
        assertThat(JSON.readTree(sent.body())).isEqualTo(JSON.readTree("""
                {"model":"user-model","messages":[{"role":"system","content":"s"},{"role":"user","content":"a"},
                {"role":"assistant","content":"b"},{"role":"user","content":"c"}]%s}""".formatted(limit)));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "  "})
    @DisplayName("Server key: a null or blank reasoning effort is left out of the body")
    void blankReasoningEffort(String effort) throws Exception {
        AiCallTarget target = new AiCallTarget(null, "server-model", url("/chat/completions"), SERVER_KEY, null,
                new AiCallTarget.ServerOptions(0.7, effort));

        assertThat(client.complete(target, "s", "u", null)).isEqualTo("olá ✓");

        assertThat(JSON.readTree(onlyRequest().body())).isEqualTo(JSON.readTree("""
                {"model":"server-model","stream":false,"temperature":0.7,"messages":[
                {"role":"system","content":"s"},{"role":"user","content":"u"}]}"""));
    }

    @Test
    @DisplayName("Categorization prompt, byte by byte, with special characters in the data")
    void categorizationPrompt() throws Exception {
        reply(200, "{\"choices\":[{\"message\":{\"content\":\"{\\\"a\\\":\\\"casa\\\"}\"}}]}");
        List<Category> catalog = List.of(
                Category.builder().slug("casa").name("Casa & <b> {catalog} {x} $1 \\ \\n 100% \"é\" 😀").build(),
                Category.builder().slug("crlf").name("a\r\nb\rc\td  ").build(),
                Category.builder().slug("fim").name("}{ <x> \\{ \\} \u0000 \u2028").build());

        Map<String, String> found = suggester.suggest(user, List.of("a", "{b} $ \\ <c>\r\n"), catalog);

        assertThat(found).isEqualTo(Map.of("a", "casa"));
        JsonNode messages = JSON.readTree(onlyRequest().body()).get("messages");
        assertThat(messages.get(0).get("content").asText()).isEqualTo(
                "Você classifica descrições de transações bancárias brasileiras em categorias.\n"
                        + "Categorias disponíveis (use exatamente o slug):\n"
                        + "- casa (Casa & <b> {catalog} {x} $1 \\ \\n 100% \"é\" 😀)\n"
                        + "- crlf (a\nbc\td  )\n"
                        + "- fim (}{ <x> \\{ \\} \u0000 \u2028)\n"
                        + "\n"
                        + "Responda SOMENTE com um objeto JSON puro, sem markdown e sem comentários,\n"
                        + "mapeando cada descrição recebida para um slug da lista.\n"
                        + "Se não tiver confiança razoável em alguma descrição, omita a chave.\n");
        assertThat(messages.get(1).get("content").asText())
                .isEqualTo("Descrições:\n- a\n- {b} $ \\ <c>\r\n");
    }

    // ---- how each answer is treated

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(delimiter = '|', textBlock = """
            server | 400 | MODEL      | O provedor de IA recusou o pedido para o modelo configurado no servidor.
            server | 422 | MODEL      | O provedor de IA recusou o pedido para o modelo configurado no servidor.
            server | 401 | AUTH       | O provedor de IA recusou a chave do servidor.
            server | 403 | AUTH       | O provedor de IA recusou a chave do servidor.
            server | 404 | MODEL      | O provedor de IA não reconheceu o modelo configurado no servidor.
            server | 429 | RATE_LIMIT | O provedor de IA atingiu o limite de uso do servidor. Tente de novo mais tarde.
            server | 418 | PROVIDER   | O provedor de IA falhou ao responder.
            server | 500 | PROVIDER   | O provedor de IA falhou ao responder.
            server | 503 | PROVIDER   | O provedor de IA falhou ao responder.
            user   | 400 | MODEL      | O provedor recusou o pedido para este modelo.
            user   | 422 | MODEL      | O provedor recusou o pedido para este modelo.
            user   | 401 | AUTH       | O provedor recusou esta chave.
            user   | 403 | AUTH       | O provedor recusou esta chave.
            user   | 404 | MODEL      | O provedor não reconheceu o modelo escolhido.
            user   | 429 | RATE_LIMIT | O provedor recusou por limite de uso da sua conta.
            user   | 418 | PROVIDER   | O provedor de IA falhou ao responder.
            user   | 500 | PROVIDER   | O provedor de IA falhou ao responder.
            user   | 503 | PROVIDER   | O provedor de IA falhou ao responder.
            """)
    void refusals(String owner, int status, AiProviderException.Reason reason, String message) {
        use(owner);
        reply(status, "{\"error\":\"details\"}");

        expectFailure(reason, message);

        assertThat(RECEIVED).as("one attempt only").hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({"server", "user"})
    @DisplayName("A key repeated by the provider does not reach the log")
    void keyStaysOutOfTheLog(String owner, CapturedOutput output) {
        use(owner);
        reply(400, "{\"error\":\"" + SERVER_KEY + " " + USER_KEY + "\"}");

        assertThat(catchThrowable(() -> caller().complete("s", "u"))).isInstanceOf(AiProviderException.class);

        assertThat(output.getAll()).contains("status=400")
                .doesNotContain("user".equals(owner) ? USER_KEY : SERVER_KEY);
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(delimiter = '|', textBlock = """
            server | {}
            server | null
            server | {"choices":[]}
            server | {"choices":[{"message":{"content":""}}]}
            server | {"choices":[{"message":{"content":"  "}}]}
            server | {"choices":[{"message":{"content":null}}]}
            server | {"choices":[{"finish_reason":"length","message":{"role":"assistant"}}]}
            user   | {}
            user   | {"choices":[]}
            user   | {"choices":[{"message":{"content":""}}]}
            user   | {"choices":[{"message":{"content":"  "}}]}
            user   | {"choices":[{"message":{"content":null}}]}
            user   | {"choices":[{"finish_reason":"length","message":{"role":"assistant"}}]}
            """)
    void emptyText(String owner, String body) {
        use(owner);
        reply(200, body);

        expectFailure(AiProviderException.Reason.PROVIDER, AiProviderException.EMPTY_RESPONSE_MESSAGE);
    }

    @ParameterizedTest
    @CsvSource({"server", "user"})
    @DisplayName("Text cut by the token limit is delivered as it came")
    void textCutByTheLimit(String owner) {
        use(owner);
        reply(200, "{\"id\":\"x\",\"novo\":{\"a\":1},\"choices\":[{\"index\":0,\"finish_reason\":\"length\","
                + "\"message\":{\"role\":\"assistant\",\"content\":\"meia fra\"}}],\"usage\":{\"total_tokens\":9}}");

        assertThat(caller().complete("s", "u")).isEqualTo("meia fra");
    }

    @ParameterizedTest(name = "{0} {1} {2}")
    @CsvSource(delimiter = '|', textBlock = """
            server | text/html        | <html>proxy</html>    | PROVIDER | O provedor de IA respondeu num formato inesperado.
            server | application/json | <html>proxy</html>    | PROVIDER | O provedor de IA respondeu num formato inesperado.
            server | application/json | {"choices":[{"mess    | PROVIDER | O provedor de IA respondeu num formato inesperado.
            server | application/json | [1]                   | PROVIDER | O provedor de IA respondeu num formato inesperado.
            user   | text/html        | <html>proxy</html>    | PROVIDER | O provedor de IA falhou ao responder.
            user   | application/json | <html>proxy</html>    | NETWORK  | Não foi possível falar com o provedor de IA.
            user   | application/json | {"choices":[{"mess    | NETWORK  | Não foi possível falar com o provedor de IA.
            user   | application/json | [1]                   | NETWORK  | Não foi possível falar com o provedor de IA.
            """)
    void bodyThatIsNotTheContract(String owner, String type, String body, AiProviderException.Reason reason,
                                  String message) {
        use(owner);
        answer = exchange -> send(exchange, 200, type, body);

        expectFailure(reason, message);
        assertThat(RECEIVED).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            server | PROVIDER | O provedor de IA respondeu num formato inesperado.
            user   | PROVIDER | O provedor de IA falhou ao responder.
            """)
    @DisplayName("Connection closed in the middle of the body")
    void cutBody(String owner, AiProviderException.Reason reason, String message) {
        use(owner);
        answer = exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 5000);
            exchange.getResponseBody().write("{\"choices\":[".getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            throw new IOException("cut");
        };

        expectFailure(reason, message);
        assertThat(RECEIVED).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            server | PROVIDER | O provedor de IA respondeu num formato inesperado.
            user   | NETWORK  | Não foi possível falar com o provedor de IA.
            """)
    @DisplayName("Connection closed without an answer")
    void noAnswer(String owner, AiProviderException.Reason reason, String message) {
        use(owner);
        answer = HttpExchange::close;

        expectFailure(reason, message);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            server | O provedor de IA demorou demais para responder. Tente de novo.
            user   | Não foi possível falar com o provedor de IA.
            """)
    @DisplayName("No answer within the limit")
    void slowAnswer(String owner, String message) {
        use(owner);
        answer = exchange -> {
            Thread.sleep(2500);
            send(exchange, 200, "application/json", OK);
        };

        expectFailure(AiProviderException.Reason.NETWORK, message);
        assertThat(RECEIVED).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            server | O provedor de IA demorou demais para responder. Tente de novo.
            user   | Não foi possível falar com o provedor de IA.
            """)
    @DisplayName("The body stops arriving within the limit")
    void slowBody(String owner, String message) {
        use(owner);
        answer = exchange -> drip(exchange, 2500, 1);

        expectFailure(AiProviderException.Reason.NETWORK, message);
        assertThat(RECEIVED).hasSize(1);
    }

    @Test
    @DisplayName("Server key: the read limit counts between two pieces of the body")
    void slowButSteadyBody() {
        answer = exchange -> drip(exchange, 400, 4);

        assertThat(caller().complete("s", "u")).isEqualTo("olá ✓");
    }

    @ParameterizedTest
    @CsvSource({"server", "user"})
    @DisplayName("A redirect is not followed, so the key stays with the configured address")
    void redirect(String owner) {
        use(owner);
        answer = exchange -> {
            exchange.getResponseHeaders().set("Location", url("/elsewhere"));
            send(exchange, 307, "application/json", "{}");
        };

        expectFailure(AiProviderException.Reason.PROVIDER, AiProviderException.EMPTY_RESPONSE_MESSAGE);
        assertThat(RECEIVED).hasSize(1);
    }

    @Test
    @DisplayName("Size: 1 MB passes with the server key and stops with the user key")
    void bigAnswer() {
        String big = "x".repeat(1024 * 1024);
        reply(200, "{\"choices\":[{\"message\":{\"content\":\"" + big + "\"}}]}");
        assertThat(caller().complete("s", "u")).hasSize(big.length());

        useKeyOf(AiProvider.OPENAI);
        expectFailure(AiProviderException.Reason.PROVIDER, "O provedor de IA falhou ao responder.");
    }

    // ---- support

    private void expectFailure(AiProviderException.Reason reason, String message) {
        AiChatCaller caller = caller();
        Throwable error = catchThrowable(() -> caller.complete("s", "u"));
        assertThat(error).isInstanceOf(AiProviderException.class).hasMessage(message).hasNoCause();
        assertThat(((AiProviderException) error).getReason()).isEqualTo(reason);
        assertThat(caller.toString() + caller.describe()).doesNotContain(SERVER_KEY).doesNotContain(USER_KEY);
    }

    private AiChatCaller caller() {
        return factory.resolve(user, true).orElseThrow();
    }

    private void use(String owner) {
        if ("user".equals(owner)) useKeyOf(AiProvider.OPENAI);
    }

    private void useServerKey() {
        when(repository.findByUserId(any())).thenReturn(Optional.empty());
    }

    private void useKeyOf(AiProvider provider) {
        String envelope = cipher.encrypt(USER_KEY, user.getId().toString());
        when(repository.findByUserId(any())).thenReturn(Optional.of(UserAiSettings.builder()
                .user(user).provider(provider).model("user-model").apiKeyCipher(envelope).build()));
    }

    private static Received onlyRequest() {
        assertThat(RECEIVED).hasSize(1);
        return RECEIVED.get(0);
    }

    private static void reply(int status, String body) {
        answer = exchange -> send(exchange, status, "application/json", body);
    }

    private static void send(HttpExchange exchange, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    /** Sends the good answer in pieces, with a pause before each one after the first. */
    private static void drip(HttpExchange exchange, long pause, int pauses) throws IOException, InterruptedException {
        byte[] bytes = OK.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        for (int i = 0; i <= pauses; i++) {
            if (i > 0) Thread.sleep(pause);
            int from = bytes.length * i / (pauses + 1);
            int to = bytes.length * (i + 1) / (pauses + 1);
            exchange.getResponseBody().write(bytes, from, to - from);
            exchange.getResponseBody().flush();
        }
    }

    private static String url(String path) {
        return "http://127.0.0.1:" + SERVER.getAddress().getPort() + path;
    }

    private static HttpServer startServer() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.setExecutor(Executors.newCachedThreadPool(task -> {
                Thread thread = new Thread(task, "fake-provider");
                thread.setDaemon(true);
                return thread;
            }));
            server.createContext("/", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                RECEIVED.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                        Map.copyOf(exchange.getRequestHeaders()), body));
                try (exchange) {
                    answer.write(exchange);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
