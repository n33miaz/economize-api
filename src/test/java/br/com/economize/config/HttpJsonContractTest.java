package br.com.economize.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.client.WebClient;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** O JSON do HTTP sai e entra como no Jackson 2, apesar dos padrões novos do 3. */
@AutoConfigureWebTestClient
@SpringBootTest
@DisplayName("Contrato do JSON no HTTP")
class HttpJsonContractTest {

    enum Status {
        OPEN;

        @Override
        public String toString() {
            return "aberto";
        }
    }

    record Sample(String zeta, Status status, BigDecimal amount, LocalDate day, Instant at, UUID id,
                  List<String> items, String absent, int count) {
    }

    @Autowired
    private JsonMapper mapper;

    @Autowired
    private WebClient webClient;

    @Autowired
    private WebTestClient client;

    @Test
    @DisplayName("mantém ordem dos campos, nome do enum, escala do decimal, datas ISO e nulos")
    void shouldKeepOutput() {
        Sample sample = new Sample("z", Status.OPEN, new BigDecimal("10.50"), LocalDate.of(2026, 12, 1),
                Instant.parse("2026-12-01T12:00:00.120Z"), new UUID(1, 2), List.of(), null, 3);

        assertThat(mapper.writeValueAsString(sample)).isEqualTo("{\"zeta\":\"z\",\"status\":\"OPEN\","
                + "\"amount\":10.50,\"day\":\"2026-12-01\",\"at\":\"2026-12-01T12:00:00.120Z\","
                + "\"id\":\"00000000-0000-0001-0000-000000000002\",\"items\":[],\"absent\":null,\"count\":3}");
    }

    @Test
    @DisplayName("continua aceitando nulo em primitivo, campo desconhecido e sobra depois do JSON")
    void shouldKeepInputTolerance() {
        Sample read = mapper.readValue("{\"status\":\"OPEN\",\"count\":null,\"extra\":1} {}", Sample.class);

        assertThat(read.status()).isEqualTo(Status.OPEN);
        assertThat(read.count()).isZero();
    }

    @Test
    @DisplayName("a página sai com os campos na ordem de sempre")
    void shouldKeepPageOrder() {
        String sort = "{\"sorted\":false,\"empty\":true,\"unsorted\":true}";

        assertThat(mapper.writeValueAsString(new PageImpl<>(List.of("a"), PageRequest.of(0, 1), 3)))
                .isEqualTo("{\"content\":[\"a\"],\"pageable\":{\"pageNumber\":0,\"pageSize\":1,\"sort\":" + sort
                        + ",\"offset\":0,\"paged\":true,\"unpaged\":false},\"last\":false,\"totalElements\":3,"
                        + "\"totalPages\":3,\"size\":1,\"number\":0,\"sort\":" + sort
                        + ",\"first\":true,\"numberOfElements\":1,\"empty\":false}");
    }

    @Test
    @DisplayName("o corpo de erro continua dizendo o caminho em instance")
    void shouldKeepProblemInstance() {
        client.get().uri("/api/v1/auth/nao-existe")
                .exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.instance").isEqualTo("/api/v1/auth/nao-existe");
    }

    @Test
    @DisplayName("a árvore JSON das fontes de cotação ainda é lida pelo WebClient")
    void shouldDecodeProviderTree() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = "{\"value\":[{\"rate\":5.4300}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            JsonNode tree = webClient.get()
                    .uri("http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort() + "/")
                    .retrieve().bodyToMono(JsonNode.class).block(Duration.ofSeconds(5));

            assertThat(tree.path("value").get(0).path("rate").decimalValue()).isEqualByComparingTo("5.43");
        } finally {
            server.stop(0);
        }
    }
}
