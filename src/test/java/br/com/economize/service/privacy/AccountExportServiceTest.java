package br.com.economize.service.privacy;

import br.com.economize.exception.ResourceConflictException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.buffer.DataBufferUtils;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

@DisplayName("Entrega da exportação: arquivo temporário e uma por pessoa")
class AccountExportServiceTest {

    private static final Duration PATIENCE = Duration.ofSeconds(10);
    /** 3 MB: centenas de pedaços, para o envio passar por várias rodadas de leitura. */
    private static final byte[] ZIP = "conteudo do zip".repeat(200_000).getBytes(StandardCharsets.UTF_8);

    @TempDir private Path directory;

    private final UUID me = UUID.randomUUID();
    private final AccountDataExporter exporter = mock(AccountDataExporter.class);
    /** O último ZIP entregue a quem envia: fechado, {@code size()} falha. */
    private final AtomicReference<PreparedExport> sent = new AtomicReference<>();
    private AccountExportService service;

    @BeforeEach
    void exporterThatWritesTheZip() {
        doAnswer(call -> {
            call.<OutputStream>getArgument(1).write(ZIP);
            return null;
        }).when(exporter).write(any(), any());
        service = service(Duration.ofMinutes(5));
    }

    @Test
    @DisplayName("envio completo: chega o conteúdo inteiro, com a escrita já encerrada, e o arquivo some")
    void successfulDelivery() {
        AtomicBoolean writing = new AtomicBoolean();
        doAnswer(call -> {
            writing.set(true);
            call.<OutputStream>getArgument(1).write(ZIP);
            writing.set(false);
            return null;
        }).when(exporter).write(any(), any());
        AtomicReference<byte[]> received = new AtomicReference<>();

        deliver(export -> {
            assertThat(writing).isFalse();
            assertThat(export.size()).isEqualTo(ZIP.length);
            return DataBufferUtils.join(export.content()).doOnNext(buffer -> {
                byte[] bytes = new byte[buffer.readableByteCount()];
                buffer.read(bytes);
                received.set(bytes);
            }).then();
        }).block(PATIENCE);

        assertThat(received.get()).isEqualTo(ZIP);
        assertReleased();
    }

    @Test
    @DisplayName("falha no envio: o erro sobe e o arquivo some")
    void failedDelivery() {
        Mono<Void> delivery = deliver(export -> Mono.error(new IOException("rede")));

        assertThatThrownBy(() -> delivery.block(PATIENCE)).hasRootCauseInstanceOf(IOException.class);

        assertReleased();
    }

    @Test
    @DisplayName("falha ao ler o banco: nada é enviado e o arquivo some")
    void failedPreparation() {
        doAnswer(call -> {
            call.<OutputStream>getArgument(1).write(ZIP);
            throw new IllegalStateException("banco");
        }).when(exporter).write(any(), any());

        assertThatThrownBy(() -> deliver(export -> Mono.empty()).block(PATIENCE)).hasMessage("banco");

        assertThat(sent.get()).isNull();
        assertThat(files()).isEmpty();
        exporterThatWritesTheZip();
        deliver(export -> Mono.empty()).block(PATIENCE);
        assertReleased();
    }

    @Test
    @DisplayName("envio cancelado: o arquivo some")
    void cancelledDelivery() {
        Disposable delivery = deliver(export -> Mono.never()).subscribe();
        await().atMost(PATIENCE).until(() -> sent.get() != null);

        delivery.dispose();

        await().atMost(PATIENCE).untilAsserted(this::assertReleased);
    }

    @Test
    @DisplayName("envio que passa do limite é encerrado e o arquivo some")
    void deliveryPastTheLimit() {
        service = service(Duration.ofMillis(200));

        assertThatThrownBy(() -> deliver(export -> Mono.never()).block(PATIENCE))
                .hasCauseInstanceOf(TimeoutException.class);

        assertReleased();
    }

    @Test
    @DisplayName("segunda simultânea é recusada, sem soltar a vaga da primeira; outra pessoa exporta")
    void secondSimultaneousDeliveryIsRefused() {
        Disposable first = deliver(export -> Mono.never()).subscribe();
        await().atMost(PATIENCE).until(() -> sent.get() != null);

        // duas vezes: a recusa não pode liberar a vaga de quem está exportando
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> deliver(export -> Mono.empty()).block(PATIENCE))
                    .isInstanceOf(ResourceConflictException.class)
                    .hasMessage(AccountExportService.ALREADY_RUNNING_MESSAGE);
        }
        service.deliver(UUID::randomUUID, export -> Mono.empty()).block(PATIENCE);

        first.dispose();
        await().atMost(PATIENCE).untilAsserted(this::assertReleased);
        deliver(export -> Mono.empty()).block(PATIENCE);
    }

    @Test
    @DisplayName("fechar duas vezes não solta a vaga de uma exportação mais nova")
    void closingTwiceReleasesOnce() {
        deliver(export -> Mono.empty()).block(PATIENCE);
        PreparedExport old = sent.getAndSet(null);
        Disposable newer = deliver(export -> Mono.never()).subscribe();
        await().atMost(PATIENCE).until(() -> sent.get() != null);

        old.close();

        assertThatThrownBy(() -> deliver(export -> Mono.empty()).block(PATIENCE))
                .isInstanceOf(ResourceConflictException.class);
        newer.dispose();
        await().atMost(PATIENCE).untilAsserted(this::assertReleased);
    }

    @Test
    @DisplayName("ao subir, apaga exportações que sobraram e nada além delas")
    void leftoversAreDeletedAtStartup() throws IOException {
        Files.createFile(directory.resolve("economize-export-123.zip"));
        Path unrelated = Files.createFile(directory.resolve("outro.zip"));

        service.deleteLeftovers();

        assertThat(files()).containsExactly(unrelated);
    }

    // --- apoio ---

    private AccountExportService service(Duration sendTimeout) {
        return new AccountExportService(exporter, directory.toString(), sendTimeout);
    }

    private Mono<Void> deliver(Function<PreparedExport, Mono<Void>> send) {
        return service.deliver(() -> me, export -> {
            sent.set(export);
            return send.apply(export);
        });
    }

    /**
     * Sem nome no diretório e com o canal fechado. O canal importa por si: no
     * Linux o nome some ao abrir, e um canal esquecido ainda ocuparia o disco.
     */
    private void assertReleased() {
        assertThat(files()).isEmpty();
        assertThatThrownBy(() -> sent.get().size()).isInstanceOf(UncheckedIOException.class);
    }

    private List<Path> files() {
        try (Stream<Path> files = Files.list(directory)) {
            return files.toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
