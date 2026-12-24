package br.com.economize.postgres;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tables of {@code public} are closed to the roles behind the database
 * provider's public API ({@code anon} and {@code authenticated}).
 *
 * <p>The database shared by the suite has neither role and its user is a
 * superuser, which skips every check under test. Each scenario therefore gets
 * its own database in the same container, shaped like the hosted one: both API
 * roles hold default privileges on {@code public} before the first migration,
 * and the application connects as a plain owner.
 */
@DisplayName("Postgres: public tables are closed to the public API roles")
class PublicTablesClosedPostgresIT extends PostgresIntegrationBase {

    /** Last migration before the one that closes the tables. */
    private static final String BEFORE = "45";

    /**
     * Flyway keeps this table open while a migration runs, so no migration can
     * alter it. It is closed by the revoked privileges alone.
     */
    private static final String HISTORY = "flyway_schema_history";

    private static final String ALL_PRIVILEGES =
            "SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER";

    private static final String WITHOUT_ROW_SECURITY = """
            select c.relname::text from pg_class c
            where c.relnamespace = 'public'::regnamespace
              and c.relkind in ('r', 'p') and not c.relrowsecurity
            order by 1""";

    /** One database: {@code admin} is a superuser, {@code app} owns the tables. */
    private record Hosted(JdbcTemplate admin, JdbcTemplate app, Flyway before, Flyway latest) {
    }

