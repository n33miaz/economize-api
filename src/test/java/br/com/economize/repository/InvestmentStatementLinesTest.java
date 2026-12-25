package br.com.economize.repository;

import br.com.economize.model.BankTransaction;
import br.com.economize.model.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * As linhas que a tela de investimentos soma são as mesmas que contam em toda
 * outra soma: a regra é {@link BankTransaction#countsInTotals()}, e o valor é
 * {@link BankTransaction#getNetAmount()}.
 */
@DataJpaTest
@DisplayName("Linhas do extrato para investimentos: só o que conta nas somas")
class InvestmentStatementLinesTest {

    private static final OffsetDateTime DIA = OffsetDateTime.of(2026, 7, 10, 12, 0, 0, 0, ZoneOffset.UTC);
    private static final OffsetDateTime INICIO = DIA.minusDays(1);
    private static final OffsetDateTime FIM = DIA.plusDays(1);

    @Autowired
    private BankTransactionRepository repository;
    @Autowired
    private TestEntityManager em;

    private User dono;

    @BeforeEach
    void setUp() {
        dono = em.persist(User.builder().name("Dono").email("dono@economize.test").password("nao-importa")
                .createdAt(DIA).build());
    }

    @Test
    @DisplayName("a cópia descartada e a linha estornada ficam de fora")
    void descartadaEEstornadaFicamDeFora() {
        BankTransaction normal = aplicacao("0");
        aplicacao("0").setIgnored(true);
        aplicacao("0").setRefunded(true);
        em.flush();

        assertThat(repository.findStatementLines(dono.getId(), INICIO, FIM))
                .extracting(BankTransactionRepository.StatementLine::getId)
                .containsExactly(normal.getId());
    }

    @Test
    @DisplayName("o líquido desconta o estorno parcial, não troca de sinal e é o mesmo da entidade")
    void liquidoDoEstornoParcial() {
        for (String abatido : new String[]{"0", "300.00", "1200.00"}) {
            aplicacao(abatido);
        }
        em.flush();

        assertThat(repository.findStatementLines(dono.getId(), INICIO, FIM)).hasSize(3).allSatisfy(linha -> {
            BankTransaction gravada = em.find(BankTransaction.class, linha.getId());
            assertThat(linha.getAmount()).isEqualByComparingTo("-1000.00");
            assertThat(linha.getNetAmount()).isEqualByComparingTo(gravada.getNetAmount());
        });
    }

    private BankTransaction aplicacao(String abatido) {
        return em.persist(BankTransaction.builder().user(dono).transactionId("ext-" + UUID.randomUUID())
                .date(DIA).description("Aplicacao CDB").type("DEBIT").amount(new BigDecimal("-1000.00"))
                .refundedAmount(new BigDecimal(abatido)).build());
    }
}
