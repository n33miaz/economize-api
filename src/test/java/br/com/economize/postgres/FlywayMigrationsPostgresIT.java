package br.com.economize.postgres;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * O Flyway sozinho no classpath não se configura desde o Spring Boot 4: a
 * aplicação subiria calada, sem aplicar migration nenhuma.
 */
@DisplayName("Migrations num banco vazio")
class FlywayMigrationsPostgresIT extends PostgresIntegrationBase {

    @Test
    @DisplayName("todos os arquivos de migration foram aplicados, com sucesso")
    void shouldApplyEveryMigration() throws Exception {
        List<String> files = Arrays.stream(new PathMatchingResourcePatternResolver()
                        .getResources("classpath:db/migration/V*__*.sql"))
                .map(Resource::getFilename)
                .toList();

        assertThat(files).isNotEmpty();
        assertThat(jdbc.queryForList(
                "select script from flyway_schema_history where success and version is not null", String.class))
                .containsExactlyInAnyOrderElementsOf(files);
    }
}
