// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.journal

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.cibseven.bpm.engine.OptimisticLockingException
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.RecipeBlock
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorRead
import org.tatrman.automation.runner.DoorWrite
import org.tatrman.automation.runner.DoorWriteFailure
import org.tatrman.automation.runner.MESSAGE_TOO_LARGE
import org.tatrman.automation.workflow.CallScope
import org.tatrman.automation.workflow.FailureCode
import org.tatrman.automation.workflow.QueryCall
import org.tatrman.automation.workflow.StepAnswer
import org.tatrman.automation.workflow.ValueException
import org.tatrman.automation.workflow.Values
import org.tatrman.automation.workflow.VerdictRow
import org.tatrman.automation.workflow.Waits
import org.tatrman.plan.v1.ColumnRef
import org.tatrman.plan.v1.ColumnValue
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.FunctionCall
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWriteOp
import org.tatrman.plan.v1.RowWrites
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.ttr.metadata.model.WorldSchema
import org.tatrman.ttr.metadata.world.WorldResolution
import org.tatrman.ttr.metadata.world.WorldResolver
import org.tatrman.ttrp.resolve.LoadSourceResolver
import org.tatrman.ttrp.resolve.RecipePlacement
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import javax.sql.DataSource

/** What a step's decision leaves in the verdict table of its recipe. */
internal class VerdictWrite(
    val bundle: Bundle,
    val name: String,
    val recipe: RecipeBlock,
    /** The recipe's `values` fingerprint. */
    val parameters: String,
    val scope: CallScope,
    val path: String,
    /** The entry that decided. */
    val attempt: Int,
    val asOf: Instant,
    val rows: List<VerdictRow>,
)

/** How the table took the rows: [failure] is null when they are there. [record] is for the protocol. */
internal class VerdictsKept(
    val record: JsonObject,
    val failure: StepAnswer.Failed? = null,
)

/** Whether an entry into a step may still send its verdicts. */
internal fun interface VerdictEntries {
    /** False when the run or the step is over; an entry that another one has overtaken ends here with an exception. */
    fun maySend(
        write: VerdictWrite,
        again: Boolean,
    ): Boolean
}

/** Asks the ledger, under the run's lock. */
internal class LedgerEntries(
    private val ledger: DataSource,
) : VerdictEntries {
    /** After a cancel or the deadline a first send still belongs to the step in flight; no other does. */
    override fun maySend(
        write: VerdictWrite,
        again: Boolean,
    ): Boolean =
        ledger.readCommitted { c ->
            val run = lockRun(c, write.scope.run)
            val (state, attempt) =
                c
                    .query(
                        "SELECT state, attempt FROM automation.effects WHERE run_id = ? AND step_path = ?",
                        write.scope.run,
                        write.path,
                    ) { it.getString(1) to it.getInt(2) }
                    .single()
            when {
                run.sealed || state != "started" -> false
                attempt > write.attempt ->
                    throw OptimisticLockingException(
                        "another entry into the step ${write.path} of the run ${write.scope.run} decides, and ends it",
                    )
                else -> !again || !(run.cancelled || run.late)
            }
        }
}

/**
 * The verdicts of a run's decisions in the model's own verdict table, written through the door. Each send reads the rows
 * that the step has there, and one request deletes those and inserts the new ones: whatever an earlier send or an
 * interrupted entry left, exactly the rows of this evaluation stay. A request that comes after a later entry's rows
 * finds none of those it read, and fails whole on the first key that is there. The journal's row and the run's result are the truth,
 * and the table is their copy.
 */
