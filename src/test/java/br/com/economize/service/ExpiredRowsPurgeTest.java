package br.com.economize.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("Purga dos vencidos: acessória para quem a chama")
class ExpiredRowsPurgeTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final ExpiredRowsPurge purge = new ExpiredRowsPurge(jdbc, transactions);

    @Test
    @DisplayName("comando que falha é desfeito e não chega a quem chamou")
    void aFailedStatementStaysHere() {
        when(jdbc.update(anyString(), any(Object[].class))).thenThrow(new CannotAcquireLockException("trava"));

        assertThatCode(() -> purge.purge(ExpiredRowsPurge.Table.TRUSTED_DEVICES)).doesNotThrowAnyException();

        verify(transactions).rollback(any());
    }

    @Test
    @DisplayName("sem conexão para abrir a transação, também não")
    void aFailedTransactionStaysHere() {
        when(transactions.getTransaction(any())).thenThrow(new CannotCreateTransactionException("sem conexão"));

        assertThatCode(() -> purge.purge(ExpiredRowsPurge.Table.PASSWORD_RESET_TOKENS)).doesNotThrowAnyException();
    }
}
