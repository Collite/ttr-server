// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.journal.query
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.JdbcTables
import java.math.BigDecimal
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Properties
import java.util.UUID

/** Something is wrong with a value, and will be the next time too: the step or the end that reads it fails. */
internal class ValueException(
    message: String,
    /** Not [FailureCode.OWN] when the message names what the installation has set up: the caller reads the code's sentence. */
    val code: FailureCode,
) : Exception(message)

/** The type of one value, as the JSON schemas of a manifest write it. */
internal enum class ValueType(
    private val type: String,
    private val format: String? = null,
) {
    INTEGER("integer"),

    /** A decimal, exact. */
    NUMBER("number"),

    /** A number with a floating point, as a step computed it. */
    FLOAT("number"),
    BOOLEAN("boolean"),
    TEXT("string"),
    DATE("string", "date"),

    /** A point in time. The database has it as a time without a zone, in UTC. */
    TIME("string", "date-time"),
    ;

    /** What the database is given for [value]. */
    fun bound(value: JsonElement): Any? {
        if (value == JsonNull) return null
        val content =
            (value as? JsonPrimitive)?.content ?: throw ValueException("it is no single value", FailureCode.OWN)
        return try {
            when (this) {
                INTEGER -> BigDecimal(content).longValueExact()
                NUMBER -> decimal(content)
                FLOAT -> float(content)
                BOOLEAN -> value.boolean
                TEXT -> content
                DATE -> LocalDate.parse(content)
                TIME -> OffsetDateTime.parse(content).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime()
            }
        } catch (e: ValueException) {
            throw e
        } catch (_: RuntimeException) {
            throw ValueException("it is no ${format ?: type}", FailureCode.OWN)
        }
    }

    /** The database's driver binds a number with more digits as a null, without a word. */
    private fun decimal(content: String): BigDecimal {
        val number = BigDecimal(content).let { if (it.scale() < 0) it.setScale(0) else it }
        if (maxOf(number.precision(), number.scale()) > MAX_DIGITS) {
            throw ValueException("it has more than $MAX_DIGITS digits", FailureCode.OWN)
        }
        return number
    }

    /** The nearest one. Beyond the largest there is none, and the conversion would say infinity. */
    private fun float(content: String): Double =
        content.toDouble().also {
            if (!it.isFinite()) {
                throw ValueException("it is beyond what a float holds", FailureCode.OWN)
            }
        }

    companion object {
        private const val MAX_DIGITS = 38

        /**
         * Null for a schema that is not one of a single value. With [floats], a number that does not say how many digits
         * it has is a float.
         */
        fun of(
            schema: JsonElement?,
            floats: Boolean,
        ): ValueType? {
            if (schema !is JsonObject) return null
            val types =
                when (val type = schema["type"]) {
                    is JsonArray -> type.map { (it as? JsonPrimitive)?.content }
                    else -> listOf((type as? JsonPrimitive)?.content)
                } - "null"
            val format = (schema["format"] as? JsonPrimitive)?.content
            val type = entries.firstOrNull { it.type == types.singleOrNull() && it.format == format }
            return if (floats && type == NUMBER && "precision" !in schema && "scale" !in schema) FLOAT else type
        }
    }
}

/** What a reference of a workflow's text names, and what the manifest says of it. */
internal class Reference(
    piece: LoadedPiece,
    val text: String,
) {
    private val source = text.substringBefore('.')
    private val field = text.substringAfter('.', source)
    private val ofRequest = source == REQUEST

    /** A step's name is there once in a workflow. */
    private val step: WorkflowStep? = if (ofRequest) null else piece.steps.firstOrNull { it.name == source }

    /** The step whose journal row holds the value; null for a field of the request. */
    val path: String? = step?.path

    /** True when the step answers a set. A text reads one value of it by this same reference. */
    val ofSet: Boolean = (step?.out?.get("set") as? JsonPrimitive)?.content == "true"

    /** Null when the manifest declares no such value. */
    val type: ValueType? =
        if (step?.kind == WorkflowStep.CALL && step.writes == true && field in OF_A_WRITE) {
            ValueType.TEXT
        } else {
            declared(piece)
        }

    private fun declared(piece: LoadedPiece): ValueType? =
        ValueType.of(
            when {
                ofRequest ->
                    piece.manifest.workflow
                        ?.request
                        ?.property()
                step?.kind == WorkflowStep.LET -> step.out
                else -> (step?.out?.get("schema") as? JsonObject ?: step?.out)?.property()
            },
            piece.floats,
        )

    private fun JsonObject.property() = (get("properties") as? JsonObject)?.get(field)

    fun read(holder: JsonObject?): JsonElement = holder?.get(field) ?: JsonNull

    private companion object {
        const val REQUEST = "request"

        /** What every write answers beside what its operation declares; the manifest does not list them. */
        val OF_A_WRITE = setOf("effect", "refusedBy", "reason")
    }
}