class VerdictTable internal constructor(
    private val door: Door,
    /** Whether the entry may still send, asked right before each request; [LedgerEntries] outside a spec. */
    private val entries: VerdictEntries,
    /** `<world>/<storage>` of each storage that takes row writes. */
    private val writable: Set<String>,
    /** A read with this many rows may not be all there is. */
    private val readCeiling: Int,
    private val clock: () -> Instant = Instant::now,
    private val now: () -> Long = System::nanoTime,
    /** Scatters the waits between two sends, see [Waits]. */
    private val chance: () -> Double = Waits.AT_RANDOM,
    private val pause: (Duration) -> Unit = { Thread.sleep(it) },
) {
    /** [ledger] says whether an entry may still send. */
    constructor(door: Door, ledger: DataSource, writable: Set<String>, readCeiling: Int) :
        this(door, LedgerEntries(ledger), writable, readCeiling)

    /**
     * Leaves exactly the rows of [write] as those of its step, or says why not, within [time]. An entry that another one has
     * overtaken writes nothing and has no answer: the step is the other's to end.
     */
    internal fun replace(
        write: VerdictWrite,
        time: Duration,
    ): VerdictsKept {
        val end = now() + time.toNanos()
        val sends = mutableListOf<JsonObject>()
        val target =
            try {
                if (write.rows.size >= readCeiling) {
                    // They could be sent once, and never read back whole and replaced.
                    throw ValueException(
                        "the recipe ${write.name} gave ${write.rows.size} verdicts, and a decide of $readCeiling " +
                            "(query.maxLimit) or more is not sent",
                        FailureCode.OWN,
                    )
                }
                Target(write).also { replaceable(it, end) }
            } catch (e: ValueException) {
                return write.failed(checkNotNull(e.message), e.code, sends)
            }
        var unanswered = false
        var rowsFailed = 0
        val waits = Waits(Waits.LONGEST, chance)
        while (true) {
            val lost =
                try {
                    if (!send(target, end, again = sends.isNotEmpty())) return write.over(sends, unanswered)
                    return write.kept(sends)
                } catch (e: ValueException) {
                    return write.failed(checkNotNull(e.message), e.code, sends, unanswered)
                } catch (e: AutomationException) {
                    val code = (e.detail as? JsonObject)?.get("code").let { (it as? JsonPrimitive)?.contentOrNull }
                    if (code == MESSAGE_TOO_LARGE) {
                        sends += Lost(code, e.message.orEmpty(), "not_read", again = false).json()
                        return write.failed(write.tooLarge(e.message), FailureCode.OWN, sends, unanswered)
                    }
                    Lost(code ?: e.code.code, e.message.orEmpty(), "not_read", QueryCall.passing(code))
                } catch (e: DoorWriteFailure.TooLarge) {
                    unanswered = unanswered || e.sent
                    sends += Lost(e.code, e.message.orEmpty(), "too_large", again = false).json()
                    return write.failed(write.tooLarge(e.message), FailureCode.OWN, sends, unanswered)
                } catch (e: DoorWriteFailure.Unknown) {
                    unanswered = true
                    Lost(e.code, e.message.orEmpty(), "no_answer", again = true)
                } catch (e: DoorWriteFailure.RowFailed) {
                    Lost(e.code, e.message.orEmpty(), "row_failed", again = ++rowsFailed < 2)
                } catch (e: DoorWriteFailure.Refused) {
                    Lost(e.code, e.message.orEmpty(), "refused", QueryCall.passing(e.code))
                }
            sends += lost.json()
            val wait = waits.next()
            if (!lost.again || end - now() <= wait.toNanos()) {
                return if (unanswered && lost.again) {
                    write.failed("no answer came on the verdicts", FailureCode.of(NO_ANSWER), sends, true)
                } else {
                    write.failed("${lost.outcome}: ${lost.message}", FailureCode.of(lost.code), sends, unanswered)
                }
            }
            pause(wait)
        }
    }

    private fun VerdictWrite.tooLarge(why: String?) = "the verdicts of the recipe $name were not kept: $why"

    /**
     * Fails a decide that could be written once and then not be replaced, before anything is sent. What replaces its rows
     * deletes and inserts each of them, and the answers on the way grow with it; so it may fill half of a message. The rows
     * that an entry before this one left are not known here: the door measures the real request before each send.
     */
    private fun replaceable(
        target: Target,
        end: Long,
    ) {
        val write = target.write
        val most = (door.size(write.request(target, emptyList(), end)) ?: return).limit / 2

        fun refuse(bytes: String): Nothing =
            throw ValueException(
                "the recipe ${write.name} gave ${write.rows.size} verdicts that need a message of $bytes bytes to be " +
                    "replaced, and a decide of more than $most, half of grpc.max-message-size-bytes, is not sent",
                FailureCode.OWN,
            )

        // The longest that a time is written.
        val at = clock().truncatedTo(ChronoUnit.SECONDS).plusNanos(999_999_000)
        val rows = Rows(target)
        val replacing =
            write.rows.asSequence().map { rows.delete(target.key(it) + (WRITTEN_AT to JsonPrimitive(at.toString()))) } +
                write.rows.asSequence().map { rows.insert(it, at) }
        // One row at a time: far over the limit, all of them together could exhaust the memory.
        val least = replacing.sumOf { inMessage(it) }
        if (least > most) refuse("at least $least")
        val size = door.size(write.request(target, replacing.toList(), end)) ?: return
        if (size.bytes > most) refuse("${size.bytes}")
    }

    /** The bytes that [row] has in a message, without its frame: a plan travels as text, one letter for each byte. */
    private fun inMessage(row: RowWrite): Long {
        val bytes = row.toByteArray()
        return bytes.size.toLong() + bytes.count { it < 0 }
    }

    private fun VerdictWrite.request(
        target: Target,
        rows: List<RowWrite>,
        end: Long,
    ) = DoorWrite(
        run = scope.run,
        label = "$path/verdicts",
        world = scope.world,
        storage = target.storage,
        rows = RowWrites.newBuilder().addAllRows(rows).build(),
        parameters = emptyList(),
        identity = writer(scope),
        modelFp = bundle.modelFp,
        timeout = rest(end, this),
    )

    /** One read and one request. False when nothing more may leave, because the run or the step is over. */
    private fun send(
        target: Target,
        end: Long,
        again: Boolean,
    ): Boolean {
        val write = target.write
        val there = runBlocking { target.keys(rest(end, write)) }
        val at = clock().truncatedTo(ChronoUnit.MICROS)
        val rows = Rows(target).run { there.map(::delete) + write.rows.map { insert(it, at) } }
        if (!entries.maySend(write, again)) return false
        if (rows.isEmpty()) return true
        runBlocking { door.write(write.request(target, rows, end)) }
        return true
    }

    /** As whom the table is read and written. */
    private fun writer(scope: CallScope): RunIdentity = scope.identity

    private fun rest(
        end: Long,
        write: VerdictWrite,
    ): Duration {
        val left = Duration.ofNanos(end - now())
        if (left.toMillis() < 1) {
            throw ValueException("the verdicts of the recipe ${write.name} were not kept in time", FailureCode.OWN)
        }
        return left
    }

    private class Lost(
        val code: String,
        val message: String,
        val outcome: String,
        val again: Boolean,
    ) {
        fun json() =
            buildJsonObject {
                put("outcome", outcome)
                put("code", code)
                put("message", storable(message))
            }
    }

    private fun VerdictWrite.record(
        outcome: String,
        sends: List<JsonObject>,
    ) = buildJsonObject {
        put("table", recipe.verdictSchema?.entity)
        put("outcome", outcome)
        put("rows", rows.size)
        if (sends.isNotEmpty()) put("lost", JsonArray(sends))
    }

    private fun VerdictWrite.kept(sends: List<JsonObject>) = VerdictsKept(record("written", sends))

    /** The end of the step or of the run is written already, and this entry has nothing to add to it. */
    private fun VerdictWrite.over(
        sends: List<JsonObject>,
        unanswered: Boolean,
    ) = if (sends.isEmpty()) {
        VerdictsKept(record("not_sent", sends))
    } else {
        failed("nothing more is sent for this run", FailureCode.OWN, sends, unanswered)
    }

    /** [unanswered]: an earlier request may have been committed, whatever a later one met. */
    private fun VerdictWrite.failed(
        why: String,
        code: FailureCode,
        sends: List<JsonObject>,
        unanswered: Boolean = false,
    ) = VerdictsKept(
        record(if (unanswered) "no_answer" else "not_written", sends),
        StepAnswer.Failed(if (code == FailureCode.OWN) why else "the verdicts of the recipe $name: $why", code),
    )

    /** The verdict table of a recipe: its columns, and the storage of the run's world that has it. */
    private inner class Target(
        val write: VerdictWrite,
    ) {
        private val schema =
            checkNotNull(write.recipe.verdictSchema) { "the recipe ${write.name} has no verdict table" }
        val entity = schema.entity.removePrefix("er.entity.")
        val columns: Map<String, String> =
            schema.columns.associate { c -> c.text("name") to c.text("type") }

        /** What tells the rows of one step apart. */
        val key = write.recipe.keyColumns + ORDINAL
        val storage: String = storage()

        private fun storage(): String {
            val found =
                placed() ?: throw ValueException(
                    "no storage of the world ${write.scope.world} takes the verdicts of the recipe ${write.name} " +
                        "(not-writable)",
                    FailureCode.OWN,
                )
            if ("${write.scope.world}/$found" !in writable) {
                throw ValueException(
                    "the storage $found of the world ${write.scope.world} takes no rows (not-writable)",
                    FailureCode.OWN,
                )
            }
            return found
        }

        /** Where the compiler places an entity that no storage binds: the one that the world lets be written to. */
        private fun placed(): String? {
            val prepared = write.bundle.prepared
            val declared =
                (write.bundle.model.schemas["world"] as? WorldSchema)
                    ?.worlds
                    ?.values
                    ?.singleOrNull { it.qname.name == write.scope.world } ?: return null
            val world =
                (WorldResolver(prepared.snapshot, prepared.packageOf).resolve(declared.qname) as? WorldResolution.Ok)
                    ?.world ?: return null
            val source = LoadSourceResolver.unbound("er.entity.$entity", entity, emptyList())
            val storages = RecipePlacement.storages(source, world, prepared.index)
            if (RecipePlacement.failure(source, world, storages) != null) return null
            return storages.singleOrNull()
        }

        /** The values of [key] that [row] is written under. */
        fun key(row: VerdictRow): Map<String, JsonElement> =
            key.associateWith { if (it == ORDINAL) JsonPrimitive(row.ordinal) else row.candidate[it] ?: JsonNull }

        /**
         * [column] is the parameter of its name. The translator makes an equality with a text parameter blind to case, by a
         * function around both sides. Then no key of the table serves the read, and it finds the rows of a step whose path
         * differs in case. Two bounds with the same value it leaves as they are.
         */
        private fun exactly(column: String) = quoted(column).let { "$it >= :$column AND $it <= :$column" }

        /** The rows that the step has there: the columns of [key], and when each was written. */
        suspend fun keys(timeout: Duration): List<Map<String, JsonElement>> {
            val written = quoted(WRITTEN_AT)
            val answer =
                door.read(
                    DoorRead(
                        run = write.scope.run,
                        island = "${write.path}/verdicts",
                        world = write.scope.world,
                        storage = storage,
                        sql =
                            // As text: a time without a zone comes through a worker in the zone of its machine.
                            "SELECT ${key.joinToString { quoted(it) }}, " +
                                "CAST($written AS VARCHAR) AS $written FROM ${quoted(entity)} " +
                                "WHERE ${exactly(RUN)} AND ${exactly(STEP)}",
                        bindings =
                            mapOf(
                                RUN to BoundValue("text", write.scope.run.toString()),
                                STEP to BoundValue("text", write.path),
                            ),
                        identity = writer(write.scope),
                        modelFp = write.bundle.modelFp,
                        readCeiling = readCeiling,
                        columns = key.map { ManifestColumn(it, type(it)) } + ManifestColumn(WRITTEN_AT, "text"),
                        timeout = timeout,
                        objectsRead = setOf("er.entity.$entity"),
                    ),
                )
            if (answer.table.rows.size >= readCeiling || answer.warnings.any { it in PARTIAL }) {
                throw ValueException(
                    "the verdicts that the step has in the table of the recipe ${write.name} could not be read whole",
                    FailureCode.OWN,
                )
            }
            return answer.table.rows.map { row ->
                val at = checkNotNull(row.last()) { "a row of $entity says no time" }.toString().replace(' ', 'T')
                val keys =
                    row
                        .dropLast(
                            1,
                        ).map { Values.json(if (it is OffsetDateTime) it.toInstant().toString() else it) }
                key.zip(keys).toMap() + (WRITTEN_AT to JsonPrimitive(at))
            }
        }

        fun type(column: String): String =
            columns[column] ?: throw ValueException(
                "the verdict table of the recipe ${write.name} has no column $column",
                FailureCode.OWN,
            )
    }

    /**
     * The rows of one request. Every value is a literal of its row, which the database is given as a bound value; the
     * request has no parameters.
     */
    private class Rows(
        private val target: Target,
    ) {
        private val write = target.write
        private val step =
            mapOf(RUN to JsonPrimitive(write.scope.run.toString()), STEP to JsonPrimitive(write.path))

        /** Only the row that was read: one that a later entry has put in its place stays, and the insert beside it fails. */
        fun delete(read: Map<String, JsonElement>): RowWrite {
            val equal =
                (step + read).map { (name, value) ->
                    call(
                        "eq",
                        Expression.newBuilder().setColumnRef(ColumnRef.newBuilder().setName(name)).build(),
                        bound(name, value),
                    )
                }
            return row(RowWriteOp.DELETE).setWhere(call("and", *equal.toTypedArray())).build()
        }

        fun insert(
            verdict: VerdictRow,
            at: Instant,
        ): RowWrite {
            val own =
                mapOf(
                    ORDINAL to JsonPrimitive(verdict.ordinal),
                    "route" to Values.json(verdict.route),
                    "refused" to Values.json(verdict.refused?.json()?.toString()),
                    "as_of" to JsonPrimitive(write.asOf.toString()),
                    "verdict_reason" to Values.json(verdict.because),
                    "parameters_fp" to JsonPrimitive(write.parameters),
                    "run_as" to JsonPrimitive(write.scope.identity.principal),
                    WRITTEN_AT to JsonPrimitive(at.toString()),
                )
            return row(RowWriteOp.INSERT)
                .addAllValues(
                    (step + verdict.candidate + verdict.values + own).map { (name, value) ->
                        ColumnValue
                            .newBuilder()
                            .setName(name)
                            .setValue(bound(name, value))
                            .build()
                    },
                ).build()
        }

        private fun row(op: RowWriteOp) =
            RowWrite
                .newBuilder()
                .setOp(op)
                .setTarget(
                    QualifiedName
                        .newBuilder()
                        .setSchemaCode(SchemaCode.ER)
                        .setNamespace("entity")
                        .setName(target.entity),
                )

        private fun call(
            op: String,
            vararg of: Expression,
        ) = Expression
            .newBuilder()
            .setFunction(FunctionCall.newBuilder().setOperation(op).addAllOperands(of.toList()))
            .build()

        private fun bound(
            column: String,
            value: JsonElement,
        ): Expression {
            val literal = VerdictValues.literal(write.name, column, target.type(column), value)
            return Expression.newBuilder().setLiteral(literal).build()
        }
    }

    companion object {
        const val RUN = "run"
        const val STEP = "step"
        const val ORDINAL = "ordinal"
        const val WRITTEN_AT = "written_at"

        /** What [FailureCode]'s sentence calls "no answer came in time". */
        private const val NO_ANSWER = "deadline-exceeded"
        private val PARTIAL = setOf("security_predicate_applied", "top_n_applied")

        /** Whether the build that made [recipe] gave its verdict table a place for each step's rows. */
        fun fits(recipe: RecipeBlock): Boolean {
            val columns =
                recipe.verdictSchema
                    ?.columns
                    .orEmpty()
                    .map { it.text("name") }
            return STEP in columns && ORDINAL in columns
        }

        private fun JsonObject.text(name: String) = (getValue(name) as JsonPrimitive).content

        private fun quoted(name: String) = "\"${name.replace("\"", "\"\"")}\""
    }
}

