// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.automation.byLackOfMemory
import java.time.DateTimeException
import java.time.OffsetDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.CandidateSource
import org.tatrman.automation.bundle.DecisionIsland
import org.tatrman.automation.bundle.ManifestGiven
import org.tatrman.automation.bundle.ManifestPart
import org.tatrman.automation.bundle.ManifestRecipe
import org.tatrman.automation.bundle.RecipePiece
import org.tatrman.automation.bundle.TypingRows
import org.tatrman.automation.journal.NUL
import org.tatrman.automation.llm.LlmFailure
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.CandidateScope
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorRead
import org.tatrman.automation.runner.DuckDb
import org.tatrman.automation.runner.DuckDbCombiner
import org.tatrman.automation.runner.HeldRows
import org.tatrman.automation.runner.IDENTITY_UNAVAILABLE
import org.tatrman.automation.runner.MESSAGE_TOO_LARGE
import org.tatrman.automation.runner.PaddedConstants
import org.tatrman.automation.runner.ReadResult
import org.tatrman.automation.runner.RecipeBindings
import org.tatrman.automation.runner.Table
import org.tatrman.automation.runner.TooMuchHeld
import org.tatrman.automation.runner.padded
import java.math.BigDecimal
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** One evaluation: of which recipe, for whom, and for which candidates. */
class DecisionAsk(
    val name: String,
    val fingerprint: String,
    val recipe: RecipePiece,
    /** Null when nothing is read. */
    val scope: CallScope?,
    /** The step's path. */
    val path: String,
    val modelFp: String,
    /** The one candidate, by the key's columns; null for every candidate the recipe finds. */
    val key: Map<String, BoundValue>?,
    val asOf: Instant,
    val timeout: Duration,
    /** The sets that other steps of the run answered, by the recipe's names for them. */
    val given: Map<String, GivenSet> = emptyMap(),
)

/** A set that the step at [step] answered, with so many [rows]. [read] loads them, and counts what they hold. */
class GivenSet(
    val step: String,
    val rows: Int,
    val read: (HeldRows) -> Table,
)

/** The verdicts, and what the protocol says of them. */
class Decided(
    val verdicts: Verdicts,
    /** The rows with a route or without one, but none that was refused, as the decision gave them. */
    val table: Table,
    val record: JsonObject,
    /** What the decision says of each candidate, whole: the record may have less. */
    val explained: List<Pair<JsonObject, JsonElement>> = emptyList(),
    /** Of a decision without a key, the rows it was made from: they are too many for the record. */
    val inputs: BatchInputs? = null,
) {
    /** For a key: whether there is such a candidate. One that no row of the table matches has a verdict without a route. */
    val found: Boolean get() = verdicts.rows.isNotEmpty()
}

/** An evaluation without a verdict. [record] is what the protocol says of it. */
internal class NotDecided(
    message: String,
    /** Whose text the message is. */
    val code: FailureCode,
    val record: JsonObject,
) : Exception(message)

/**
 * Performs the decision of a recipe that has a rule set. The parts it is made from are read through the door, at most
 * [READS] at once and those of a large decision one after the other, each once; the compiler's statement then decides over
 * them, in a database of its own in memory. A decision sees the whole picture or there is none: a read that row security
 * narrowed, or that came to the ceiling, ends the evaluation. It keeps nothing: another evaluation reads and decides anew.
 */
