package br.com.economize.service.privacy;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * O ZIP pronto para envio, num arquivo temporário que só este objeto alcança.
 * Fechar apaga o arquivo e libera a próxima exportação da mesma pessoa.
 */
@Slf4j
public final class PreparedExport implements AutoCloseable {

    // o Netty enfileira até 128 pedaços por conexão: a 4 KB, um cliente parado
    // retém no máximo 512 KB dos 32 MB de memória direta da instância
    private static final int CHUNK_BYTES = 4096;

    private final FileChannel file;
    private final Runnable release;
    private final AtomicBoolean closed = new AtomicBoolean();

    PreparedExport(FileChannel file, Runnable release) {
        this.file = file;
        this.release = release;
    }

    public long size() {
        try {
            return file.size();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Lê o arquivo no ritmo de quem recebe; a leitura é bloqueante e fica fora das threads de rede. */
    public Flux<DataBuffer> content() {
        return DataBufferUtils.readByteChannel(() -> file, DefaultDataBufferFactory.sharedInstance, CHUNK_BYTES)
                .subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public void close() {
        // uma vez só: fechar de novo soltaria a vaga de uma exportação mais nova
        if (!closed.compareAndSet(false, true)) return;
        try {
            file.close();
        } catch (IOException e) {
            log.warn("Não foi possível fechar o arquivo temporário da exportação ({})",
                    e.getClass().getSimpleName());
        } finally {
            release.run();
        }
    }
}
