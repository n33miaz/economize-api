package br.com.economize.service.privacy;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Quais tabelas existem no banco conectado.
 *
 * <p>Existe por causa de uma diferença real entre produção e teste: o H2 da
 * suíte monta o schema pelo mapeamento JPA, e tabela sem entidade (como
 * {@code sweep_run_items}, só lida por SQL nativo) não existe lá. Exportar e
 * apagar pulam a tabela ausente em vez de quebrar; no Postgres todas existem.
 * Lido uma vez: o schema não muda com a aplicação no ar.
 *
 * <p>Pelo {@link JdbcTemplate}, e não direto do {@link DataSource}: quem pergunta
 * já está numa transação, e uma segunda conexão aqui travaria o pool cheio de
 * exportações que esperam umas pelas outras.
 */
@Component
public class SchemaTables {

    private final JdbcTemplate jdbc;
    private volatile Set<String> names;

    public SchemaTables(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    public boolean exists(String table) {
        return names().contains(table.toLowerCase(Locale.ROOT));
    }

    private Set<String> names() {
        Set<String> loaded = names;
        if (loaded != null) return loaded;
        names = jdbc.execute((ConnectionCallback<Set<String>>) connection -> {
            Set<String> found = new HashSet<>();
            try (ResultSet rs = connection.getMetaData().getTables(null, null, "%", new String[]{"TABLE"})) {
                while (rs.next()) found.add(rs.getString("TABLE_NAME").toLowerCase(Locale.ROOT));
            }
            return Set.copyOf(found);
        });
        return names;
    }
}
