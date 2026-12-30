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
import org.tatrman.automation.byLackOfMemory
import org.tatrman.automation.journal.NUL
import org.tatrman.automation.journal.query
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.DuckDb
import org.tatrman.automation.runner.DuckDbCombiner
import org.tatrman.automation.runner.JdbcTables
import org.tatrman.automation.runner.PaddedConstants
import org.tatrman.automation.runner.Table
import org.tatrman.automation.runner.bindable
import org.tatrman.automation.runner.padded
import org.tatrman.automation.runner.unpadded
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
import org.tatrman.automation.toldAsLackOfMemory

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
                NUMBER -> BigDecimal(content).bindable("it")
                FLOAT -> float(content)
                BOOLEAN -> value.boolean
                TEXT -> content
                DATE -> LocalDate.parse(content)
                TIME -> utc(OffsetDateTime.parse(content))
            }
        } catch (e: ValueException) {
            throw e
        } catch (_: RuntimeException) {
            throw ValueException("it is no ${format ?: type}", FailureCode.OWN)
        }
    }

    /** The nearest one. Beyond the largest there is none, and the conversion would say infinity. */
    private fun float(content: String): Double =
        content.toDouble().also {
            if (!it.isFinite()) {
                throw ValueException("it is beyond what a float holds", FailureCode.OWN)
            }
        }

    companion object {
        fun utc(time: OffsetDateTime): LocalDateTime = time.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime()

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
    private val name = text.substringBefore('.')
    val field = text.substringAfter('.', name)
    private val ofRequest = name == REQUEST

    /** A step's name is there once in a workflow. No loop names its item by it. */
    private val step: WorkflowStep? = if (ofRequest) null else piece.steps.firstOrNull { it.name == name }

    private val loop: WorkflowStep? =
        if (ofRequest || step != null) null else piece.steps.firstOrNull { it.item == name }

    /** The name of a loop's item, when this is a column of it; null for every other value. */
    val item: String? = loop?.item

    /** The step that answered what the value is read from: for an item the one whose set the loop goes over. */
    private val source: WorkflowStep? = step ?: loop?.let { l -> piece.steps.firstOrNull { it.name == l.over } }

    /** Where the journal has what the value is read from, as the manifest names it; null for a field of the request. */
    val path: String? = source?.path

    /** What became of a write, and no column of what its operation answers. */
    private val ofWrite =
        '.' in text && step?.kind == WorkflowStep.CALL && step.writes == true && field in OF_A_WRITE

    /** True when the step answers a set. A text reads one value of it by this same reference. */
    val ofSet: Boolean = !ofWrite && (step?.out?.get("set") as? JsonPrimitive)?.content == "true"

    /** Null when the manifest declares no such value. */
    val type: ValueType? =
        if (ofWrite) ValueType.TEXT else declared(piece)

    private fun declared(piece: LoadedPiece): ValueType? =
        ValueType.of(
            when {
                ofRequest ->
                    piece.manifest.workflow
                        ?.request
                        ?.property()
                step?.kind == WorkflowStep.LET -> step.out
                else -> (source?.out?.get("schema") as? JsonObject ?: source?.out)?.property()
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

/**
 * The values that references name, for a run: fields of a request, outputs of its steps from the journal, and one value of
 * a set. Nothing of it is kept: a run's key, an output and a staged set do not change once they are there.
 */
internal object RunValues {
    /** A step that did not run has no row, and its values are null. */
    fun read(
        c: Connection,
        run: UUID,
        place: Place,
        references: Collection<Reference>,
    ): Map<Reference, JsonElement> {
        val reader = Reader(c, run)
        return references.associateWith { reader.read(place, it) }
    }

    /** The set that [of] names as a whole: a step's name, without a column. */
    fun set(
        c: Connection,
        run: UUID,
        place: Place,
        of: Reference,
        named: String,
    ): SetAt = Reader(c, run).set(place, of, named)

    /** The sets that [references] name as wholes, each by what the step answered for it. None of their rows is read. */
    fun sets(
        c: Connection,
        run: UUID,
        place: Place,
        references: Collection<Reference>,
    ): Map<Reference, SetAt> {
        val reader = Reader(c, run)
        return references.associateWith { reader.set(place, it, "the set ${it.text}") }
    }

    /** What the step that runs the workflow of [place] gives it, and beside it why a value cannot be read. */
    class Given(
        val inputs: JsonObject,
        val unread: JsonObject,
    )

    /** For the record of that step alone. The step inside that reads such a value says it by its own failure. */
    fun given(
        c: Connection,
        run: UUID,
        caller: Place.Caller,
    ): Given {
        val asked = caller.step.input.orEmpty()
        val references = asked.mapValues { Reference(caller.place.piece, it.value.ref) }
        return given(Reader(c, run), caller.place, references)
    }

    /** For the record of the round that [place] is of: its row of the loop's set, with every column. */
    fun item(
        c: Connection,
        run: UUID,
        place: Place,
    ): Given {
        val loop = checkNotNull(place.round) { "it is no round of a loop" }.loop
        val references = Loops.columns(place.piece, loop).associateWith { Reference(place.piece, "${loop.item}.$it") }
        return given(Reader(c, run), place, references)
    }

    private fun given(
        reader: Reader,
        place: Place,
        references: Map<String, Reference>,
    ): Given {
        val inputs = mutableMapOf<String, JsonElement>()
        val unread = mutableMapOf<String, JsonElement>()
        for ((name, reference) in references) {
            try {
                inputs[name] = reader.read(place, reference)
            } catch (e: ValueException) {
                unread[name] = JsonPrimitive(e.message)
            } catch (e: Throwable) {
                unread[name] =
                    when {
                        e.toldAsLackOfMemory() -> JsonPrimitive("the service ran out of memory")
                        e is StagingFailed -> JsonPrimitive("the staging store did not answer")
                        else -> throw e
                    }
            }
        }
        return Given(JsonObject(inputs), JsonObject(unread))
    }

    private class Reader(
        private val c: Connection,
        private val run: UUID,
    ) {
        private val outputs = mutableMapOf<String, JsonObject?>()

        /** By the set's path and the place in it. Several columns of one row are one reading, also of one that failed. */
        private val rows = mutableMapOf<Pair<String, Int>, Result<Map<String, Any?>>>()
        private val key by lazy {
            c.query("SELECT key::text FROM automation.runs WHERE id = ?", run) { json(it.getString(1)) }.single()
        }
        private val released by lazy {
            c
                .query("SELECT staging_released_at IS NOT NULL FROM automation.runs WHERE id = ?", run) {
                    it.getBoolean(1)
                }.single()
        }

        /** [named] is how a message names the value, by what the callers' texts say of it. */
        fun read(
            place: Place,
            of: Reference,
            named: String = of.text,
        ): JsonElement {
            if (of.type == null) throw ValueException("the manifest declares no value ${of.text}", FailureCode.OWN)
            if (of.path == null) return ofRequest(place, of, named)
            val path = place.at(of.path)
            val output = outputs.getOrPut(path) { output(path) }
            if (of.item != null) return ofItem(place, of, named, path, output)
            if (!of.ofSet) return of.read(output)
            return StagedSets.one(checkNotNull(place.sets), output, of, named, path) { released }
        }

        /** A step that did not run has answered no set, and an empty one would say that it found nothing. */
        fun set(
            place: Place,
            of: Reference,
            named: String,
        ): SetAt {
            if (of.path == null || !of.ofSet) {
                throw ValueException("the manifest declares no set ${of.text}", FailureCode.OWN)
            }
            val path = place.at(of.path)
            val output = outputs.getOrPut(path) { output(path) }
            if (output?.get("ref") !is JsonPrimitive) {
                throw ValueException("$named cannot be read: the step $path has answered none", FailureCode.OWN)
            }
            return SetAt(path, output, released)
        }

        private fun ofItem(
            place: Place,
            of: Reference,
            named: String,
            path: String,
            output: JsonObject?,
        ): JsonElement {
            val round = checkNotNull(place.roundOf(checkNotNull(of.item))) { "${of.text} is read outside its loop" }
            val number = round.number
            val row =
                rows.getOrPut(path to number) {
                    runCatching {
                        StagedSets.row(checkNotNull(place.sets), checkNotNull(output), number, "", path) { released }
                    }
                }
            return try {
                StagedSets.json(row.getOrThrow()[of.field], named)
            } catch (e: ValueException) {
                // The reading is the same for every column, and each says its own name.
                throw if (row.isFailure) ValueException("$named${e.message}", e.code) else e
            }
        }

        /** In a workflow that another one runs, the request is what that one's step gives it, read where that step stands. */
        private fun ofRequest(
            place: Place,
            of: Reference,
            named: String,
        ): JsonElement {
            val caller = place.caller ?: return of.read(key)
            val given = caller.step.input?.get(of.field) ?: return JsonNull
            return read(
                caller.place,
                Reference(caller.place.piece, given.ref),
                "${named.removeSuffix(
                    ",",
                )}, which the step ${caller.place.at(checkNotNull(caller.step.path))} gives as ${given.ref},",
            )
        }

        private fun output(path: String): JsonObject? =
            c
                .query(
                    // What became of a write is read by its step's name, as its outputs are.
                    "SELECT (coalesce(output, '{}') || CASE WHEN effect IS NULL THEN '{}' ELSE " +
                        "jsonb_build_object('effect', effect, 'refusedBy', effect_detail -> 'refusedBy', " +
                        "'reason', effect_detail -> 'reason') END)::text " +
                        "FROM automation.effects WHERE run_id = ? AND step_path = ?",
                    run,
                    path,
                ) { json(it.getString(1)) }
                .singleOrNull()

        private fun json(text: String) = Json.parseToJsonElement(text).jsonObject
    }
}

/** A value of the database as JSON has it. */
internal object Values {
    /** [giver] is who gave it, for the message about a value that no text has. */
    fun json(
        value: Any?,
        giver: String = "it",
    ): JsonElement =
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
                    throw ValueException("$giver gives $value, which is no number", FailureCode.OWN)
                }
            is LocalDate -> JsonPrimitive(value.toString())
            is LocalDateTime -> JsonPrimitive(value.toInstant(ZoneOffset.UTC).toString())
            is String -> JsonPrimitive(value.filter { it != NUL })
            else -> throw ValueException("$giver gives a value of a type that no text has", FailureCode.OWN)
        }
}

