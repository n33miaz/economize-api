package br.com.economize.postgres;

import br.com.economize.model.User;
import br.com.economize.service.AccountMergeService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A fusão de contas contra as FKs e os CHECKs de verdade.
 *
 * <p>Apagar a origem dispara {@code SET NULL} e {@code CASCADE} que o H2 da
 * suíte não tem. Um deles nem limpa o vínculo: a preferência "pago no cartão"
 * sem o cartão viola o CHECK da V38, e o banco recusa a fusão inteira.
 */
@DisplayName("Postgres: a fusão de contas não perde o que apontava para a origem")
class AccountMergePostgresIT extends PostgresIntegrationBase {

    /** Colunas que não são vínculo com uma conta nossa, apesar do nome. */
    private static final List<String> NOT_A_LINK = List.of("connector_accounts.provider_account_id");

    @Autowired
    private AutowireCapableBeanFactory beans;

    @Test
    @DisplayName("todo vínculo com a origem passa para o destino")
    void movesEveryLink() {
        User user = novoUsuario();
        UUID origem = cartao(user, null);
        UUID destino = cartao(user, UUID.randomUUID());
        UUID virtual = cartao(user, null);
        jdbc.update("update connector_accounts set credit_limit_shared_with = ? where id = ?", origem, virtual);
        jdbc.update("insert into purchase_preferences (user_id, cadence, payment_mode, card_account_id) "
                + "values (?, 'MONTHLY', 'CARD', ?)", user.getId(), origem);
        jdbc.update("insert into invoice_reserves (user_id, card_account_id, reference, amount, held_in_account_id) "
                + "values (?, ?, '2026-09', 300, ?)", user.getId(), origem, origem);
        jdbc.update("insert into investment_positions (user_id, source, name, type, current_value, account_id) "
                + "values (?, 'MANUAL', 'Título de exemplo', 'FIXED_INCOME', 1000, ?)", user.getId(), origem);
        jdbc.update("insert into card_bills (user_id, account_id, external_id, closing_date) "
                + "values (?, ?, 'fatura', date '2026-08-08')", user.getId(), origem);
        jdbc.update("insert into bank_transactions (user_id, account_id, transaction_id, date, amount, type, "
                + "description) values (?, ?, ?, now(), -10, 'DEBIT', 'COMPRA')",
                user.getId(), origem, UUID.randomUUID().toString());
        UUID casa = jdbc.queryForObject("insert into family_groups (name, owner_user_id) values ('Casa', ?) "
                + "returning id", UUID.class, user.getId());
        UUID membro = jdbc.queryForObject("insert into family_members (group_id, user_id, role) "
                + "values (?, ?, 'OWNER') returning id", UUID.class, casa, user.getId());
        jdbc.update("insert into family_member_shared_accounts (member_id, account_id) values (?, ?)",
                membro, origem);

        // Vínculo novo no schema falha aqui até alguém decidir o que a fusão faz com ele
        List<String> links = accountLinks();
        assertThat(links).allSatisfy(link -> assertThat(count(link, origem)).as(link).isEqualTo(1));

        AccountMergeService service = beans.createBean(AccountMergeService.class);
        tx.executeWithoutResult(s -> service.merge(user.getEmail(), origem, destino));

        assertThat(links).allSatisfy(link -> {
            assertThat(count(link, origem)).as(link).isZero();
            assertThat(count(link, destino)).as(link).isEqualTo(1);
        });
    }

    /** Toda coluna com FK para a conta, mais as que só o nome denuncia (a V19 não tem FK, de propósito). */
    private List<String> accountLinks() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select c.conrelid::regclass::text as tabela, a.attname::text as coluna
                  from pg_constraint c
                  join pg_attribute a on a.attrelid = c.conrelid and a.attnum = any (c.conkey)
                 where c.contype = 'f' and c.confrelid = 'connector_accounts'::regclass
                union
                select table_name::text, column_name::text
                  from information_schema.columns
                 where table_schema = 'public' and column_name like '%account\\_id'
                """);
        return rows.stream()
                .map(row -> row.get("tabela") + "." + row.get("coluna"))
                .filter(link -> !NOT_A_LINK.contains(link))
                .sorted()
                .toList();
    }

    private int count(String link, UUID accountId) {
        String[] parts = link.split("\\.");
        Integer total = jdbc.queryForObject(
                "select count(*) from " + parts[0] + " where " + parts[1] + " = ?", Integer.class, accountId);
        return total == null ? 0 : total;
    }

    private UUID cartao(User user, UUID providerItem) {
        UUID item = providerItem == null ? null : jdbc.queryForObject(
                "insert into pluggy_items (user_id, item_id) values (?, ?) returning id",
                UUID.class, user.getId(), providerItem.toString());
        return jdbc.queryForObject("insert into connector_accounts "
                        + "(user_id, pluggy_item_id, provider_account_id, name, type) "
                        + "values (?, ?, ?, 'Cartão ····1311', 'CREDIT_CARD') returning id",
                UUID.class, user.getId(), item, "prov-" + UUID.randomUUID());
    }
}