    @Test
    @DisplayName("Every table of public has row level security, without FORCE")
    void everyPublicTableHasRowLevelSecurity() {
        assertThat(jdbc.queryForList(WITHOUT_ROW_SECURITY, String.class))
                .as("a migration that creates a table must also run "
                        + "ALTER TABLE <table> ENABLE ROW LEVEL SECURITY")
                .containsExactly(HISTORY);
        assertThat(jdbc.queryForList("""
                select relname::text from pg_class
                where relnamespace = 'public'::regnamespace and relforcerowsecurity""", String.class))
                .as("FORCE would hide the rows from the application itself")
                .isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"anon", "authenticated"})
    @DisplayName("The API role reads and writes before the migration and is refused after it")
    void apiRoleLosesAccess(String role) {
        Hosted db = hosted();
        db.before().migrate();
        db.app().execute("create sequence existing_seq");
        addUser(db.app(), "before@economize.test");

        assertThat(asRole(db, role, "update users set name = 'changed'")).isEqualTo(1);
        assertThat(db.app().queryForObject("select name from users", String.class)).isEqualTo("changed");

        db.latest().migrate();

        assertRefused(db, role, "select * from users");
        assertRefused(db, role, "update users set name = 'again'");
        assertThat(db.admin().queryForList("""
                select relname::text from pg_class
                where relnamespace = 'public'::regnamespace and relkind in ('r', 'p')
                  and has_table_privilege(?, oid, ?)""", String.class, role, ALL_PRIVILEGES))
                .isEmpty();
        assertThat(db.admin().queryForObject(
                "select has_sequence_privilege(?, 'existing_seq', 'USAGE, SELECT, UPDATE')",
                Boolean.class, role)).isFalse();
    }

    @Test
    @DisplayName("The application keeps reading and writing as the owner of the tables")
    void ownerKeepsAccess() {
        Hosted db = hosted();
        db.before().migrate();
        addUser(db.app(), "before@economize.test");

        db.latest().migrate();

        assertThat(db.app().queryForList(WITHOUT_ROW_SECURITY, String.class)).containsExactly(HISTORY);
        addUser(db.app(), "after@economize.test");
        assertThat(db.app().update("update users set name = 'owner'")).isEqualTo(2);
        assertThat(db.app().queryForList("select email from users where name = 'owner'", String.class))
                .containsExactlyInAnyOrder("before@economize.test", "after@economize.test");
        assertThat(db.app().update("delete from users")).isEqualTo(2);
        db.latest().validate();
    }

    @Test
    @DisplayName("Row level security still hides the rows if the privileges come back")
    void rowsStayHiddenIfPrivilegesComeBack() {
        Hosted db = hosted();
        db.latest().migrate();
        addUser(db.app(), "hidden@economize.test");
        db.admin().execute("grant all on all tables in schema public to anon");

        assertThat(asRole(db, "anon", "update users set name = 'changed'")).isZero();
        assertThat(asRole(db, "anon", "delete from users")).isZero();
    }

    @Test
    @DisplayName("Objects created after the migration start closed")
    void newObjectsStartClosed() {
        Hosted db = hosted();
        db.latest().migrate();
        db.app().execute("create table later (id int)");
        db.app().execute("create sequence later_seq");
        db.app().execute("create function later_fn() returns int language sql as 'select 1'");

        assertRefused(db, "anon", "insert into later values (1)");
        assertThat(db.admin().queryForObject(
                "select has_sequence_privilege('anon', 'later_seq', 'USAGE, SELECT, UPDATE')",
                Boolean.class)).isFalse();
        // PUBLIC may run any function by default; what must be gone is the direct grant
        assertThat(db.admin().queryForObject("""
                select count(*) from pg_proc p, aclexplode(p.proacl) a
                where p.proname = 'later_fn'
                  and a.grantee in ('anon'::regrole, 'authenticated'::regrole)""", Long.class)).isZero();
    }

    @Test
    @DisplayName("Stops, changing nothing, when the application does not own a table")
    void stopsWhenTableBelongsToAnotherRole() {
        Hosted db = hosted();
        db.before().migrate();
        db.admin().execute("alter table wishes owner to current_user");

        assertThatThrownBy(() -> db.latest().migrate())
                .isInstanceOf(FlywayException.class)
                .hasMessageContaining("does not own")
                .hasMessageContaining("wishes");

        assertThat(db.admin().queryForObject("""
                select count(*) from pg_class
                where relnamespace = 'public'::regnamespace and relrowsecurity""", Long.class)).isZero();
        assertThat(asRole(db, "anon", "update users set name = 'changed'")).isZero();
    }

    private Hosted hosted() {
        String name = "hosted_" + UUID.randomUUID().toString().replace("-", "");
        // Roles belong to the whole server, so they outlive each scenario
        for (String role : List.of("anon nologin", "authenticated nologin", "app_owner login password 'app'")) {
            jdbc.execute("""
                    do $$ begin create role %s;
                    exception when duplicate_object then null; end $$""".formatted(role));
        }
        jdbc.execute("create database " + name + " owner app_owner");

        String url = jdbc.execute((java.sql.Connection c) -> {
            DatabaseMetaData meta = c.getMetaData();
            return meta.getURL();
        }).replace("/economize_it", "/" + name);
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(url, "economize", "economize"));
        DriverManagerDataSource appSource = new DriverManagerDataSource(url, "app_owner", "app");
        JdbcTemplate app = new JdbcTemplate(appSource);

        app.execute("grant usage on schema public to anon, authenticated");
        for (String kind : List.of("tables", "sequences", "functions")) {
            app.execute("alter default privileges in schema public grant all on "
                    + kind + " to anon, authenticated");
        }
        return new Hosted(admin, app,
                Flyway.configure().dataSource(appSource).target(BEFORE).load(),
                Flyway.configure().dataSource(appSource).load());
    }

    private static void addUser(JdbcTemplate app, String email) {
        app.update("insert into users (name, email, password) values ('Synthetic', ?, 'unused')", email);
    }

    /** Runs one write as {@code role} and returns the number of rows it reached. */
    private static int asRole(Hosted db, String role, String sql) {
        Integer rows = db.admin().execute((java.sql.Connection c) -> {
            try (Statement s = c.createStatement()) {
                s.execute("set role " + role);
                s.execute(sql);
                return s.getUpdateCount();
            }
        });
        return rows == null ? 0 : rows;
    }

    private static void assertRefused(Hosted db, String role, String sql) {
        assertThatThrownBy(() -> asRole(db, role, sql))
                .rootCause()
                .isInstanceOfSatisfying(SQLException.class,
                        e -> assertThat(e.getSQLState()).as("insufficient_privilege").isEqualTo("42501"));
    }
}
