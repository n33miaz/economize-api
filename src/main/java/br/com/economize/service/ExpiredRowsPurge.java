package br.com.economize.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * A purga oportunista dos vencidos: sem job agendado no projeto, é na hora de
 * gravar uma linha nova que as vencidas, de TODAS as contas, saem da tabela.
 *
 * <p>Como ela mexe em linhas de outras contas, não pode segurar nem esperar
 * ninguém. Roda sempre em transação própria e curta, que confirma antes da
 * escrita principal; e pula a linha que outra transação segura
 * ({@code skip locked}), que fica para a próxima purga. Quem chama o faz ANTES
 * de abrir a própria transação: dentro dela, a purga ocuparia uma segunda
 * conexão.
 */
@Slf4j
@Component
public class ExpiredRowsPurge {

    /** As tabelas purgadas pela validade, todas com {@code id} e {@code expires_at}. */
    public enum Table {
        PASSWORD_RESET_TOKENS("password_reset_tokens"),
        TRUSTED_DEVICES("trusted_devices"),
        FAMILY_INVITES("family_invites");

        private final String deleteExpired;

        Table(String name) {
            this.deleteExpired = "delete from " + name + " where id in (select id from " + name
                    + " where expires_at < ? for update skip locked)";
        }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public ExpiredRowsPurge(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Nunca falha para quem chama: vencido que fica na tabela já não vale, e o
     * login, a senha nova e o convite não dependem dele ter saído.
     */
    public void purge(Table table) {
        try {
            transaction.executeWithoutResult(status ->
                    jdbc.update(table.deleteExpired, OffsetDateTime.now(ZoneOffset.UTC)));
        } catch (RuntimeException e) {
            log.warn("Purga dos vencidos de {} falhou ({}); fica para a próxima",
                    table, e.getClass().getSimpleName());
        }
    }
}
