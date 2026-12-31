// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.writer

import org.slf4j.LoggerFactory
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.journal.VerdictTable
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.ErSchema
import org.tatrman.ttrp.resolve.ColumnType
import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement
import java.time.Duration
import java.util.concurrent.Executor
import javax.sql.DataSource

/**
 * Contracts §3: transactional DDL on the service connection, before a served bundle swaps. It adds, and it makes a
 * whole-number column of a verdict table wider; nothing else of a table that is there changes.
 * Schema names come from the deployment's explicit world → schema map, never from a default search_path.
 */
class Ddl(
    private val dataSource: DataSource,
    private val schemas: (Bundle) -> List<String>,
    private val doorRole: String? = null,
    /** How long a table that has to change may be in use by others. */
    private val inUse: Duration = Duration.ofSeconds(5),
) {
    private val log = LoggerFactory.getLogger(Ddl::class.java)

    fun refresh(bundle: Bundle) {
        val er = bundle.model.schemas["er"] as? ErSchema ?: invalid("missing ER catalog")
        val ofRecipes =
            bundle.recipes.values.flatMap { loaded ->
                loaded.recipe.verdictSchema
                    ?.let { listOfNotNull(it.entity, it.detail, it.current) }
                    .orEmpty()
            } + ofPieces(bundle)
        val wanted = ofRecipes + listOf("obligation", "state_history")
        val entities =
            wanted.distinct().map { name ->
                er.entities.values.singleOrNull { it.qname.name == name.removePrefix("er.entity.") }
                    ?: invalid("missing typed catalog entity $name")
            }
        val verdicts =
            bundle.recipes.values
                .mapNotNull {
                    it.recipe.verdictSchema?.entity?.removePrefix(
                        "er.entity.",
                    )
                }.toSet() + ofPieces(bundle)
        val growing = ofRecipes.map { it.removePrefix("er.entity.") }.toSet()
        val names = schemas(bundle).distinct()
        if (names.isEmpty()) invalid("automation connection has no world schema")
        val tables =
            names.flatMap { schema ->
                entities.map { Table(schema, it, it.qname.name in verdicts, it.qname.name in growing) }
            }
        val wider =
            dataSource.readCommitted { connection ->
                // All served refresh DDL on this database serializes, and who waited here sees what the other one did.
                connection.createStatement().use { it.execute("SELECT pg_advisory_xact_lock(1096107092)") }
                compared(connection, tables).also {
                    if (it.isEmpty()) addMissing(connection, tables) else widen(connection, tables, it)
                }
            }
        for (it in wider) log.info("automation: {}.{} is {} now and was {}", it.table, it.column, it.to, it.from)
        for (table in wider.map { it.table }.distinct()) analyze(table)
    }

    /** One table per recipe whose build has a place in it for each step's rows; an older build's is written by nobody. */
    private fun ofPieces(bundle: Bundle): List<String> =
        bundle.pieces.values.mapNotNull { piece ->
            piece.recipe
                ?.recipe
                ?.takeIf(VerdictTable::fits)
                ?.verdictSchema
                ?.entity
                ?.removePrefix("er.entity.")
        }

    companion object {
        const val APPROVALS = "approvals"
        private const val APPROVALS_READ_ONLY = "approvals_read_only"

        /** Each holds every value of those before it. */
        private val WHOLE_NUMBERS = listOf("smallint", "integer", "bigint")

        private fun isNarrower(
            type: String,
            than: String,
        ) = type in WHOLE_NUMBERS && WHOLE_NUMBERS.indexOf(type) < WHOLE_NUMBERS.indexOf(than)

        private val LONGEST_CHANGE = Duration.ofHours(1)
        private val DIRECT = Executor(Runnable::run)

        /** PostgreSQL's codes: a lock did not come in time, or two waited for each other. */
        private val IN_USE = setOf("55P03", "40P01")

        /** PostgreSQL's code: something uses the column in a way that [usersOf] does not know. */
        private const val NOT_SUPPORTED = "0A000"
        private val LINE_END = Regex("\\s*\\R\\s*")

        /**
         * automation-stdlib's `approvals`: `object` is `object_name`, a program/deployment row's `fp` is its `fp_text`,
         * and `at` is UTC wall time (the entity's `timestamp`).
         */
        const val APPROVALS_VIEW =
            "SELECT id::text AS id, object_kind, object AS object_name, COALESCE(fp_text, fp) AS fp_text, fp_values, " +
                "kind, approver, (at AT TIME ZONE 'UTC') AS at, note, status FROM automation.approvals"

        fun configured(
            dataSource: DataSource,
            schemas: Map<String, String>,
            doorRole: String?,
        ): Ddl =
            Ddl(dataSource, { bundle ->
                bundle.worlds.keys.sorted().map { world ->
                    schemas[world] ?: throw AutomationException(
                        ErrorCode.BUNDLE_INVALID,
                        "automation_pg schema is not mapped for world $world",
                    )
                }
            }, doorRole)
    }

    /**
     * The columns that have to become wider, which only a [Table.growing] one allows. Every table is looked at before
     * one of them changes, and a refusal names all that is in the way.
     */
    private fun compared(
        connection: Connection,
        tables: List<Table>,
    ): List<Wider> {
        val wider = mutableListOf<Wider>()
        val refused = mutableListOf<String>()
        for (table in tables) {
            val existing = columnsOf(connection, table)
            if (existing.isEmpty()) continue
            if (keysOf(connection, table) != table.keys) {
                refused += "destructive primary key change $table: ${table.keys.joinToString()}"
            }
            for ((name, actual) in existing) {
                val expected = table.columns[name]
                if (expected == null) {
                    refused += "destructive removal $table.$name"
                    continue
                }
                val sameButWidth = table.growing && expected.nullable == actual.nullable
                if (sameButWidth && isNarrower(actual.type, expected.type)) {
                    wider += Wider(table, name, actual.type, expected.type)
                } else if (sameButWidth && isNarrower(expected.type, actual.type)) {
                    // A bundle of an older compiler, or of another world, writes into the wider column too.
                    continue
                } else if (expected != actual) {
                    refused += "destructive column change $table.$name (${actual.type} -> ${expected.type})"
                }
            }
            val required = table.columns.filter { (name, column) -> name !in existing && !column.nullable }.keys
            if (required.isNotEmpty() && isPopulated(connection, table)) {
                refused += required.map { "non-null column added to populated table $table.$it" }
            }
        }
        for (it in wider) {
            val users = usersOf(connection, it)
            if (users.isNotEmpty()) {
                refused +=
                    "the column ${it.table}.${it.column} has to become ${it.to} and is ${it.from}, and is used by: " +
                    "${users.joinToString()}. Drop that, refresh, and create it again"
            }
        }
        if (refused.isNotEmpty()) invalid(refused.joinToString("; "))
        return wider
    }

    /**
     * Each table is written anew, and nobody reads or writes it until the refresh ends. That can take minutes, so every
     * lock of the refresh is taken before the first of them: whoever uses one of its tables costs it no work.
     */
    private fun widen(
        connection: Connection,
        tables: List<Table>,
        wider: List<Wider>,
    ) {
        val growing = wider.groupBy { it.table }
        val silence = connection.networkTimeout
        try {
            // The connection's own limit is for a statement that nobody answers any more, and one here may take long.
            connection.setNetworkTimeout(DIRECT, LONGEST_CHANGE.toMillis().toInt())
            connection.createStatement().use { sql ->
                sql.execute("SET LOCAL lock_timeout = '${inUse.toMillis()}ms'")
                for (table in growing.keys) {
                    unlessInUse("the table $table") {
                        sql.execute("LOCK TABLE ${table.qualified} IN ACCESS EXCLUSIVE MODE")
                    }
                }
                addMissing(connection, tables)
                for ((table, columns) in growing) {
                    // A table of somebody else with a foreign key to this one is locked here, not before.
                    unlessInUse("the table $table") { rewrite(sql, table, columns) }
                }
            }
        } finally {
            if (!connection.isClosed) connection.setNetworkTimeout(DIRECT, silence)
        }
    }

    /** All its columns in one statement: so the table is written once. */
    private fun rewrite(
        sql: Statement,
        table: Table,
        columns: List<Wider>,
    ) {
        val changes = columns.joinToString { "ALTER COLUMN ${quote(it.column)} TYPE ${it.to}" }
        try {
            sql.execute("ALTER TABLE ${table.qualified} $changes")
        } catch (e: SQLException) {
            if (e.sqlState != NOT_SUPPORTED) throw e
            val why = e.message.orEmpty().replace(LINE_END, " ")
            invalid("the table $table has to become wider, and the database does not change it: $why")
        }
    }

    /** What is not there yet. It removes nothing and changes no column. */
    private fun addMissing(
        connection: Connection,
        tables: List<Table>,
    ) {
        connection.createStatement().use { sql ->
            val door = doorRole?.takeIf { it.isNotBlank() }?.let { quote(it) }
            for ((name, ofSchema) in tables.groupBy { it.schema }) {
                val schema = quote(name)
                sql.execute("CREATE SCHEMA IF NOT EXISTS $schema")
                sql.execute("SET LOCAL search_path = $schema, pg_catalog")
                if (door != null) sql.execute("GRANT USAGE ON SCHEMA $schema TO $door")
                for (table in ofSchema) {
                    unlessInUse("the table $table") { create(connection, table) }
                    if (door != null) sql.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON ${table.qualified} TO $door")
                }
                // §3: `approvals` is a view onto the ledger's table, in the shape of automation-stdlib's
                // `approvals` entity (S2.3). Readers see it through the door; only the Server writes approvals.
                unlessInUse("the view $name.$APPROVALS") {
                    sql.execute("CREATE OR REPLACE VIEW $schema.${quote(APPROVALS)} AS $APPROVALS_VIEW")
                    readOnly(connection, name)
                }
                if (door != null) sql.execute("GRANT SELECT ON $schema.${quote(APPROVALS)} TO $door")
            }
        }
    }

    /**
     * The view is read-only, whichever user reads it. Every refresh makes the function anew, so that a change of it
     * reaches a view that has the trigger already.
     */
    private fun readOnly(
        connection: Connection,
        schema: String,
    ) {
        val view = "${quote(schema)}.${quote(APPROVALS)}"
        val function = "${quote(schema)}.${quote(APPROVALS_READ_ONLY)}()"
        connection.createStatement().use { sql ->
            sql.execute(
                "CREATE OR REPLACE FUNCTION $function RETURNS trigger LANGUAGE plpgsql AS " +
                    "'BEGIN RAISE EXCEPTION ''the view approvals is read-only: the automation service alone writes " +
                    "approvals, through its own route''; END'",
            )
            if (!hasTrigger(connection, view, APPROVALS_READ_ONLY)) {
                sql.execute(
                    "CREATE TRIGGER ${quote(APPROVALS_READ_ONLY)} INSTEAD OF INSERT OR UPDATE OR DELETE ON $view " +
                        "FOR EACH ROW EXECUTE FUNCTION $function",
                )
            }
        }
    }

    private fun hasTrigger(
        connection: Connection,
        relation: String,
        name: String,
    ): Boolean =
        connection
            .query("SELECT 1 FROM pg_trigger WHERE tgrelid=?::regclass AND tgname=?", relation, name) {}
            .isNotEmpty()

    private fun create(
        connection: Connection,
        table: Table,
    ) {
        connection.createStatement().use { sql ->
            val definitions =
                table.columns.map { (name, column) -> "${quote(name)} $column" } +
                    if (table.keys.isEmpty()) emptyList() else listOf("PRIMARY KEY (${table.keys.joinToString()})")
            sql.execute("CREATE TABLE IF NOT EXISTS ${table.qualified} (${definitions.joinToString()})")
            for ((name, column) in table.columns - columnsOf(connection, table).keys) {
                sql.execute("ALTER TABLE ${table.qualified} ADD COLUMN ${quote(name)} $column")
            }
            if (table.verdict) {
                val immutable = "${quote(table.schema)}.automation_verdict_immutable()"
                sql.execute(
                    "CREATE OR REPLACE FUNCTION $immutable RETURNS trigger LANGUAGE plpgsql AS " +
                        "'BEGIN RAISE EXCEPTION ''verdict rows are immutable''; END'",
                )
                if (!hasTrigger(connection, table.qualified, "automation_verdict_immutable")) {
                    sql.execute(
                        "CREATE TRIGGER automation_verdict_immutable BEFORE UPDATE ON ${table.qualified} " +
                            "FOR EACH ROW EXECUTE FUNCTION $immutable",
                    )
                }
            }
            // IF NOT EXISTS alone locks the table before it looks: nobody would write an obligation until the end.
            if (table.name == "obligation" && !hasIndex(connection, table, "obligation_one_active")) {
                val active = ObligationStates.active.joinToString { "'$it'" }
                sql.execute(
                    "CREATE UNIQUE INDEX IF NOT EXISTS obligation_one_active ON ${table.qualified} " +
                        "(entity, key, kind) WHERE state IN ($active)",
                )
            }
        }
    }

    private fun hasIndex(
        connection: Connection,
        table: Table,
        name: String,
    ): Boolean =
        connection
            .query(
                "SELECT 1 FROM pg_index i JOIN pg_class c ON c.oid=i.indexrelid " +
                    "WHERE i.indrelid=?::regclass AND c.relname=?",
                table.qualified,
                name,
            ) {}
            .isNotEmpty()

    /** A change of its type takes a column's statistics with it, and by itself the database may not count them anew. */
    private fun analyze(table: Table) {
        try {
            dataSource.readCommitted { connection ->
                connection.createStatement().use { sql ->
                    sql.execute("SET LOCAL lock_timeout = '${inUse.toMillis()}ms'")
                    sql.execute("ANALYZE ${table.qualified}")
                }
            }
        } catch (e: SQLException) {
            log.warn("automation: {} has no statistics for its wider columns, run ANALYZE: {}", table, e.message)
        }
    }

    /** What [block] changes may be in use by others for as long as the transaction waits for a lock. */
    private fun <T> unlessInUse(
        what: String,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (e: SQLException) {
            if (e.sqlState !in IN_USE) throw e
            throw AutomationException(
                ErrorCode.REFRESH_IN_PROGRESS,
                "$what has to change and is in use; retry",
            )
        }

    /** None when the table is not there. */
    private fun columnsOf(
        connection: Connection,
        table: Table,
    ): Map<String, Column> =
        connection
            .query(
                "SELECT a.attname, format_type(a.atttypid,a.atttypmod), a.attnotnull FROM pg_attribute a " +
                    "JOIN pg_class c ON c.oid=a.attrelid JOIN pg_namespace n ON n.oid=c.relnamespace " +
                    "WHERE n.nspname=? AND c.relname=? AND a.attnum>0 AND NOT a.attisdropped ORDER BY a.attnum",
                table.schema,
                table.name,
            ) { it.getString(1) to Column(it.getString(2), !it.getBoolean(3)) }
            .toMap()

    private fun keysOf(
        connection: Connection,
        table: Table,
    ): List<String> =
        connection.metaData.getPrimaryKeys(null, table.schema, table.name).use { rows ->
            buildList { while (rows.next()) add(rows.getInt("KEY_SEQ") to rows.getString("COLUMN_NAME")) }
                .sortedBy { it.first }
                .map { quote(it.second) }
        }

    private fun isPopulated(
        connection: Connection,
        table: Table,
    ): Boolean =
        connection.createStatement().use { sql ->
            sql.executeQuery("SELECT EXISTS (SELECT 1 FROM ${table.qualified})").use {
                it.next()
                it.getBoolean(1)
            }
        }

    /** The views, triggers, policies, functions and publications over the column: with one of them its type stays. */
    private fun usersOf(
        connection: Connection,
        column: Wider,
    ): List<String> =
        connection.query(
            "SELECT DISTINCT replace(pg_describe_object(d.classid, d.objid, 0), 'rule _RETURN on ', '') " +
                "FROM pg_depend d JOIN pg_attribute a ON a.attrelid = d.refobjid AND a.attnum = d.refobjsubid " +
                "WHERE d.refclassid = 'pg_class'::regclass AND d.refobjid = ?::regclass AND a.attname = ? " +
                "AND d.classid IN ('pg_rewrite'::regclass, 'pg_trigger'::regclass, 'pg_policy'::regclass, " +
                "'pg_proc'::regclass, 'pg_publication_rel'::regclass) ORDER BY 1",
            column.table.qualified,
            column.column,
        ) { it.getString(1) }

    private data class Column(
        val type: String,
        val nullable: Boolean,
    ) {
        override fun toString() = if (nullable) type else "$type NOT NULL"
    }

    /** The table of [entity] in one world's schema. The rows of a [verdict] stay as they are written. */
    private inner class Table(
        val schema: String,
        entity: Entity,
        val verdict: Boolean,
        val growing: Boolean,
    ) {
        val name: String = entity.qname.name
        val qualified = "${quote(schema)}.${quote(name)}"
        val columns: Map<String, Column> =
            entity.attributes.associate { attribute ->
                val column = attribute.qname.name.substringAfterLast('.')
                column to Column(type(attribute), attribute.nullable && !attribute.isKey)
            }
        val keys: List<String> =
            entity.attributes.filter { it.isKey }.map { quote(it.qname.name.substringAfterLast('.')) }

        init {
            if (columns.isEmpty()) invalid("empty catalog entity $name")
        }

        override fun toString() = "$schema.$name"
    }

    private class Wider(
        val table: Table,
        val column: String,
        val from: String,
        val to: String,
    )

    private fun type(attribute: org.tatrman.ttr.metadata.model.Attribute): String {
        val raw = attribute.type
        val parsed =
            if (attribute.length != null || attribute.precision != null) {
                ColumnType.of(raw, attribute.length, attribute.precision)
            } else {
                ColumnType.parse(raw)
            }
        if (parsed == null) invalid("unsupported catalog type $raw")
        return when (parsed.kind) {
            ColumnType.Kind.INT -> "integer"
            ColumnType.Kind.BIGINT -> "bigint"
            ColumnType.Kind.SMALLINT, ColumnType.Kind.TINYINT -> "smallint"
            ColumnType.Kind.TEXT -> parsed.length?.let { "character varying($it)" } ?: "text"
            ColumnType.Kind.BOOL -> "boolean"
            ColumnType.Kind.DATE -> "date"
            ColumnType.Kind.TIME -> "time without time zone"
            ColumnType.Kind.DATETIME, ColumnType.Kind.TIMESTAMP -> "timestamp without time zone"
            ColumnType.Kind.DECIMAL ->
                if (attribute.length != null ||
                    '(' in raw ||
                    raw.lowercase() in setOf("money", "smallmoney")
                ) {
                    "numeric(${parsed.precision},${parsed.scale})"
                } else {
                    "numeric"
                }
            ColumnType.Kind.FLOAT -> "double precision"
            ColumnType.Kind.REAL -> "real"
            else -> invalid("unsupported catalog type $raw")
        }
    }

    private fun quote(name: String): String {
        if (name.isBlank() ||
            '\u0000' in name ||
            name.toByteArray(Charsets.UTF_8).size > 63
        ) {
            invalid("invalid database identifier")
        }
        return "\"${name.replace("\"", "\"\"")}\""
    }

    private fun invalid(message: String): Nothing = throw AutomationException(ErrorCode.BUNDLE_INVALID, message)
}

/** D-98: these states all occupy the single active obligation identity. */
internal object ObligationStates {
    val active = setOf("open", "overdue", "reopened")
}
