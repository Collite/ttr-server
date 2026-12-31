// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.bundle.LlmCallText
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.ManifestLlmCall
import org.tatrman.automation.bundle.ManifestLlmCall.Companion.CLOSED
import org.tatrman.automation.bundle.ManifestLlmCall.Companion.FREE
import org.tatrman.automation.bundle.ManifestLlmCall.Companion.KEY
import org.tatrman.automation.bundle.ManifestLlmCall.Companion.TEMPLATED
import org.tatrman.automation.bundle.ManifestLlmCall.Companion.UNKNOWN
import org.tatrman.automation.bundle.ManifestLlmColumn
import org.tatrman.automation.journal.NUL
import org.tatrman.automation.llm.LlmAnswer
import org.tatrman.automation.llm.LlmFailure
import org.tatrman.automation.llm.LlmField
import org.tatrman.automation.llm.LlmGateway
import org.tatrman.automation.llm.LlmQuestion
import org.tatrman.automation.llm.LlmShape
import org.tatrman.automation.runner.Table
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

/** A text and what an LLM took it for; null is what the call does not have. */
data class Remark(
    val text: String?,
    val type: String?,
) {
    fun json(): JsonObject =
        buildJsonObject {
            text?.let { put("text", it) }
            type?.let { put("type", it) }
        }
}

