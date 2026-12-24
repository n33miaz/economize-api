-- Closes the tables of public to the roles behind the database provider's
-- public API (anon and authenticated).
--
-- Tables created by SQL have no row level security, and the provider grants
-- both roles access to everything in public. If that API is on, the project's
-- public key is enough to read or change the data. The application never uses
-- it: it connects as the owner of the tables.
--
-- Two independent locks: the privileges are revoked, and row level security
-- without any policy hides every row from whoever is not the owner. FORCE stays
-- off because it would hide the rows from the application too.
--
-- flyway_schema_history has only the first lock. Flyway holds that table open in
-- another connection while this runs, so altering it here would wait forever.
--
-- A migration that creates a table must also enable row level security on it.

-- Give up instead of queueing the live application behind a long wait
SET LOCAL lock_timeout = '10s';

DO $$
DECLARE
    foreign_tables text;
    item record;
    api_role text;
BEGIN
    -- Only the owner skips row level security. Enabling it on a table that
    -- belongs to someone else would cut the application off from its own data.
    SELECT string_agg(c.relname, ', ' ORDER BY c.relname) INTO foreign_tables
    FROM pg_class c
    WHERE c.relnamespace = 'public'::regnamespace
      AND c.relkind IN ('r', 'p')
      AND NOT pg_has_role(current_user, c.relowner, 'USAGE');
    IF foreign_tables IS NOT NULL THEN
        RAISE EXCEPTION 'role % does not own these tables of public: %. Nothing was changed.',
            current_user, foreign_tables
            USING HINT = 'Make the application role the owner of the tables and deploy again.';
    END IF;

    FOR item IN
        SELECT c.oid::regclass AS name
        FROM pg_class c
        WHERE c.relnamespace = 'public'::regnamespace
          AND c.relkind IN ('r', 'p')
          AND c.relname <> 'flyway_schema_history'
        ORDER BY c.relname
    LOOP
        EXECUTE format('ALTER TABLE %s ENABLE ROW LEVEL SECURITY, NO FORCE ROW LEVEL SECURITY', item.name);
    END LOOP;

    -- The roles exist only on the hosted database
    FOR api_role IN
        SELECT rolname FROM pg_roles WHERE rolname IN ('anon', 'authenticated')
    LOOP
        EXECUTE format('REVOKE ALL ON ALL TABLES IN SCHEMA public FROM %I', api_role);
        EXECUTE format('REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM %I', api_role);

        -- One by one: functions of an extension may belong to another role, and
        -- revoking on those would fail
        FOR item IN
            SELECT p.oid::regprocedure AS name
            FROM pg_proc p
            WHERE p.pronamespace = 'public'::regnamespace
              AND pg_has_role(current_user, p.proowner, 'USAGE')
        LOOP
            EXECUTE format('REVOKE ALL ON ROUTINE %s FROM %I', item.name, api_role);
        END LOOP;

        EXECUTE format('ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON TABLES FROM %I', api_role);
        EXECUTE format('ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON SEQUENCES FROM %I', api_role);
        EXECUTE format('ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON FUNCTIONS FROM %I', api_role);
    END LOOP;
END $$;