/**
 * One value from one expression. The SQL is the compiler's and runs as it is; each evaluation has a database of its own,
 * in memory, that reaches no file and loads no extension.
 */
internal object Expressions {
    fun evaluate(
        expression: String,
        inputs: Map<String, BoundValue>,
        settings: List<String> = DuckDb.CLOSED,
    ): JsonElement {
        PaddedConstants.first(expression)?.let { throw ValueException("the expression ${padded(it)}", FailureCode.OWN) }
        return open().use { c ->
            c.createStatement().use { st -> settings.forEach(st::execute) }
            val answer = telling { JdbcTables.query(c, "SELECT $expression", unpadded(inputs)) }
            Values.json(answer.rows.single().single(), "the expression")
        }
    }

    /** The same over whole [sets] too, each a table by its name in the expression. */
    fun evaluate(
        expression: String,
        inputs: Map<String, BoundValue>,
        sets: Map<String, Table>,
    ): JsonElement {
        PaddedConstants.first(expression)?.let { throw ValueException("the expression ${padded(it)}", FailureCode.OWN) }
        return DuckDbCombiner(DuckDb.CLOSED, unpadded = true, ::open).use { db ->
            val answer =
                telling {
                    sets.forEach(db::load)
                    db.query("SELECT $expression", inputs)
                }
            Values.json(answer.rows.single().single(), "the expression")
        }
    }

    private fun open() = DriverManager.getConnection("jdbc:duckdb:", ONE_THREAD)

    private fun <T> telling(work: () -> T): T =
        try {
            work()
        } catch (e: SQLException) {
            if (e.byLackOfMemory()) throw e
            // Behind an empty line the database repeats the statement.
            throw ValueException(e.message.orEmpty().substringBefore("\n\n"), FailureCode.OWN)
        }

    private val ONE_THREAD = Properties().apply { setProperty("threads", "1") }
}