/** A value of a verdict as the wire of a row write has it, by the type of its column. */
internal object VerdictValues {
    /** PostgreSQL makes a numeric of a double with this many digits; the wire has no decimal of its own. */
    private const val DIGITS = 15

    fun literal(
        recipe: String,
        column: String,
        type: String,
        value: JsonElement,
    ): Literal {
        val base = type.substringBefore('(').trim().lowercase()
        val tag =
            when (base) {
                "int", "integer", "bigint", "smallint", "tinyint", "long" -> "int"
                "decimal", "numeric", "money", "smallmoney", "float", "double", "real" -> "float"
                "bool", "boolean" -> "bool"
                "date", "datetime", "timestamp", "timestamptz" -> "datetime"
                else -> "text"
            }
        val bound = Literal.newBuilder().setType(tag)
        if (value == JsonNull) return bound.setIsNull(true).build()
        val content = (value as? JsonPrimitive)?.content ?: value.toString()
        try {
            when (tag) {
                "int" -> bound.intValue = BigDecimal(content).longValueExact()
                "float" -> {
                    if (base !in FLOATS && BigDecimal(content).stripTrailingZeros().precision() > DIGITS) {
                        throw ValueException(
                            "the recipe $recipe: $column has more than $DIGITS digits, and its verdict table " +
                                "cannot be given them exactly",
                            FailureCode.OWN,
                        )
                    }
                    bound.floatValue = content.toDouble()
                }
                "bool" -> bound.boolValue = value.let { it as JsonPrimitive }.boolean
                // The table's times have no zone: they are UTC.
                "datetime" ->
                    bound.datetimeValue =
                        if (base == "date") LocalDate.parse(content).toString() else utc(content)
                else -> bound.stringValue = content
            }
        } catch (e: ValueException) {
            throw e
        } catch (_: RuntimeException) {
            throw ValueException("the recipe $recipe: $column is no $base", FailureCode.OWN)
        }
        return bound.build()
    }

    private val FLOATS = setOf("float", "double", "real")

    private fun utc(text: String): String =
        runCatching { OffsetDateTime.parse(text).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime() }
            .getOrElse { LocalDateTime.parse(text) }
            .toString()
}
