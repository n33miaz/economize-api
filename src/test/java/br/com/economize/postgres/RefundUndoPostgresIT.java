package br.com.economize.postgres;

import br.com.economize.model.BankTransaction;
import br.com.economize.model.SweepRun;
import br.com.economize.model.User;
import br.com.economize.repository.BankTransactionRepository;
import br.com.economize.service.RefundReconciliationService;
import br.com.economize.service.WatchmanService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Duas passadas de estorno em outra moeda, desfeitas e varridas de novo.
 *
 * <p>As regras estão no RefundUndoTest. O que só este banco prova: as consultas
 * do desfazer e o registro da passada contra o schema das migrations, com cada
 * passo na própria transação.
 */
@DisplayName("Postgres: desfazer uma passada devolve só a parte dela")
class RefundUndoPostgresIT extends PostgresIntegrationBase {

    @Autowired
    private RefundReconciliationService refundService;

    @Autowired
    private WatchmanService watchmanService;

    @Autowired
    private BankTransactionRepository bankTransactionRepository;

    @Test
    @DisplayName("Desfeita a segunda passada, 0,10 da moeda original volta a contar; varrer de novo refaz")
    void desfazerEVarrerDeNovo() {
        User user = novoUsuario();
        UUID compra = linha(user, "-55.00", "-10.00", 12);
        linha(user, "55.44", "9.90", 14);
        UUID primeira = passada(user);
        linha(user, "0.56", "0.10", 15);
        UUID segunda = passada(user);
        assertThat(abatido(compra)).isEqualByComparingTo("55.00");

        watchmanService.undo(user.getEmail(), segunda);
        assertThat(abatido(compra)).isEqualByComparingTo("54.45");

        passada(user);
        assertThat(abatido(compra)).isEqualByComparingTo("55.00");

        watchmanService.undo(user.getEmail(), primeira);
        assertThat(abatido(compra)).isEqualByComparingTo("0.55");
    }

    @Test
    @DisplayName("Três terços: desfeito um, ficam as frações com as quatro casas; varrer de novo zera a compra")
    void fracoesComAsCasasDaColuna() {
        User user = novoUsuario();
        UUID compra = linha(user, "-10.00", "-3.00", 12);
        linha(user, "3.30", "1.00", 14);
        passada(user);
        linha(user, "3.40", "1.00", 15);
        UUID segunda = passada(user);
        linha(user, "3.50", "1.00", 16);
        passada(user);
        assertThat(abatido(compra)).isEqualByComparingTo("10.00");

        watchmanService.undo(user.getEmail(), segunda);
        assertThat(abatido(compra)).isEqualByComparingTo("6.6666");

        passada(user);
        assertThat(abatido(compra)).isEqualByComparingTo("10.00");
    }

    private UUID passada(User user) {
        RefundReconciliationService.Outcome feito = refundService.sweep(user.getEmail(), false);
        List<UUID> ids = feito.partials().stream()
                .flatMap(p -> Stream.of(p.purchaseId(), p.refundId())).toList();
        assertThat(ids).hasSize(2);
        return watchmanService.record(user, SweepRun.Kind.REFUND, 1, BigDecimal.ONE, ids).getId();
    }

    private BigDecimal abatido(UUID compra) {
        return jdbc.queryForObject("select refunded_amount from bank_transactions where id = ?",
                BigDecimal.class, compra);
    }

    private UUID linha(User user, String valor, String original, int dia) {
        boolean compra = valor.startsWith("-");
        return tx.execute(s -> bankTransactionRepository.save(BankTransaction.builder()
                .user(user).transactionId("it-" + UUID.randomUUID())
                .type(compra ? "DEBIT" : "CREDIT")
                .amount(new BigDecimal(valor))
                .originalAmount(new BigDecimal(original)).originalCurrency("USD")
                .description(compra ? "LOJA EXEMPLO" : "Estorno de \"LOJA EXEMPLO\"")
                .date(OffsetDateTime.of(2026, 8, dia, 12, 0, 0, 0, ZoneOffset.UTC))
                .reviewStatus(BankTransaction.ReviewStatus.CONFIRMED)
                .build()).getId());
    }
}
