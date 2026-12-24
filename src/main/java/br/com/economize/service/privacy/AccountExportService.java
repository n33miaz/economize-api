package br.com.economize.service.privacy;

import br.com.economize.exception.ResourceConflictException;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * Entrega a exportação em dois passos: primeiro o ZIP inteiro vai para um
 * arquivo temporário e a transação termina; só depois ele é enviado.
 *
 * <p><b>Por que não direto do banco para a resposta.</b> O ritmo do envio é o
 * do cliente, e quem para de ler seguraria a transação, e com ela uma conexão
 * do pool, por tempo indeterminado. Em arquivo e não em memória porque a
 * instância é pequena e a conta pode ser grande.
 *
 * <p><b>O arquivo não sobrevive ao envio.</b> Nome aleatório, só o dono lê, e
 * aberto com {@code DELETE_ON_CLOSE}: no Linux o nome some assim que o arquivo
 * abre, então nem um processo morto no meio deixa dados pessoais no disco. A
 * varredura ao subir cobre os sistemas em que o nome dura até o fechamento.
 *
 * <p><b>Uma exportação por pessoa.</b> A vaga fica em memória, como a da
 * sincronização bancária, porque a API roda em uma instância só. Com réplicas,
 * passaria a valer por réplica.
 */
@Slf4j
@Service
public class AccountExportService {

    static final String ALREADY_RUNNING_MESSAGE =
            "Já existe uma exportação em andamento. Aguarde ela terminar e tente de novo.";

    private static final String FILE_PREFIX = "economize-export-";
    private static final String FILE_SUFFIX = ".zip";

    private final AccountDataExporter exporter;
    private final Path directory;
    private final Duration sendTimeout;
    private final Set<UUID> running = ConcurrentHashMap.newKeySet();

    public AccountExportService(
            AccountDataExporter exporter,
            @Value("${economize.privacy.export.directory:${java.io.tmpdir}}") String directory,
            @Value("${economize.privacy.export.send-timeout:PT5M}") Duration sendTimeout) {
        this.exporter = exporter;
        this.directory = Path.of(directory);
        this.sendTimeout = sendTimeout;
    }

    /** Apaga o que um processo interrompido tenha deixado. Falhar aqui não impede a API de subir. */
    @PostConstruct
    void deleteLeftovers() {
        try {
            Files.createDirectories(directory);
            try (DirectoryStream<Path> files =
                         Files.newDirectoryStream(directory, FILE_PREFIX + "*" + FILE_SUFFIX)) {
                for (Path file : files) Files.deleteIfExists(file);
            }
        } catch (IOException e) {
            log.warn("Não foi possível limpar exportações antigas ({})", e.getClass().getSimpleName());
        }
    }

    /**
     * Prepara o ZIP de {@code owner} e o passa a {@code send}. O arquivo e a
     * vaga da pessoa são liberados quando o envio termina, falha, é cancelado
     * ou passa do limite de tempo, caso em que o resultado é {@link TimeoutException}.
     */
    public Mono<Void> deliver(Callable<UUID> owner, Function<PreparedExport, Mono<Void>> send) {
        return Mono.using(
                        () -> prepare(owner.call()),
                        export -> send.apply(export).timeout(sendTimeout)
                                .doOnError(TimeoutException.class, tooSlow ->
                                        log.warn("Envio da exportação encerrado: passou de {}", sendTimeout)),
                        PreparedExport::close)
                .subscribeOn(Schedulers.boundedElastic());
    }

    private PreparedExport prepare(UUID userId) throws IOException {
        // fora do try: a recusa não pode soltar a vaga de quem está exportando
        if (!running.add(userId)) throw new ResourceConflictException(ALREADY_RUNNING_MESSAGE);
        try {
            return new PreparedExport(writeToFile(userId), () -> running.remove(userId));
        } catch (Throwable e) {
            running.remove(userId);
            throw e;
        }
    }

    private FileChannel writeToFile(UUID userId) throws IOException {
        Path path = Files.createTempFile(directory, FILE_PREFIX, FILE_SUFFIX);
        FileChannel file = FileChannel.open(path,
                StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE);
        try {
            OutputStream out = new BufferedOutputStream(Channels.newOutputStream(file));
            exporter.write(userId, out);
            out.flush();
            return file.position(0);
        } catch (Throwable e) {
            file.close();
            throw e;
        }
    }
}