class Decisions(
    private val door: Door,
    /** A read with this many rows may not be all there is. A set of the run may have as many: that one is whole. */
    private val readCeiling: Int,
    /** The size up to which the rows a decision was given are kept with it. */
    private val maxRecordBytes: Long,
    /** What the parts of one decision may hold in the heap, in bytes. */
    private val maxHeldBytes: Long,
    /** The clock that a decision's time is measured by, in nanoseconds. */
    private val now: () -> Long = System::nanoTime,
    /**
     * So many values of its rows a record keeps at most. Few bytes can be many of them, and as JSON in memory a small number
     * takes some 75, in the record, in the protocol and again for each "why not".
     */
    private val maxRecordValues: Long = 500_000,
    /** Who asks an LLM; null where no gateway is set up. */
    private val typist: Typists? = null,
    /** Of the database that a decision is made in. */
    private val settings: List<String> = DuckDb.CLOSED,
    /** Scatters the waits before a read that never left is tried again, see [Waits]. */
    private val chance: () -> Double = Waits.AT_RANDOM,
    private val pause: suspend (Duration) -> Unit = { delay(it.toMillis()) },
) {
    /** Whether a recipe with an LLM call can be decided. */
    val asksLlm: Boolean get() = typist != null

    /**
     * [large]: it may be, and reads its parts one after the other, each when the message of the one before has gone. The
     * messages of several, beside the rows, are more than the heap is sure to hold. [sized] is told what it holds in the
     * heap: all of it as soon as its parts have come, and otherwise, on every way out, what it held by then. What an LLM
     * answers is told only when the decision is stopped because it holds too much.
     */
    fun decide(
        ask: DecisionAsk,
        large: Boolean = false,
        sized: (bytes: Long, all: Boolean) -> Unit = { _, _ -> },
    ): Decided = settled(Evaluation(ask, if (large) 1 else READS, sized)) { run() }

    /**
     * The decision of one candidate made again from what its [record] kept; nothing is read. Null when the rows it was
     * given were not kept. A database without a door behind it is all this needs.
     */
    fun again(
        name: String,
        recipe: RecipePiece,
        record: JsonObject,
        timeout: Duration,
    ): Decided? = RecordedDecision(name, recipe, record).let { again(it, it.key, timeout) }

    /** The same for the candidate with this [key], where the decision was about more than one. */
    internal fun again(
        kept: RecordedDecision,
        key: Map<String, BoundValue>,
        timeout: Duration,
    ): Decided? {
        val inputs = kept.inputs ?: return null
        return settled(Evaluation(kept.ask(key, timeout))) { over(inputs) }
    }

    private fun settled(
        evaluation: Evaluation,
        work: Evaluation.() -> Decided,
    ): Decided =
        try {
            evaluation.work()
        } catch (e: ValueException) {
            throw evaluation.failed(e)
        } catch (e: TooMuchHeld) {
            evaluation.tell(e.bytes, all = false)
            throw evaluation.failed(evaluation.tooMuch(e))
        } catch (_: TimeoutCancellationException) {
            throw evaluation.failed(evaluation.late())
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            throw evaluation.broken(e)
        } catch (e: IllegalStateException) {
            throw evaluation.broken(e)
        } finally {
            evaluation.ended()
        }

    private inner class Evaluation(
        private val ask: DecisionAsk,
        private val readsAtOnce: Int = READS,
        private val sized: (Long, Boolean) -> Unit = { _, _ -> },
    ) {
        private val recipe = ask.recipe.recipe
        private val island: DecisionIsland = checkNotNull(ask.recipe.decision) { "the recipe has no rule set" }
        private val end = now() + ask.timeout.toNanos()
        private val reads = ConcurrentHashMap<String, JsonObject>()

        /** What the record says of each set that is given. */
        private val sets =
            ask.given
                .mapValues { (name, set) ->
                    buildJsonObject {
                        put("part", name)
                        put("step", set.step)
                        put("rows", set.rows)
                    }
                }.toMutableMap()

        /** Of all parts together, and of what an LLM was asked and has answered. */
        private val held = HeldRows(maxHeldBytes)

        private var told = false

        fun tell(
            bytes: Long,
            all: Boolean,
        ) {
            told = true
            sized(bytes, all)
        }

        /** Refused, out of time or out of memory before all its parts had come, it has read what it has read. */
        fun ended() {
            if (!told) tell(held.bytes, all = false)
        }

        /** What an LLM was asked; null when nothing was. */
        private var typing: TypingSession? = null

        /** The parameters, and what the run gives a statement; none until they are read. */
        private var bindings: Map<String, BoundValue> = emptyMap()

        /** What is wrong with the rows of the answer; null while nothing is known to be. */
        private var misfits: Misfits? = null

        /** What a door, a transport or a database said: for the protocol, not for the caller. */
        @Volatile
        private var cause: String? = null

        fun failed(why: ValueException) = NotDecided(why.message.orEmpty(), why.code, record(emptyMap()))

        /** Entered again, it would break the same way. */
        fun broken(e: Exception): NotDecided {
            cause = e.message
            return failed(own("the recipe ${ask.name} cannot be performed as its manifest has it"))
        }

        /** A rule that no text can fulfil decides wrongly and says nothing, so the recipe is not performed. */
        private fun comparable() {
            val combined = island.typings.mapNotNull { (it.rows as? TypingRows.Combined)?.combine }
            val constant =
                (combined + island.combine).firstNotNullOfOrNull {
                    PaddedConstants.first(
                        ask.recipe.statement(it.file),
                    )
                }
            if (constant != null) throw own("the recipe ${ask.name} ${padded(constant)}")
        }

        private fun bind() {
            comparable()
            val read = ManifestRecipe(ask.name, parameters = recipe.parameters, bindings = recipe.bindings)
            bindings =
                try {
                    RecipeBindings.resolve(read, ask.asOf)
                } catch (e: IllegalArgumentException) {
                    throw own("the recipe ${ask.name}: ${e.message}")
                } catch (e: IllegalStateException) {
                    throw own("the recipe ${ask.name}: ${e.message}")
                } catch (_: ArithmeticException) {
                    throw own("the recipe ${ask.name}: a time it derives cannot be computed")
                } catch (_: DateTimeException) {
                    throw own("the recipe ${ask.name}: a time it derives cannot be computed")
                }
        }

        fun run(): Decided {
            bind()
            val (given, parts) =
                runBlocking(Dispatchers.IO) {
                    // Before any read: a set that is gone costs none, and its bytes are away when the messages come.
                    withTimeout(ask.timeout.toMillis()) { given() to read() }
                }
            tell(held.bytes, all = true)
            return decided(parts, given, keep = true)
        }

        private suspend fun given(): Map<String, Table> =
            recipe.given.associate { wanted ->
                val set = checkNotNull(ask.given[wanted.name]) { "nothing gives the set ${wanted.name}" }
                if (set.rows > readCeiling) {
                    throw own(
                        "the recipe ${ask.name} is given ${set.rows} rows by the step ${set.step}, " +
                            "and at most $readCeiling are allowed",
                    )
                }
                val table =
                    try {
                        runInterruptible { set.read(held) }
                    } catch (e: StagingFailed) {
                        if (over()) throw late()
                        throw e
                    }
                wanted.name to picked(wanted, set, table)
            }

        /** The columns that the recipe names. The set may have more, which nobody reads and no record keeps. */
        private fun picked(
            wanted: ManifestGiven,
            set: GivenSet,
            table: Table,
        ): Table {
            val at =
                wanted.columns.map { column ->
                    table.columns.indexOfFirst { it.name == column.name }.also {
                        if (it < 0) {
                            throw own(
                                "the recipe ${ask.name} is given no column ${column.name} by the step ${set.step}",
                            )
                        }
                    }
                }
            return Table(at.map(table.columns::get), table.rows.map { row -> at.map(row::get) })
        }

        /** [parts] are the rows that a decision was given before: they are in its record, and not kept once more. */
        fun over(parts: Map<String, Table>): Decided {
            bind()
            val typed = island.typings.map { Typed(it.call.island, parts.getValue(it.call.island), emptyList()) }
            val given = recipe.given.associate { it.name to parts.getValue(it.name) }
            return decided(island.parts.associateWith { parts.getValue(it.name) }, given, keep = false, typed)
        }

        /** [before] is what an LLM answered then; null when it is still to be asked. */
        private fun decided(
            read: Map<ManifestPart, Table>,
            sets: Map<String, Table>,
            keep: Boolean,
            before: List<Typed>? = null,
        ): Decided {
            val parts = read.filterKeys { it in island.parts }
            var typed = before.orEmpty()
            val (candidates, answer) =
                try {
                    DuckDbCombiner(settings, unpadded = true).use { db ->
                        inTime(db) {
                            (parts.mapKeys { it.key.name } + sets).forEach { (name, table) ->
                                db.load(name, table)
                                if (over()) throw late()
                            }
                            val found = candidates(parts, db)
                            val candidates = known(found)
                            if (before == null) {
                                read.forEach { (part, table) -> count(part, table, candidates) }
                                sets.forEach { (name, table) -> count(name, table, candidates) }
                                typed = typed(read, candidates, db)
                            }
                            typed.forEach { db.load(it.name, it.table) }
                            found to db.query(ask.recipe.statement(island.combine.file), bindings)
                        }
                    }
                } catch (e: SQLException) {
                    if (over()) throw late()
                    // Not the recipe's fault, and not in its words.
                    if (e.byLackOfMemory()) throw e
                    // Behind an empty line the database repeats the statement.
                    cause = e.message.orEmpty().substringBefore("\n\n")
                    throw own("the decision of the recipe ${ask.name} cannot be computed")
                }
            val remarks = typed.flatMap { it.remarks }.groupBy({ it.first }, { it.second })
            val told = Answer(ask.name, recipe.keyColumns, answer, ask.key, remarks.takeIf { typing != null })
            fits(candidates, answer)
            val verdicts = Verdicts(ask.name, told.rows)
            // What it was made from: the rows that were read, also those that only an LLM was asked about, the sets that
            // are given, and what an LLM typed.
            val given = read.mapKeys { it.key.name } + sets + typed.associate { it.name to it.table }
            val more =
                mapOf(
                    "decision" to verdicts.counts(),
                    "explain" to explained(told),
                ) + if (keep && ask.key != null) mapOf("inputs" to kept(given)) else emptyMap()
            val batch = if (keep && ask.key == null) BatchInputs(given, maxRecordBytes) else null
            return Decided(verdicts, told.decided, record(more), told.explained, batch)
        }

        /**
         * A verdict steers a write, so the answer is held against [candidates], and against all of them: with a key the
         * statement may rightly have decided others too.
         */
        private fun fits(
            candidates: Table,
            answer: Table,
        ) {
            val found = CandidateKeys.misfits(candidates, answer, recipe.keyColumns, recipe.decision.once)
            if (!found.any) return
            misfits = found
            throw found.failure(ask.name)
        }

        /** The rows of a read that are about no candidate: they are in its record, or they end the decision. */
        private fun count(
            part: ManifestPart,
            table: Table,
            candidates: Table,
        ) {
            if (!part.columns.map { it.name }.containsAll(recipe.keyColumns)) return
            val strays = strays(part, table, candidates)
            reads.computeIfPresent(part.name) { _, read -> JsonObject(read + strays.counts()) }
            // The source took each row's key for the one that was asked for. Without its candidate there is nothing to
            // decide. What is read for the texts alone is told by who asks about them.
            if (strays.any && part in island.parts && narrowed(part) && candidates.rows.isNotEmpty()) {
                throw strays.failure(ask.name, "rows", "read ${part.name}")
            }
        }

        /** The rows of a set that is given: they are in its record, and a set is given whole, so they end nothing. */
        private fun count(
            name: String,
            table: Table,
            candidates: Table,
        ) {
            if (!table.columns.map { it.name }.containsAll(recipe.keyColumns)) return
            sets.computeIfPresent(name) { _, set -> JsonObject(set + strays(null, table, candidates).counts()) }
        }

        /**
         * The rows of [table] about no candidate. Of what is read whole for one candidate none is counted: the rows of all
         * the others are there, and rightly.
         */
        private fun strays(
            part: ManifestPart?,
            table: Table,
            candidates: Table,
        ): Strays =
            if (ask.key != null && (part == null || !narrowed(part))) {
                Strays.NONE
            } else {
                CandidateKeys.strays(candidates, table, recipe.keyColumns)
            }

        /** Asks about the rows of [candidates] and about no others: an answer about another one would decide nothing. */
        private fun typed(
            read: Map<ManifestPart, Table>,
            candidates: Table,
            db: DuckDbCombiner,
        ): List<Typed> {
            if (island.typings.isEmpty()) return emptyList()
            val rows = read.mapKeys { it.key.name }
            island.typings
                .flatMap { (it.rows as? TypingRows.Combined)?.combine?.parts.orEmpty() }
                .distinct()
                .filter { name -> island.parts.none { it.name == name } }
                .forEach { db.load(it, rows.getValue(it)) }
            val asks =
                island.typings.map { typing ->
                    val all =
                        when (val from = typing.rows) {
                            is TypingRows.Read -> rows.getValue(from.part.name)
                            is TypingRows.Part -> rows.getValue(from.name)
                            is TypingRows.Combined -> db.query(ask.recipe.statement(from.combine.file), bindings)
                        }
                    val source =
                        when (val from = typing.rows) {
                            is TypingRows.Read -> from.part
                            is TypingRows.Part -> read.keys.first { it.name == from.name }
                            is TypingRows.Combined -> null
                        }
                    TypingAsk(
                        typing.call,
                        ask.recipe.llmTexts.getValue(typing.call.island),
                        CandidateKeys.about(candidates, all, recipe.keyColumns),
                        recipe.keyColumns,
                        strays(source, all, candidates),
                        // The source took each row's key for the one that was asked for. Without its candidate there is
                        // nothing to decide.
                        whole = source != null && narrowed(source) && candidates.rows.isNotEmpty(),
                    )
                }
            val typist = checkNotNull(typist) { "nobody can ask an LLM" }
            val run = checkNotNull(ask.scope) { "a decision that asks an LLM has to say for which run" }.run
            val session =
                typist
                    .session(
                        ask.name,
                        ask.path,
                        run,
                        held::add,
                    ) { Duration.ofNanos(end - now()) }
                    .also { typing = it }
            return try {
                runBlocking { session.type(asks) }
            } catch (e: LlmFailure) {
                cause = e.message
                if (over()) throw late()
                throw ValueException("an LLM call of the recipe ${ask.name} failed: ${e.code}", FailureCode.of(e.code))
            }
        }

        private fun candidates(
            parts: Map<ManifestPart, Table>,
            db: DuckDbCombiner,
        ): Table =
            when (val from = checkNotNull(island.candidates) { "nothing says what its candidates are" }) {
                is CandidateSource.Part -> parts.entries.first { it.key.name == from.name }.value
                is CandidateSource.Combined -> db.query(ask.recipe.statement(from.combine.file), bindings)
            }

        /** The candidates that are asked for. With a key twice, or without one, a decision would be about the wrong one. */
        private fun known(candidates: Table): Table {
            val key = recipe.keyColumns
            val asked = CandidateKeys.narrowed(candidates, ask.key)
            val keys = CandidateKeys.keysOf(asked, key)
            val named = key.joinToString(" and ")
            if (keys.any { null in it }) {
                throw own("the recipe ${ask.name} finds a candidate without a $named (null-key)")
            }
            if (keys.distinct().size < keys.size) {
                throw own("the recipe ${ask.name} finds two candidates with one $named (duplicate-key)")
            }
            return asked
        }

        private fun over() = now() - end >= 0

        /** The next evaluation would come to the same, so nothing is tried again. */
        fun tooMuch(e: TooMuchHeld) =
            own(
                "the recipe ${ask.name} reads more than one decision may hold in memory: ${e.megabytes()}",
            )

        fun late() = own("the recipe ${ask.name} was not decided within ${ask.timeout.toMillis()} ms")

        /** [work] in [db], which is stopped when the time is over: also a decision that came too late does not count. */
        private fun <T> inTime(
            db: DuckDbCombiner,
            work: () -> T,
        ): T =
            runBlocking {
                val stop =
                    launch(Dispatchers.IO) {
                        delay(Duration.ofNanos((end - now()).coerceAtLeast(0)).toMillis())
                        // Again and again: between two statements there is nothing to stop.
                        while (true) {
                            db.cancel()
                            delay(50)
                        }
                    }
                try {
                    withContext(Dispatchers.IO) { work() }
                } finally {
                    stop.cancelAndJoin()
                }
            }.also { if (over()) throw late() }

        private suspend fun read(): Map<ManifestPart, Table> =
            coroutineScope {
                val slots = Semaphore(readsAtOnce)
                (island.parts + island.beside)
                    .map { part -> async { part to slots.withPermit { read(part) } } }
                    .awaitAll()
                    .toMap()
            }

        /** A read that never left, because there was no token for it, is tried again while there is time; no other is. */
        private suspend fun read(part: ManifestPart): Table {
            val statement = scoped(part)
            val waits = Waits(Waits.LONGEST, chance)
            while (true) {
                val answer =
                    try {
                        door.read(
                            statement.copy(
                                timeout = Duration.ofNanos((end - now()).coerceAtLeast(1_000_000)),
                            ),
                        )
                    } catch (e: AutomationException) {
                        val code = codeOf(e)
                        if (code == IDENTITY_UNAVAILABLE) {
                            val wait = waits.next()
                            if (end - now() > wait.toNanos()) {
                                pause(wait)
                                continue
                            }
                        }
                        cause = e.message
                        // This text names the size, and is the service's own.
                        if (code == MESSAGE_TOO_LARGE) {
                            throw own("a read of the recipe ${ask.name} was refused: ${e.message}")
                        }
                        throw ValueException(
                            "a read of the recipe ${ask.name} was refused: $code",
                            FailureCode.of(code),
                        )
                    }
                return complete(part, statement.bindings, answer)
            }
        }

        /** Whether the source gives the rows of one candidate only. */
        private fun narrowed(part: ManifestPart) = ask.key != null && part.keyed && part.name !in island.combined

        private fun scoped(part: ManifestPart): DoorRead {
            val wrapped =
                if (ask.key == null || !narrowed(part)) {
                    CandidateScope.wrap(ask.recipe.statement(part.file), part.columns, null)
                } else {
                    val missing = ask.key.keys - part.columns.map { it.name }.toSet()
                    if (missing.isNotEmpty()) {
                        throw own(
                            "the recipe ${ask.name} reads the part ${part.name} by $missing, which it lacks",
                        )
                    }
                    CandidateScope.wrap(
                        ask.recipe.statement(part.file),
                        part.columns,
                        listOf(ask.key.mapValues { it.value.value }),
                    )
                }
            val scope = checkNotNull(ask.scope) { "a decision that reads has to say for whom" }
            val given = bindings.filterKeys { it in part.params } + wrapped.bindings
            given.forEach { (name, value) -> exactAtDoor(name, value) }
            return DoorRead(
                run = scope.run,
                island = "${ask.path}/${part.name}",
                world = scope.world,
                storage = part.storage,
                sql = wrapped.sql,
                bindings = given,
                identity = scope.identity,
                modelFp = ask.modelFp,
                readCeiling = readCeiling,
                columns = part.columns,
                timeout = ask.timeout,
                objectsRead = recipe.objectsRead.toSet(),
                held = held,
            )
        }

        private fun complete(
            part: ManifestPart,
            given: Map<String, BoundValue>,
            answer: ReadResult,
        ): Table {
            reads[part.name] =
                buildJsonObject {
                    put("part", part.name)
                    put("storage", part.storage)
                    // Its text is in the bundle the run is pinned to.
                    put("statement", part.file)
                    put("sha256", part.sha256)
                    put(
                        "parameters",
                        JsonArray(
                            given.map { (name, bound) ->
                                buildJsonObject {
                                    put("name", name)
                                    put("type", bound.type)
                                    put("value", recorded(bound.value))
                                }
                            },
                        ),
                    )
                    put("rows", answer.table.rows.size)
                    if (answer.warnings.isNotEmpty()) put("warnings", texts(answer.warnings.sorted()))
                }
            if (NARROWED in answer.warnings) {
                throw own(
                    "a read of the recipe ${ask.name} was narrowed by row security (${ErrorCode.RESTRICTED_VIEW.code})",
                )
            }
            if (answer.table.rows.size >= readCeiling || CAPPED in answer.warnings) {
                throw own(
                    "a read of the recipe ${ask.name} may not be complete (${ErrorCode.CANDIDATES_TRUNCATED.code})",
                )
            }
            return answer.table
        }

        private fun record(more: Map<String, JsonElement>): JsonObject =
            buildJsonObject {
                put("recipe", ask.name)
                put("fingerprint", ask.fingerprint)
                put("asOf", ask.asOf.toString())
                ask.key?.let { key -> put("key", JsonObject(key.mapValues { recorded(it.value.value) })) }
                put("parameters", JsonObject((bindings - "as_of").mapValues { recorded(it.value.value) }))
                put("reads", JsonArray((island.parts + island.beside).mapNotNull { reads[it.name] }))
                if (sets.isNotEmpty()) put(GIVEN, JsonArray(sets.values.toList()))
                typing?.record()?.takeIf { it.isNotEmpty() }?.let { put(StepRecords.LLM_CALLS, kept(it)) }
                misfits?.let { put("misfits", it.counts()) }
                more.forEach { (name, value) -> put(name, value) }
                cause?.let { put("cause", clean(it)) }
            }

        /** Calls that are too large for the record are there without their texts: the form of each has to be seen. */
        private fun kept(calls: JsonArray): JsonElement {
            val kept = bounded(JsonSize.of(calls)) { calls }
            if (kept !is JsonObject) return kept
            return JsonObject(kept + ("calls" to JsonArray(calls.map { JsonObject((it as JsonObject) - "asked") })))
        }

        /** What the decision was given, counted before anything is made of it: it may be far more than is kept. */
        private fun kept(tables: Map<String, Table>): JsonElement {
            val frame = inputs(tables) { JsonArray(emptyList()) }
            val bytes = JsonSize.of(frame) + tables.values.sumOf(::tableBytes)
            val values = tables.values.sumOf { it.rows.size.toLong() * it.columns.size }
            return bounded(bytes, values) {
                inputs(tables) { table -> JsonArray(table.rows.map { row -> JsonArray(row.map(::recorded)) }) }
            }
        }

        private fun inputs(
            tables: Map<String, Table>,
            rows: (Table) -> JsonArray,
        ) = JsonObject(
            tables.mapValues { (_, table) ->
                buildJsonObject {
                    put(
                        "columns",
                        JsonArray(
                            table.columns.map { c ->
                                buildJsonObject {
                                    put("name", c.name)
                                    put("type", c.type)
                                }
                            },
                        ),
                    )
                    put("rows", rows(table))
                }
            },
        )

        /** Whole for one candidate; of many, the rows that fired. */
        private fun explained(answer: Answer): JsonElement {
            val all =
                answer.explained.map { (candidate, explain) ->
                    buildJsonObject {
                        put("candidate", candidate)
                        put("explain", if (ask.key == null) fired(explain) else explain)
                    }
                }
            val whole = JsonArray(all)
            return bounded(JsonSize.of(whole)) { whole }
        }

        /** The decision stands when its record would be too large; the record then says so. */
        private fun bounded(
            bytes: Long,
            values: Long? = null,
            part: () -> JsonElement,
        ): JsonElement {
            if (bytes <= maxRecordBytes && (values ?: 0) <= maxRecordValues) return part()
            return buildJsonObject {
                put("notKept", true)
                put("bytes", bytes)
                values?.let { put("values", it) }
            }
        }
    }

    /** What the decision's statement answered, read by the names of its columns. */
    private class Answer(
        private val recipe: String,
        private val key: List<String>,
        answer: Table,
        /** The candidate that was asked for. The decision may have answered others too. */
        asked: Map<String, BoundValue>?,
        /** By the key as it compares, what an LLM took each text for; null when none was asked. */
        remarks: Map<List<Any?>, List<Remark>>?,
    ) {
        private val at = answer.columns.withIndex().associate { (i, c) -> c.name to i }
        private val values = answer.columns.map { it.name } - key.toSet() - OWN

        init {
            val missing = (key + OWN).filter { it !in at }
            if (missing.isNotEmpty()) throw own("the decision of the recipe $recipe answers no $missing")
        }

        private val table = CandidateKeys.narrowed(answer, asked)

        val rows: List<VerdictRow> =
            buildList {
                val seen = mutableMapOf<String, Int>()
                val keys = CandidateKeys.keysOf(table, key)
                for ((i, row) in table.rows.withIndex()) {
                    val verdict =
                        VerdictRow(
                            candidate = JsonObject(key.associateWith { value(row, it) }),
                            ordinal = 0,
                            route = text(row, ROUTE),
                            because = text(row, BECAUSE),
                            values = JsonObject(values.associateWith { value(row, it) }),
                            refused =
                                text(row, REASON)?.let { reason ->
                                    Refusal(reason, text(row, NAMES).orEmpty().split(", ").filter { it.isNotEmpty() })
                                },
                            remarks = remarks?.let { it[keys[i]].orEmpty() },
                        )
                    val ordinal = seen.merge(verdict.hash, 1, Int::plus)!! - 1
                    add(verdict.copy(ordinal = ordinal))
                }
            }

        val decided = table.copy(rows = table.rows.filter { it[at.getValue(REASON)] == null })

        /** Per candidate; the rows of one candidate all have the same. */
        val explained: List<Pair<JsonObject, JsonElement>> =
            rows.zip(table.rows).distinctBy { (verdict, _) -> verdict.hash }.mapNotNull { (verdict, row) ->
                text(row, EXPLAIN)?.let { verdict.candidate to parsed(it) }
            }

        private fun text(
            row: List<Any?>,
            column: String,
        ): String? = row[at.getValue(column)]?.toString()?.let(::clean)

        private fun value(
            row: List<Any?>,
            column: String,
        ): JsonElement =
            try {
                json(row[at.getValue(column)])
            } catch (e: ValueException) {
                throw own("the decision of the recipe $recipe: $column: ${e.message}")
            }

        private fun parsed(text: String) =
            try {
                Json.parseToJsonElement(text)
            } catch (_: IllegalArgumentException) {
                JsonPrimitive(text)
            }
    }

    companion object {
        /** What a record says of the sets that other steps of the run answered. */
        internal const val GIVEN = "given"
        private const val READS = 4
        private const val NARROWED = "security_predicate_applied"
        private const val CAPPED = "top_n_applied"
        private const val ROUTE = "route"
        private const val BECAUSE = "because"
        private const val REASON = "ttr_refused"
        private const val NAMES = "ttr_refused_names"
        private const val EXPLAIN = "ttr_explain"
        private val OWN = setOf(ROUTE, BECAUSE, REASON, NAMES, EXPLAIN)

        /** The door's own code when it gives one. */
        private fun codeOf(e: AutomationException): String =
            ((e.detail as? JsonObject)?.get("code") as? JsonPrimitive)?.contentOrNull ?: e.code.code

        private fun clean(text: String) = text.filter { it != NUL }

        private fun texts(of: List<String>) = JsonArray(of.map { JsonPrimitive(clean(it)) })

        /** A row of a model may have a time with a zone; it is told in UTC, as every other. */
        private fun json(value: Any?): JsonElement =
            Values.json(if (value is OffsetDateTime) value.toInstant().toString() else value)

        /** A value as the protocol has it: also one that JSON has no word for. */
        internal fun recorded(value: Any?): JsonElement =
            when (value) {
                is Double -> if (value.isFinite()) JsonPrimitive(value) else JsonPrimitive(value.toString())
                is Instant -> JsonPrimitive(value.toString())
                else -> json(value)
            }

        /** The bytes of a table's rows in the protocol's text, without the brackets around them all. */
        private fun tableBytes(table: Table): Long =
            JsonSize.commas(table.rows.size) +
                table.rows.sumOf(::rowBytes)

        /** The bytes of one row as a list. */
        internal fun rowBytes(row: List<Any?>): Long = 2L + JsonSize.commas(row.size) + row.sumOf(::recordedBytes)

        /** The size of what [recorded] gives. A text is counted where it is: it may be large, and has no copy then. */
        private fun recordedBytes(value: Any?): Long =
            if (value is String) JsonSize.quoted(value, left = NUL) else JsonSize.of(recorded(value))

        private fun fired(explain: JsonElement): JsonElement {
            val tables = (explain as? JsonObject)?.get("tables") as? JsonArray ?: return explain
            val kept =
                tables.map { table ->
                    val rows = (table as? JsonObject)?.get("rows") as? JsonArray ?: return@map table
                    val fired =
                        rows.filter {
                            ((it as? JsonObject)?.get("fired") as? JsonPrimitive)?.booleanOrNull ==
                                true
                        }
                    JsonObject(table + ("rows" to JsonArray(fired)))
                }
            return JsonObject(explain + ("tables" to JsonArray(kept)))
        }
    }
}

/** The door takes a number as a floating one, and another value than the one meant would read other rows. */
internal fun exactAtDoor(
    name: String,
    value: BoundValue,
) {
    val number = value.value as? BigDecimal ?: return
    if (BigDecimal(number.toDouble().toString()).compareTo(number) != 0) {
        throw own("the argument $name has more digits than a query can be given")
    }
}

/** A failure told in the service's own words: of the recipe, of what was asked, or of the time. */
private fun own(message: String) = ValueException(message, FailureCode.OWN)
