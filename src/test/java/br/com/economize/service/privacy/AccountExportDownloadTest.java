package br.com.economize.service.privacy;

import br.com.economize.model.User;
import br.com.economize.repository.UserRepository;
import br.com.economize.security.JwtUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * O download da exportação visto da rede: um cliente que para de ler não pode
 * custar nada aos outros.
 *
 * <p>O pool tem UMA conexão, então qualquer download que a segure derruba a
 * consulta seguinte. O ZIP passa de 10 MB de texto aleatório (não comprime)
 * para não caber nos buffers de rede: é isso que faz o servidor esperar pelo
 * cliente. Banco próprio, porque o contexto recria o schema ao subir.
 */
@AutoConfigureWebTestClient
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:export-download;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "spring.datasource.hikari.maximum-pool-size=1",
        "spring.datasource.hikari.connection-timeout=2000",
        "economize.privacy.export.directory=" + AccountExportDownloadTest.DIRECTORY,
        "economize.privacy.export.send-timeout=PT8S"
})
@DisplayName("LGPD: download lento ou interrompido da exportação")
class AccountExportDownloadTest {

    static final String DIRECTORY = "target/export-download-test";

    private static final int REPORTS = 64;
    private static final int REPORT_BYTES = 192 * 1024;
    private static final Duration PATIENCE = Duration.ofSeconds(15);

    @LocalServerPort private int port;
    @Autowired private WebTestClient client;
    @Autowired private UserRepository userRepository;
    @Autowired private JwtUtil jwtUtil;
    @Autowired private JdbcTemplate jdbc;

    private String token;

    @BeforeEach
    void accountWithALargeExport() {
        User user = newUser();
        token = jwtUtil.generateToken(user);
        Random random = new Random(7);
        byte[] noise = new byte[REPORT_BYTES];
        for (int i = 0; i < REPORTS; i++) {
            random.nextBytes(noise);
            jdbc.update("insert into reports (id, user_id, period, start_date, end_date, total_income, "
                            + "total_expense, summary, created_at) values (?, ?, 'MONTHLY', ?, ?, 0, 0, ?, ?)",
                    UUID.randomUUID(), user.getId(), OffsetDateTime.now(), OffsetDateTime.now(),
                    Base64.getEncoder().encodeToString(noise), OffsetDateTime.now());
        }
    }

    @Test
    @DisplayName("cliente parado no meio do download não segura a conexão do banco")
    void stalledDownloadLeavesTheConnectionFree() throws IOException {
        String someoneElse = jwtUtil.generateToken(newUser());

        try (Socket stalled = startDownload(token)) {
            client.get().uri("/api/v1/users/me")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + someoneElse)
                    .exchange()
                    .expectStatus().isOk();
            assertThat(stalled.isClosed()).isFalse();
        }
    }

    @Test
    @DisplayName("segunda exportação simultânea da mesma pessoa é recusada com 409; a de outra pessoa sai")
    void secondSimultaneousExportIsRefused() throws IOException {
        String someoneElse = jwtUtil.generateToken(newUser());

        try (Socket stalled = startDownload(token)) {
            export(token).expectStatus().isEqualTo(409)
                    .expectBody().jsonPath("$.detail")
                    .value(detail -> assertThat(detail.toString()).contains("exportação em andamento"));
            export(someoneElse).expectStatus().isOk().expectBody(byte[].class);
            assertThat(stalled.isClosed()).isFalse();
        }
    }

    @Test
    @DisplayName("quem desconecta no meio libera o arquivo e pode exportar de novo")
    void disconnectingReleasesTheExport() throws IOException {
        startDownload(token).close();

        // antes do limite de envio: quem libera aqui é a desconexão, não o relógio
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> startDownload(token).close());
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(filesLeft()).isEmpty());
    }

    @Test
    @DisplayName("passado o limite de envio, o servidor fecha a conexão parada e libera a exportação")
    void stalledDownloadIsCutAtTheLimit() throws IOException {
        try (Socket stalled = startDownload(token)) {
            // a vaga, e não o arquivo, diz que o limite passou: no Linux o nome some logo ao abrir
            await().atMost(PATIENCE).untilAsserted(() -> startDownload(token).close());
            await().atMost(PATIENCE).untilAsserted(() -> assertThat(filesLeft()).isEmpty());

            // o que já estava na rede ainda chega; o ZIP inteiro, não
            stalled.setSoTimeout((int) PATIENCE.toMillis());
            assertThat(drain(stalled.getInputStream())).isLessThan(10L * 1024 * 1024);
        }
    }

    // --- apoio ---

    /** Pede a exportação, lê só até o fim dos cabeçalhos e para de ler. */
    private Socket startDownload(String bearer) throws IOException {
        Socket socket = new Socket();
        try {
            requestExport(socket, bearer);
            return socket;
        } catch (IOException | AssertionError refused) {
            socket.close();
            throw refused;
        }
    }

    private void requestExport(Socket socket, String bearer) throws IOException {
        // antes do connect: é o que limita a janela anunciada ao servidor
        socket.setReceiveBufferSize(8 * 1024);
        socket.connect(new InetSocketAddress("localhost", port));
        socket.setSoTimeout((int) PATIENCE.toMillis());
        socket.getOutputStream().write(("GET /api/v1/users/me/export HTTP/1.1\r\nHost: localhost\r\n"
                + "Authorization: Bearer " + bearer + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        StringBuilder head = new StringBuilder();
        InputStream in = socket.getInputStream();
        while (head.indexOf("\r\n\r\n") < 0) {
            int next = in.read();
            assertThat(next).as("a resposta acabou antes dos cabeçalhos: %s", head).isNotNegative();
            head.append((char) next);
        }
        assertThat(head.toString()).startsWith("HTTP/1.1 200").containsIgnoringCase("application/zip");
    }

    /** Lê até o servidor fechar; estourar o tempo de leitura reprova, porque a conexão ficou aberta. */
    private static long drain(InputStream in) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        try {
            for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) total += read;
        } catch (SocketException reset) {
            // fechamento abrupto também é conexão fechada
        }
        return total;
    }

    private WebTestClient.ResponseSpec export(String bearer) {
        return client.mutate().responseTimeout(PATIENCE).build()
                .get().uri("/api/v1/users/me/export")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer)
                .exchange();
    }

    private static List<Path> filesLeft() throws IOException {
        try (Stream<Path> files = Files.list(Path.of(DIRECTORY))) {
            return files.toList();
        }
    }

    private User newUser() {
        return userRepository.save(User.builder()
                .name("Titular")
                .email("export-" + UUID.randomUUID() + "@economize.test")
                .password("nao-importa")
                .build());
    }
}