/** The rows that one LLM call of a recipe asks about, all of them of candidates. */
internal class TypingAsk(
    val call: ManifestLlmCall,
    val text: LlmCallText,
    val rows: Table,
    /** The columns that name a candidate. */
    private val key: List<String>,
    /** The rows that are not in [rows]. */
    val strays: Strays,
    /** Whether every row had to be about the candidate: then a stray one is a text that the decision would miss. */
    val whole: Boolean,
    /** Whether a templated field is the template's name alone, which a rule compares, and not with its parameters. */
    private val named: Boolean = true,
) {
    private val at = rows.columns.withIndex().associate { (i, c) -> c.name to i }
    private val texts = call.input.params.filter { it.type.substringBefore('(').lowercase() in TEXTS }
    private val free = call.fields.firstOrNull { it.of == FREE }?.name

    /** What a text was taken for: an item, or a template. */
    private val type = call.fields.firstOrNull { it.of == CLOSED } ?: call.fields.firstOrNull { it.of == TEMPLATED }

    val shape: LlmShape by lazy { call.shape() }

    /** How many rows have a text, known before any prompt is made. */
    val withText: Int = rows.rows.count(::hasText)

    /** Of each row the prompt with its values; null for one without a text, which nobody is asked about. */
    val prompts: List<String?> by lazy {
        // Rows with one text share one prompt: a text may be large.
        val made = HashMap<String, String>()
        rows.rows.map { row ->
            if (!hasText(row)) return@map null
            val values = call.input.params.associate { it.name to text(row, it.column) }
            // In one pass: a value that looks like a parameter stays what it is.
            val prompt =
                PARAMETER.replace(text.prompt) { found ->
                    val name = found.groupValues[1]
                    if (name in values) values[name].orEmpty() else found.value
                }
            made.getOrPut(prompt) { prompt }
        }
    }

    private fun hasText(row: List<Any?>) = texts.isEmpty() || texts.any { !text(row, it.column).isNullOrBlank() }

    /** The relation that the decision reads, and per candidate what each text was taken for. */
    fun typed(answers: Map<String, LlmAnswer>): Typed {
        val keys = CandidateKeys.keysOf(rows, key)
        val made = mutableListOf<List<Any?>>()
        val remarks = mutableListOf<Pair<List<Any?>, Remark>>()
        rows.rows.forEachIndexed { i, row ->
            for (record in prompts[i]?.let { answers.getValue(it).records } ?: unasked(row)) {
                made +=
                    call.out.columns.map { column ->
                        if (column.of == KEY) row[at.getValue(column.name)] else value(record, column)
                    }
                val text = if (free != null) record[free] else texts.firstOrNull()?.let { text(row, it.column) }
                remarks += keys[i] to Remark(text?.let(::clean), type?.let { value(record, it) })
            }
        }
        return Typed(call.island, Table(columns, made), remarks)
    }

    /** Of the relation that the decision reads. */
    val columns: List<ManifestColumn> by lazy {
        call.out.columns.map { column ->
            // The key is the candidate's, and so is its type: the manifest's has fewer names.
            val type = if (column.of == KEY) rows.columns[at.getValue(column.name)].type else column.type
            ManifestColumn(column.name, type)
        }
    }

    /**
     * The same of a relation that is there already, [made] with these [columns]. Null when it cannot be an answer to
     * these [rows]: each of them has at least one there, and one alone where the call answers one.
     */
    fun typed(made: Table): Typed? {
        val asked = rows.rows.indices.groupBy(CandidateKeys.keysOf(rows, key)::get)
        val keys = CandidateKeys.keysOf(made, key)
        val answers = keys.groupingBy { it }.eachCount()
        val fits =
            asked.all { (of, texts) ->
                val count = answers[of] ?: 0
                if (call.out.rows) count >= texts.size else count == texts.size
            }
        if (!fits) return null
        val place = made.columns.withIndex().associate { (i, c) -> c.name to i }
        val before = HashMap<List<Any?>, Int>()
        val remarks =
            made.rows.mapIndexed { i, row ->
                val of = keys[i]
                val number = before[of] ?: 0
                before[of] = number + 1
                val texts = asked[of].orEmpty()
                // When a candidate has several texts and more answers, nothing says which text an answer is about.
                val source = if (texts.size == answers[of]) texts[number] else texts.singleOrNull()
                val text =
                    if (free != null) {
                        place[free]?.let(row::get) as String?
                    } else {
                        source?.let { at -> this.texts.firstOrNull()?.let { text(rows.rows[at], it.column) } }
                    }
                of to Remark(text, type?.let { place[it.name] }?.let(row::get) as String?)
            }
        return Typed(call.island, made, remarks)
    }

    private fun value(
        record: Map<String, String>,
        column: ManifestLlmColumn,
    ): String? =
        record[column.name]?.let {
            if (named && column.of == TEMPLATED) LlmField.Template.nameOf(it) else clean(it)
        }

    /** The one record of a row that nobody is asked about. Without it a rule about every text would hold for a blank one. */
    private fun unasked(row: List<Any?>): List<Map<String, String>> {
        val blank = texts.firstOrNull()?.let { text(row, it.column) }
        return listOf(
            buildMap {
                for (field in call.fields) {
                    if (field.of != FREE) put(field.name, UNKNOWN) else blank?.let { put(field.name, it) }
                }
            },
        )
    }

    private fun text(
        row: List<Any?>,
        column: String,
    ): String? =
        when (val value = row[at.getValue(column)]) {
            null -> null
            is String -> clean(value)
            is OffsetDateTime -> value.toInstant().toString()
            else -> (Values.json(value) as JsonPrimitive).content
        }

    companion object {
        /** As the compiler finds one. */
        private val PARAMETER = Regex("\\{([\\p{L}_][\\p{L}\\p{N}_]*)\\}")
        private val TEXTS = setOf("text", "varchar", "nvarchar", "char", "string")

        /** A text may be large: it is copied only when something has to go. */
        fun clean(text: String) = if (NUL in text) text.filter { it != NUL } else text
    }
}

/** Fails when one of them lacks a text that the decision would miss. */
internal fun List<TypingAsk>.wholeFor(asker: String) {
    firstOrNull { it.whole && it.strays.any }?.let {
        throw it.strays.failure(asker, "texts", "input ${it.call.input.island}")
    }
}

/** An LLM's answers as the decision reads them. */
internal class Typed(
    val name: String,
    val table: Table,
    /** By the candidate's key as it compares, in the order of the rows. */
    val remarks: List<Pair<List<Any?>, Remark>>,
)

/** One evaluation's questions about texts. */
internal interface TypingSession {
    suspend fun type(of: List<TypingAsk>): List<Typed>

    /** What the protocol says of them. */
    fun record(): JsonArray
}

/** Who says what the texts are that a recipe or a step asks about: an LLM, or a golden case. */
abstract class Typists {
    /**
     * [asker] is what a failure names, and [path] is that of the step. [holds] is told of each text that the evaluation
     * holds from now on, and throws when that is too much. [left] is what is left of the evaluation's time.
     */
    internal abstract fun session(
        asker: String,
        path: String,
        run: UUID,
        holds: (List<Any?>) -> Unit,
        left: () -> Duration,
    ): TypingSession
}