/** The values that references name, for a run: fields of its request, and outputs of its steps from the journal. */
internal object RunValues {
    /** A step that did not run has no row, and its values are null. */
    fun read(
        c: Connection,
        run: UUID,
        references: Collection<Reference>,
    ): Map<Reference, JsonElement> {
        val paths = references.mapNotNull { it.path }.distinct()
        val request =
            c
                .query("SELECT key::text FROM automation.runs WHERE id = ?", run) { json(it.getString(1)) }
                .single()
        val outputs =
            paths
                .flatMap { path ->
                    c.query(
                        // What became of a write is read by its step's name, as its outputs are.
                        "SELECT (coalesce(output, '{}') || CASE WHEN effect IS NULL THEN '{}' ELSE " +
                            "jsonb_build_object('effect', effect, 'refusedBy', effect_detail -> 'refusedBy', " +
                            "'reason', effect_detail -> 'reason') END)::text " +
                            "FROM automation.effects WHERE run_id = ? AND step_path = ?",
                        run,
                        path,
                    ) { path to json(it.getString(1)) }
                }.toMap()
        return references.associateWith { ref ->
            if (ref.type == null) throw ValueException("the manifest declares no value ${ref.text}", FailureCode.OWN)
            ref.read(if (ref.path == null) request else outputs[ref.path])
        }
    }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject
}

/**
 * One value from one expression. The SQL is the compiler's and runs as it is; each evaluation has a database of its own,
 * in memory, that reaches no file and loads no extension.
 */
internal object Expressions {
    fun evaluate(
        expression: String,
        inputs: Map<String, BoundValue>,
    ): JsonElement =
        DriverManager.getConnection("jdbc:duckdb:", ONE_THREAD).use { c ->
            c.createStatement().use { st -> CLOSED.forEach(st::execute) }
            val answer =
                try {
                    JdbcTables.query(c, "SELECT $expression", inputs)
                } catch (e: SQLException) {
                    // Behind an empty line the database repeats the statement.
                    throw ValueException(e.message.orEmpty().substringBefore("\n\n"), FailureCode.OWN)
                }
            json(answer.rows.single().single())
        }

    private fun json(value: Any?): JsonElement =
        when (value) {
            null -> JsonNull
            is Boolean -> JsonPrimitive(value)
            is Long -> JsonPrimitive(value)
            is BigDecimal -> Json.parseToJsonElement(value.toPlainString())
            // A float of the text. JSON has no word for the two infinities and for what is no number.
            is Double ->
                if (value.isFinite()) {
                    JsonPrimitive(value)
                } else {
                    throw ValueException("the expression gives $value, which is no number", FailureCode.OWN)
                }
            is LocalDate -> JsonPrimitive(value.toString())
            is LocalDateTime -> JsonPrimitive(value.toInstant(ZoneOffset.UTC).toString())
            is String -> JsonPrimitive(value)
            else -> throw ValueException("the expression gives a value of a type that no text has", FailureCode.OWN)
        }

    private val ONE_THREAD = Properties().apply { setProperty("threads", "1") }
    private val CLOSED =
        listOf(
            "SET TimeZone = 'UTC'",
            "SET autoinstall_known_extensions = false",
            "SET autoload_known_extensions = false",
            "SET enable_external_access = false",
            "SET lock_configuration = true",
        )
}
