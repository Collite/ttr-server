// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.age

import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.postgresql.util.PGobject
import java.sql.Connection
import java.sql.SQLException

/**
 * openCypher over JDBC on Apache AGE, inside the caller's Exposed transaction
 * (so a graph write commits or rolls back with the relational planes).
 *
 * Shape of every call: `SELECT * FROM ag_catalog.cypher('<graph>', $$ … $$, ?) AS (c1 ag_catalog.agtype, …)`
 * with the Cypher parameters bound as ONE agtype map (AGE refuses anything but a
 * bind parameter as the third argument — a `'…'::agtype` literal fails with
 * "third argument of cypher function must be a parameter").
 *
 * The session sets no connection state of its own on the age arm: the pool runs AGE's
 * preamble ([connectionInitSql]) once per physical connection when it opens it —
 * Hikari's `connectionInitSql`, outside any transaction (a `SET` run
 * inside the caller's transaction is undone by its rollback, leaving the connection
 * without `ag_catalog`). The one exception is `migrateGraph` with
 * `docwh.store.storage.age.load-library`: its `LOAD 'age'` ([useInThisTransaction],
 * [probe]) stays in the backends of the pool it ran on — harmless, AGE's hooks act only
 * on `cypher()` calls, but connection state. The preamble:
 *  - `LOAD 'age'` only where the server does not preload AGE — AGE installs its
 *    parser hook on load; without it the first `cypher()` fails with "unhandled
 *    cypher(cstring) function call". The docwh-pg cluster preloads it
 *    (`shared_preload_libraries = age`), and a non-superuser cannot `LOAD` a
 *    library outside `$libdir/plugins` ("access to library "age" is not allowed").
 *  - `SET search_path = "$user", public, ag_catalog` — AGE's transform emits
 *    unqualified `graphid_ops` and agtype operators, so `ag_catalog` must be on
 *    the path even when every call is qualified ("operator class graphid_ops does
 *    not exist"). It goes LAST: AGE's docs put it first, but the pool is shared
 *    with the other planes, and first would re-target their unqualified DDL/DML
 *    (Flyway, Exposed).
 *  - `SET jit = off`: the whole age-arm pool runs without JIT. A
 *    walk is one `UNION` of many small typed branches; once its summed cost
 *    estimate passes `jit_above_cost`, Postgres JIT-compiles every branch — ~12 ms
 *    each, 6.5 s for the 521 branches of a 3-hop walk from a concept over every
 *    kind, against ~0.5 s without (docwh-postgres:18-0.11.1, `jit =
 *    on` as shipped). The pool's other planes are OLTP-shaped too (keyed lookups,
 *    HNSW kNN, GIN full-text). The adjacency arm keeps the server's setting.
 */
