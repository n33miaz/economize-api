package br.com.economize.postgres;

import br.com.economize.model.User;
import br.com.economize.service.AccountMergeService;
import br.com.economize.service.ConnectorAccountService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * O limite compartilhado tem um degrau só, mesmo com dois pedidos ao mesmo tempo.
 *
 * <p>Cada pedido grava numa linha diferente, então o banco sozinho não faz um
 * esperar o outro: quem garante isso é a trava da linha do usuário.
 */
@DisplayName("Postgres: dois pedidos simultâneos não montam corrente de limite")
class SharedLimitPostgresIT extends PostgresIntegrationBase {

    private static final int RODADAS = 20;

    @Autowired
    private AutowireCapableBeanFactory beans;

    private ConnectorAccountService accounts;
    private AccountMergeService merges;
    private User user;

    @BeforeEach
    void servicos() {
        accounts = beans.createBean(ConnectorAccountService.class);
        merges = beans.createBean(AccountMergeService.class);
        user = novoUsuario();
    }

    /** Sem transação em volta: a que protege a declaração é a do próprio serviço. */
    @Test
    @DisplayName("duas declarações soltas juntas não deixam corrente nem volta")
    void simultaneousDeclarationsKeepOneStep() throws Exception {
        for (int i = 0; i < RODADAS; i++) {
            UUID a = cartao();
            UUID b = cartao();
            UUID c = cartao();
            juntas(() -> declarar(a, b), () -> declarar(b, c));
            assertThat(correntes()).as("corrente, rodada %d", i).isZero();

            UUID d = cartao();
            UUID e = cartao();
            juntas(() -> declarar(d, e), () -> declarar(e, d));
            assertThat(correntes()).as("volta, rodada %d", i).isZero();
        }
    }

    @Test
    @DisplayName("a segunda declaração espera a primeira e é recusada")
    void secondDeclarationWaitsAndIsRefused() {
        UUID a = cartao();
        UUID b = cartao();
        UUID c = cartao();

        assertThatThrownBy(() -> comTravaSegura(() -> declarar(a, b), () -> declarar(b, c)))
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasStackTraceContaining("Outros cartões já usam o limite deste");

        assertThat(donoDoLimite(a)).isEqualTo(b);
        assertThat(donoDoLimite(b)).isNull();
    }

    @Test
    @DisplayName("a fusão espera a declaração e segue o dono do limite que ela gravou")
    void mergeWaitsForDeclaration() throws Exception {
        UUID origem = cartao();
        UUID destino = cartao();
        UUID dono = cartao();
        UUID virtual = cartao();
        declarar(virtual, origem);

        comTravaSegura(() -> declarar(destino, dono), () -> fundir(origem, destino));

        assertThat(donoDoLimite(virtual)).isEqualTo(dono);
        assertThat(donoDoLimite(destino)).isEqualTo(dono);
    }

    @Test
    @DisplayName("a declaração espera a fusão e vê os ponteiros que ela moveu")
    void declarationWaitsForMerge() {
        UUID origem = cartao();
        UUID destino = cartao();
        UUID dono = cartao();
        UUID virtual = cartao();
        declarar(virtual, origem);

        assertThatThrownBy(() -> comTravaSegura(() -> fundir(origem, destino), () -> declarar(destino, dono)))
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasStackTraceContaining("Outros cartões já usam o limite deste");

        assertThat(donoDoLimite(virtual)).isEqualTo(destino);
        assertThat(donoDoLimite(destino)).isNull();
    }

    /** Solta as duas pelo mesmo portão e espera as duas; a recusa de uma delas é resultado válido. */
    private static void juntas(Runnable primeira, Runnable segunda) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch prontas = new CountDownLatch(2);
            CountDownLatch portao = new CountDownLatch(1);
            List<Future<?>> futuros = new ArrayList<>();
            for (Runnable tarefa : List.of(primeira, segunda)) {
                futuros.add(pool.submit(() -> {
                    prontas.countDown();
                    assertThat(portao.await(ESPERA_SEGUNDOS, TimeUnit.SECONDS)).isTrue();
                    try {
                        tarefa.run();
                    } catch (IllegalArgumentException recusada) {
                        // quem chegou depois vê o ponteiro da outra
                    }
                    return null;
                }));
            }
            assertThat(prontas.await(ESPERA_SEGUNDOS, TimeUnit.SECONDS)).isTrue();
            portao.countDown();
            for (Future<?> futuro : futuros) futuro.get(ESPERA_SEGUNDOS, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    private UUID declarar(UUID conta, UUID dono) {
        return accounts.declareCreditLimit(user.getEmail(), conta, null, dono).getId();
    }

    private UUID fundir(UUID origem, UUID destino) {
        merges.merge(user.getEmail(), origem, destino);
        return destino;
    }

    /** Contas do usuário que apontam para uma conta que também aponta. */
    private int correntes() {
        Integer total = jdbc.queryForObject("""
                select count(*) from connector_accounts a
                  join connector_accounts dono on dono.id = a.credit_limit_shared_with
                 where a.user_id = ? and dono.credit_limit_shared_with is not null
                """, Integer.class, user.getId());
        return total == null ? 0 : total;
    }

    private UUID donoDoLimite(UUID conta) {
        return jdbc.queryForObject("select credit_limit_shared_with from connector_accounts where id = ?",
                UUID.class, conta);
    }

    private UUID cartao() {
        return jdbc.queryForObject("insert into connector_accounts (user_id, provider_account_id, name, type) "
                        + "values (?, ?, 'Cartão de exemplo', 'CREDIT_CARD') returning id",
                UUID.class, user.getId(), "prov-" + UUID.randomUUID());
    }
}