/** Asks an LLM what a recipe wants typed: each text once in an evaluation, and only so many at a time. */
class Typist(
    private val gateway: LlmGateway,
    private val callsAtOnce: Int,
    private val maxCalls: Int,
    /** The sends of a call that says nothing of them. */
    private val defaultSends: Int,
) : Typists() {
    private companion object {
        const val GIVEN_UP = "given-up"
    }

    override fun session(
        asker: String,
        path: String,
        run: UUID,
        holds: (List<Any?>) -> Unit,
        left: () -> Duration,
    ): TypingSession = Session(asker, run, holds, left)

    /** One evaluation's questions. What was asked is in its [record], also after a failure. */
    internal inner class Session(
        private val recipe: String,
        private val run: UUID,
        /** Told of each text that the evaluation holds from now on; it throws when that is too much. */
        private val holds: (List<Any?>) -> Unit,
        /** What is left of the evaluation's time. */
        private val left: () -> Duration,
    ) : TypingSession {
        private inner class Question(
            val ask: TypingAsk,
            val prompt: String,
        ) {
            @Volatile
            var asked = false

            @Volatile
            var answer: LlmAnswer? = null

            @Volatile
            var failed: String? = null

            suspend fun put(): LlmAnswer {
                asked = true
                val name = ask.call.llmCall.name
                val rest = left()
                val question = LlmQuestion(name, ask.text.model, prompt, ask.shape, ask.text.sends ?: defaultSends)
                return try {
                    gateway.ask(question, run, minOf(ask.text.timeout ?: rest, rest)).also {
                        answer = it
                        holds(it.records.flatMap { record -> record.values } + it.content)
                    }
                } catch (e: LlmFailure) {
                    failed = e.code
                    throw e
                } catch (e: CancellationException) {
                    // Another question has failed, and nobody waits for this one.
                    failed = GIVEN_UP
                    throw e
                }
            }
        }

        private var asks: List<TypingAsk> = emptyList()
        private var questions: List<Question> = emptyList()

        override suspend fun type(of: List<TypingAsk>): List<Typed> {
            asks = of
            of.wholeFor(recipe)
            val rows = of.sumOf { it.withText }
            if (rows > maxCalls) {
                throw ValueException(
                    "the recipe $recipe would ask an LLM about $rows texts, and one step may ask about $maxCalls",
                    FailureCode.OWN,
                )
            }
            questions =
                of.flatMap { ask ->
                    ask.prompts
                        .filterNotNull()
                        .distinct()
                        .map { Question(ask, it) }
                }
            holds(questions.map { it.prompt })
            coroutineScope {
                val places = Semaphore(callsAtOnce)
                questions.map { question -> async { places.withPermit { question.put() } } }.awaitAll()
            }
            return of.map { ask ->
                ask.typed(questions.filter { it.ask === ask }.associate { it.prompt to checkNotNull(it.answer) })
            }
        }

        /** Per call the form it was asked in, every prompt that was sent, what was answered, and by which model. */
        override fun record(): JsonArray =
            JsonArray(
                asks.map { ask ->
                    val asked = questions.filter { it.ask === ask && it.asked }
                    buildJsonObject {
                        put("relation", ask.call.island)
                        put("call", ask.call.llmCall.name)
                        put("fingerprint", ask.call.llmCall.fingerprint)
                        put("model", ask.text.model)
                        if (asked.isNotEmpty()) put("form", ask.shape.form)
                        put("rows", ask.rows.rows.size)
                        put("withoutText", ask.rows.rows.size - ask.withText)
                        ask.strays.counts().forEach { (name, count) -> put(name, count) }
                        put("asked", JsonArray(asked.map(::told)))
                    }
                },
            )

        private fun told(question: Question): JsonObject =
            buildJsonObject {
                put("prompt", TypingAsk.clean(question.prompt))
                put("rows", question.ask.prompts.count { it == question.prompt })
                question.failed?.let { put("failed", it) }
                question.answer?.let { answer ->
                    put("answer", TypingAsk.clean(answer.content))
                    put("answeredBy", answer.served?.let(TypingAsk::clean))
                    put("sends", answer.sends)
                    put(
                        "records",
                        JsonArray(
                            answer.records.map { record ->
                                JsonObject(record.mapValues { JsonPrimitive(TypingAsk.clean(it.value)) })
                            },
                        ),
                    )
                }
            }
    }
}
