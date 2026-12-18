-- DX-P1 S1.2 — the graph plane v2, the AGE half (contracts §1.3, §1.5 V6; DX-D1; the DX-P0 S0.1 spike's V6 + V6_1).
--
-- Skipped where the `age` extension is absent (a plain pgvector Postgres serves the adjacency arm alone), so every
-- database migrates. Runs as the APPLICATION role, like V1–V6; proven on AGE 1.8.0/PG18 (AgePrivilegeSpec):
--  - CREATE EXTENSION age needs a superuser (AGE is not a trusted extension): the cluster's postInit, or Bora's
--    one-off psql on a database created later. It is deliberately NOT here, not even as IF NOT EXISTS: a skipped
--    `CREATE EXTENSION IF NOT EXISTS age` in a transaction that later fails makes the ROLLBACK itself fail
--    ("ResourceOwnerEnlarge called after release started") and leaves the session aborted for good;
--  - the app role needs USAGE on schema ag_catalog, which nothing grants by default — refused below by name, rather
--    than as "permission denied for schema ag_catalog" from inside create_graph;
--  - create_graph resolves graphid_ops unqualified, hence ag_catalog on the search path (LAST: the pool's other
--    planes keep public first); SET LOCAL ends with this migration's transaction;
--  - no LOAD 'age': a non-superuser may not LOAD it, docwh-pg preloads it (shared_preload_libraries), and these
--    catalog functions need no parser hook. The app role has no SELECT on ag_catalog.ag_graph / ag_label, so the
--    guards read pg_catalog.
-- The app role then OWNS the graph schema, so label tables and indexes need no further grant.
--
-- Idempotent — create_graph / create_vlabel / create_elabel raise when the object exists, so each is guarded. Where
-- the extension was installed AFTER this migration ran (and so skipped), running this file again as the app role
-- creates the graph; the age arm's startup check says so.
--
-- Indexes: only the GIN on each vertex label's `properties` (S0.1 §3). A `{id: $id}` / `{qname: $q}` pattern plans as
-- `properties @> …`, which it serves; without it every MERGE scans its label (13× slower per edge, quadratic in the
-- corpus). The agtype expression btrees of the spike served only `WHERE n.id = …`, which no query here uses.

SET LOCAL search_path = "$user", public, ag_catalog;

DO $$
DECLARE
    v text;
    e text;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_extension WHERE extname = 'age') THEN
        RAISE NOTICE 'V6_1: no age extension in this database — the graph plane is the adjacency arm only';
        RETURN;
    END IF;
    IF NOT has_schema_privilege('ag_catalog', 'USAGE') THEN
        RAISE EXCEPTION 'V6_1: the age extension is installed, but role % has no USAGE on schema ag_catalog — as '
                        'superuser: GRANT USAGE ON SCHEMA ag_catalog TO %', current_user, current_user;
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = 'docwh_graph') THEN
        PERFORM ag_catalog.create_graph('docwh_graph');
    END IF;

    FOREACH v IN ARRAY ARRAY['Source', 'Unit', 'Page', 'Concept', 'Entity'] LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                       WHERE n.nspname = 'docwh_graph' AND c.relname = v) THEN
            PERFORM ag_catalog.create_vlabel('docwh_graph', v::cstring);
        END IF;
        EXECUTE format('CREATE INDEX IF NOT EXISTS %I ON docwh_graph.%I USING gin (properties)',
                       'idx_kg_' || lower(v) || '_props', v);
    END LOOP;
    FOREACH e IN ARRAY ARRAY['CONTAINS', 'DERIVED_FROM', 'MENTIONS', 'ABOUT', 'RELATED', 'SAME_AS',
                             'CONTRADICTS', 'IS_A', 'INVOLVES'] LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                       WHERE n.nspname = 'docwh_graph' AND c.relname = e) THEN
            PERFORM ag_catalog.create_elabel('docwh_graph', e::cstring);
        END IF;
    END LOOP;
END
$$;
