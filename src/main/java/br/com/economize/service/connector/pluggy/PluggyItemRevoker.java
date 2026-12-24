package br.com.economize.service.connector.pluggy;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Apaga itens no Pluggy (revoga o consentimento bancário) depois que as linhas
 * locais já sumiram. Best-effort: falha do agregador vira aviso no log, nunca
 * erro para quem pediu — o item órfão expira lá por inatividade.
 *
 * <p><b>Thread própria, de propósito.</b> Quando o cliente desconecta, o
 * WebFlux cancela a requisição e interrompe a thread dela, e todo
 * {@code block()} seguinte falha. Aqui isso perderia os ids para sempre: não
 * sobra linha local de onde tentar de novo.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "economize.pluggy.enabled", havingValue = "true")
@RequiredArgsConstructor
public class PluggyItemRevoker {

    private final PluggyClient pluggyClient;

    /** Só volta quando todas as remoções terminaram, com ou sem o cliente do outro lado. */
    public void revoke(List<String> itemIds) {
        if (itemIds.isEmpty() || !pluggyClient.isConfigured()) return;
        // join, e não get: o join não desiste quando a thread da requisição é
        // interrompida. Fora do boundedElastic para não esperar vaga no mesmo
        // pool que quem chama está ocupando
        CompletableFuture.runAsync(() -> deleteAll(itemIds), PluggyItemRevoker::startThread).join();
    }

    private static void startThread(Runnable task) {
        Thread thread = new Thread(task, "pluggy-revoke");
        thread.setDaemon(true);
        thread.start();
    }

    private void deleteAll(List<String> itemIds) {
        try {
            String apiKey = pluggyClient.authenticate();
            for (String itemId : itemIds) {
                try {
                    pluggyClient.deleteItem(apiKey, itemId);
                } catch (Exception e) {
                    // sem id, sem stack e sem corpo no log: identificador de
                    // terceiro e possível credencial
                    log.warn("Removido localmente, mas o Pluggy não confirmou a remoção de um item ({})",
                            e.getClass().getSimpleName());
                }
            }
        } catch (Exception e) {
            log.warn("Removido localmente, mas não foi possível falar com o Pluggy ({})",
                    e.getClass().getSimpleName());
        }
    }
}
