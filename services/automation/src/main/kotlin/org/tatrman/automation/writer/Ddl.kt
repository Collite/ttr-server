// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.writer

import org.slf4j.LoggerFactory
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.journal.VerdictTable
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.ErSchema
import org.tatrman.ttrp.resolve.ColumnType
import java.sql.Connection
import java.sql.SQLException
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
        val wider = mutableListOf<Wider>()
        val names = schemas(bundle).distinct()
        if (names.isEmpty()) invalid("automation connection has no world schema")
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                connection.createStatement().use { sql ->
                    // All served refresh DDL on this database serializes.
                    sql.execute("SELECT pg_advisory_xact_lock(1096107092)")
                    for (schema in names) {
                        sql.execute("CREATE SCHEMA IF NOT EXISTS ${quote(schema)}")
                        sql.execute("SET LOCAL search_path = ${quote(schema)}, pg_catalog")
                        doorRole?.takeIf { it.isNotBlank() }?.let { role ->
                            sql.execute("GRANT USAGE ON SCHEMA ${quote(schema)} TO ${quote(role)}")
                        }
                        for (entity in entities) {
                            val name = entity.qname.name
                            wider += table(connection, schema, entity, name in verdicts, name in growing)
                            doorRole?.takeIf { it.isNotBlank() }?.let { role ->
                                sql.execute(
                                    "GRANT SELECT, INSERT, UPDATE, DELETE ON ${quote(
                                        schema,
                                    )}.${quote(entity.qname.name)} TO ${quote(role)}",
                                )
                            }
                        }
                        // §3: `approvals` is a view onto the ledger's table, in the shape of automation-stdlib's
                        // `approvals` entity (S2.3). Readers see it through the door; only the Server writes approvals.
                        sql.execute("CREATE OR REPLACE VIEW ${quote(schema)}.${quote(APPROVALS)} AS $APPROVALS_VIEW")
                        doorRole?.takeIf { it.isNotBlank() }?.let { role ->
                            sql.execute("GRANT SELECT ON ${quote(schema)}.${quote(APPROVALS)} TO ${quote(role)}")
                        }
                    }
                }
                connection.commit()
            } catch (e: Exception) {
                try {
                    connection.rollback()
                } catch (rollback: Exception) {
                    e.addSuppressed(rollback)
                }
                throw e
            }
        }
        for (it in wider) {
            log.info("automation: {}.{}.{} is {} now and was {}", it.schema, it.table, it.column, it.to, it.from)
        }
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

        /** Each holds every value of those before it. */
        private val WHOLE_NUMBERS = listOf("smallint", "integer", "bigint")

        private fun isNarrower(
            type: String,
            than: String,
        ) = type in WHOLE_NUMBERS && WHOLE_NUMBERS.indexOf(type) < WHOLE_NUMBERS.indexOf(than)

        private val LONGEST_CHANGE = Duration.ofHours(1)
        private val DIRECT = Executor(Runnable::run)

        /** PostgreSQL's codes: the lock did not come in time; a trigger or a policy uses the column. */
        private const val LOCK_NOT_AVAILABLE = "55P03"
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

    /** The columns that were made wider, which only a [growing] table allows. */
    private fun table(
        connection: Connection,
        schema: String,
        entity: Entity,
        immutable: Boolean,
        growing: Boolean,
    ): List<Wider> {
        val table = entity.qname.name
        val columns =
            entity.attributes.associate { attribute ->
                val name = attribute.qname.name.substringAfterLast('.')
                name to Column(type(attribute), attribute.nullable && !attribute.isKey)
            }
        if (columns.isEmpty()) invalid("empty catalog entity $table")
        val keys = entity.attributes.filter { it.isKey }.map { quote(it.qname.name.substringAfterLast('.')) }
        val qualified = "${quote(schema)}.${quote(table)}"
        val wider = mutableListOf<Wider>()
        connection.createStatement().use { sql ->
            val definitions =
                columns.map { (name, column) ->
                    "${quote(name)} ${column.type}${if (column.nullable) "" else " NOT NULL"}"
                } +
                    if (keys.isEmpty()) emptyList() else listOf("PRIMARY KEY (${keys.joinToString()})")
            sql.execute("CREATE TABLE IF NOT EXISTS $qualified (${definitions.joinToString()})")
            val actualKeys =
                connection.metaData.getPrimaryKeys(null, schema, table).use { rows ->
                    buildList { while (rows.next()) add(rows.getInt("KEY_SEQ") to rows.getString("COLUMN_NAME")) }
                        .sortedBy { it.first }
                        .map { quote(it.second) }
                }
            if (actualKeys != keys) invalid("destructive primary key change $schema.$table: ${keys.joinToString()}")
            val existing =
                connection
                    .prepareStatement(
                        "SELECT a.attname, format_type(a.atttypid,a.atttypmod), a.attnotnull FROM pg_attribute a JOIN pg_class c ON c.oid=a.attrelid JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname=? AND c.relname=? AND a.attnum>0 AND NOT a.attisdropped",
                    ).use { statement ->
                        statement.setString(1, schema)
                        statement.setString(2, table)
                        statement.executeQuery().use { rows ->
                            buildMap {
                                while (rows.next()) {
                                    put(
                                        rows.getString(1),
                                        Column(rows.getString(2), !rows.getBoolean(3)),
                                    )
                                }
                            }
                        }
                    }
            for ((name, actual) in existing) {
                val expected = columns[name] ?: invalid("destructive removal $schema.$table.$name")
                val sameButWidth = growing && expected.nullable == actual.nullable
                if (sameButWidth && isNarrower(actual.type, expected.type)) {
                    wider += Wider(schema, table, name, actual.type, expected.type)
                } else if (sameButWidth && isNarrower(expected.type, actual.type)) {
                    // A bundle of an older compiler, or of another world, writes into the wider column too.
                    continue
                } else if (expected != actual) {
                    invalid("destructive column change $schema.$table.$name (${actual.type} -> ${expected.type})")
                }
            }
            if (wider.isNotEmpty()) widen(connection, qualified, wider)
            for ((name, column) in columns - existing.keys) {
                if (!column.nullable &&
                    sql.executeQuery("SELECT EXISTS (SELECT 1 FROM $qualified)").use {
                        it.next()
                        it.getBoolean(1)
                    }
                ) {
                    invalid("non-null column added to populated table $schema.$table.$name")
                }
                sql.execute(
                    "ALTER TABLE $qualified ADD COLUMN ${quote(
                        name,
                    )} ${column.type}${if (column.nullable) "" else " NOT NULL"}",
                )
            }
            if (immutable) {
                sql.execute(
                    "CREATE OR REPLACE FUNCTION ${quote(schema)}.automation_verdict_immutable() " +
                        "RETURNS trigger LANGUAGE plpgsql AS " +
                        "'BEGIN RAISE EXCEPTION ''verdict rows are immutable''; END'",
                )
                val exists =
                    connection
                        .prepareStatement(
                            "SELECT 1 FROM pg_trigger WHERE tgrelid=?::regclass AND tgname='automation_verdict_immutable'",
                        ).use { s ->
                            s.setString(1, qualified)
                            s.executeQuery().use { it.next() }
                        }
                if (!exists) {
                    sql.execute(
                        "CREATE TRIGGER automation_verdict_immutable BEFORE UPDATE ON $qualified " +
                            "FOR EACH ROW EXECUTE FUNCTION ${quote(schema)}.automation_verdict_immutable()",
                    )
                }
            }
            if (table ==
                "obligation"
            ) {
                val active = ObligationStates.active.joinToString { "'$it'" }
                sql.execute(
                    "CREATE UNIQUE INDEX IF NOT EXISTS obligation_one_active ON $qualified " +
                        "(entity, key, kind) WHERE state IN ($active)",
                )
            }
        }
        return wider
    }

    /** The table is written anew, and nobody reads or writes it until the refresh ends. */
    private fun widen(
        connection: Connection,
        qualified: String,
        columns: List<Wider>,
    ) {
        for (it in columns) {
            val views = viewsOver(connection, qualified, it.column)
            if (views.isNotEmpty()) {
                refused(it, "the view ${views.joinToString()} reads it. Drop the view, refresh, and create it again")
            }
        }
        val waited = connection.lockTimeout("${inUse.toMillis()}ms")
        val silence = connection.networkTimeout
        try {
            // The connection's own limit is for a statement that nobody answers any more, and this one may take long.
            connection.setNetworkTimeout(DIRECT, LONGEST_CHANGE.toMillis().toInt())
            connection.createStatement().use { sql ->
                sql.execute(
                    "ALTER TABLE $qualified " +
                        columns.joinToString { "ALTER COLUMN ${quote(it.column)} TYPE ${it.to}" },
                )
            }
        } catch (e: SQLException) {
            val first = columns.first()
            when (e.sqlState) {
                LOCK_NOT_AVAILABLE ->
                    throw AutomationException(
                        ErrorCode.REFRESH_IN_PROGRESS,
                        "the table ${first.schema}.${first.table} has to change and is in use; retry",
                    )
                NOT_SUPPORTED ->
                    refused(first, "the database does not change it: ${e.message.orEmpty().replace(LINE_END, " ")}")
                else -> throw e
            }
        } finally {
            if (!connection.isClosed) connection.setNetworkTimeout(DIRECT, silence)
        }
        connection.lockTimeout(waited)
    }

    /** Sets how long a lock is waited for, for the rest of the transaction, and gives what it was. */
    private fun Connection.lockTimeout(value: String): String {
        val was =
            createStatement().use { sql ->
                sql.executeQuery("SHOW lock_timeout").use {
                    it.next()
                    it.getString(1)
                }
            }
        createStatement().use { it.execute("SET LOCAL lock_timeout = '$value'") }
        return was
    }

    private fun viewsOver(
        connection: Connection,
        qualified: String,
        column: String,
    ): List<String> =
        connection
            .prepareStatement(
                "SELECT DISTINCT n.nspname || '.' || v.relname FROM pg_depend d " +
                    "JOIN pg_rewrite r ON r.oid = d.objid JOIN pg_class v ON v.oid = r.ev_class " +
                    "JOIN pg_namespace n ON n.oid = v.relnamespace " +
                    "JOIN pg_attribute a ON a.attrelid = d.refobjid AND a.attnum = d.refobjsubid " +
                    "WHERE d.classid = 'pg_rewrite'::regclass AND d.refclassid = 'pg_class'::regclass " +
                    "AND d.refobjid = ?::regclass AND a.attname = ? ORDER BY 1",
            ).use { statement ->
                statement.setString(1, qualified)
                statement.setString(2, column)
                statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
            }

    private fun refused(
        column: Wider,
        why: String,
    ): Nothing =
        invalid(
            "the column ${column.schema}.${column.table}.${column.column} has to become ${column.to} and is " +
                "${column.from}, and $why",
        )

    private data class Column(
        val type: String,
        val nullable: Boolean,
    )

    private class Wider(
        val schema: String,
        val table: String,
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