class AgeSession(
    val graph: String = GRAPH,
) {
    init {
        require(GRAPH_NAME.matches(graph)) { "invalid AGE graph name '$graph'" }
    }

    /**
     * Run [query] (Cypher, parameters as `$name`) and return one row per result,
     * each the list of [columns] parsed as agtype. A query that returns nothing
     * still needs one column declared.
     */
    fun cypher(
        query: String,
        params: Map<String, Any?> = emptyMap(),
        columns: List<String> = listOf("v"),
    ): List<List<AgtypeValue>> {
        require(!query.contains("$$")) { "Cypher text must not contain the dollar-quote delimiter" }
        require(columns.isNotEmpty() && columns.all { COLUMN.matches(it) })
        val conn = currentConnection()
        val cols = columns.joinToString(", ") { "$it ag_catalog.agtype" }
        val sql =
            if (params.isEmpty()) {
                "SELECT * FROM ag_catalog.cypher('$graph', $$ $query $$) AS ($cols)"
            } else {
                "SELECT * FROM ag_catalog.cypher('$graph', $$ $query $$, ?) AS ($cols)"
            }
        return conn.prepareStatement(sql).use { ps ->
            if (params.isNotEmpty()) {
                ps.setObject(
                    1,
                    PGobject().apply {
                        type = "ag_catalog.agtype"
                        value = Agtype.literal(params)
                    },
                )
            }
            ps.executeQuery().use { rs ->
                val out = mutableListOf<List<AgtypeValue>>()
                while (rs.next()) {
                    out += List(columns.size) { i -> Agtype.parseOrNull(rs.getString(i + 1)) }
                }
                out
            }
        }
    }

    /**
     * Fail fast at startup when the database cannot serve the graph:
     * the graph schema [graph] must exist (Flyway `V6_1__age_graph`), the role needs
     * `USAGE` on `ag_catalog`, and a probe query must run (the library is loaded and
     * the pool set the search path). Reads `pg_namespace`, not `ag_catalog.ag_graph`,
     * which a non-superuser may not SELECT.
     */
    fun checkReady() {
        val (role, usage, graphExists) = readiness()
        check(usage && graphExists) {
            val grant =
                if (usage) "ok" else "MISSING — as superuser: GRANT USAGE ON SCHEMA ag_catalog TO $role"
            val graphState =
                if (graphExists) {
                    "ok"
                } else {
                    "MISSING — Flyway's V6_1__age_graph creates it, and skips itself where the age extension is " +
                        "absent: with the extension in place, run db/migration/V6_1__age_graph.sql again as '$role'"
                }
            "docwh.store.storage.graph = age needs two things on the database: USAGE on schema ag_catalog " +
                "for role '$role' ($grant) and the graph '$graph' ($graphState)"
        }
        try {
            cypher("RETURN 1")
        } catch (e: SQLException) {
            throw IllegalStateException(
                "docwh.store.storage.graph = age, but a probe cypher() failed: ${e.message} — is AGE preloaded " +
                    "(else docwh.store.storage.age.load-library = true) and the pool built with its connectionInitSql?",
                e,
            )
        }
    }

    /** Whether this database can serve the graph now: the `ag_catalog` grant and the graph schema (no probe query). */
    fun ready(): Boolean = readiness().let { (_, usage, graphExists) -> usage && graphExists }

    /** Why [probe] failed: at the `LOAD 'age'` ([load]) or at the probe `cypher()`, with the database's message. */
    data class ProbeFailure(
        val load: Boolean,
        val message: String,
    )

    /**
     * [checkReady]'s probe inside the CURRENT transaction, behind a savepoint so a failure leaves the transaction
     * usable: null when `cypher()` answers. With [loadAge] it first runs `LOAD 'age'` in the same savepoint
     * — a role that may not load it fails there ("access to library "age" is not allowed"). A
     * `cypher()` failure is "unhandled cypher(cstring) function call" where the server does not preload AGE and this
     * session did not `LOAD` it.
     */
    fun probe(loadAge: Boolean = false): ProbeFailure? {
        val conn = currentConnection()
        val savepoint = conn.setSavepoint()
        var loading = loadAge
        return try {
            if (loadAge) conn.createStatement().use { it.execute(LOAD) }
            loading = false
            cypher("RETURN 1")
            conn.releaseSavepoint(savepoint)
            null
        } catch (e: SQLException) {
            conn.rollback(savepoint)
            ProbeFailure(loading, e.message ?: e.toString())
        }
    }

    /**
     * The age arm's preamble for the rest of the CURRENT transaction (`SET LOCAL`): `ag_catalog` on the search path
     * and JIT off — for a caller that reaches AGE from a pool built without it (`POST /admin/migrateGraph` runs on
     * the standby arm's pool when it copies into AGE). Ends with the transaction, so the connection goes back to
     * the pool as it came. With [loadAge] (`docwh.store.storage.age.load-library`, a server that does not preload
     * AGE) it first runs `LOAD 'age'`, which outlives the transaction — a no-op once the session loaded it; the
     * migration's readiness [probe] has proven the role may run it.
     */
    fun useInThisTransaction(loadAge: Boolean = false) {
        currentConnection().createStatement().use {
            if (loadAge) it.execute(LOAD)
            it.execute(
                "SET LOCAL search_path = \"\$user\", public, ag_catalog",
            )
            it.execute("SET LOCAL jit = off")
        }
    }

    private fun readiness(): Triple<String, Boolean, Boolean> =
        currentConnection()
            .prepareStatement(
                "SELECT current_user, " +
                    "(SELECT has_schema_privilege(oid, 'USAGE') FROM pg_namespace WHERE nspname = 'ag_catalog'), " +
                    "EXISTS (SELECT 1 FROM pg_namespace WHERE nspname = ?)",
            ).use { ps ->
                ps.setString(1, graph)
                ps.executeQuery().use { rs ->
                    rs.next()
                    Triple(rs.getString(1), rs.getObject(2) as Boolean? == true, rs.getBoolean(3))
                }
            }

    private fun currentConnection(): Connection = TransactionManager.current().connection.connection as Connection

    companion object {
        const val GRAPH = "docwh_graph"
        const val SEARCH_PATH = "SET search_path = \"\$user\", public, ag_catalog"
        const val LOAD = "LOAD 'age'"
        const val NO_JIT = "SET jit = off"

        /** The pool's per-connection preamble (Hikari `connectionInitSql`); [loadAge] where AGE is not preloaded. */
        fun connectionInitSql(loadAge: Boolean): String =
            if (loadAge) "$LOAD; $SEARCH_PATH; $NO_JIT" else "$SEARCH_PATH; $NO_JIT"

        private val GRAPH_NAME = Regex("[a-z_][a-z0-9_]{2,62}")
        private val COLUMN = Regex("[a-z_][a-z0-9_]*")
    }
}
