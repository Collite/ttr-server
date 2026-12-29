// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.RecipeBlock
import org.tatrman.automation.bundle.RecipePiece
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorRead
import org.tatrman.automation.runner.ReadResult
import org.tatrman.automation.runner.Table
import org.tatrman.automation.runner.unpadded
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** One candidate's key, written in another way by each of the reads that carry it. */
class OneKeySpec :
    StringSpec({
        val bundle = WorkflowBundles.load(WorkflowBundles.compiledNow())
        val identity =
            RunIdentity(Caller("svc", "svc", emptySet(), TokenKind.SERVICE, ""), RunAsRef.Caller, "svc", null)

        fun piece(name: String) = bundle.pieces.getValue(name).recipe!!

        fun decide(
            door: Door,
            recipe: RecipePiece,
            key: Map<String, BoundValue>? = null,
        ): Decided {
            val run = CallScope(UUID.randomUUID(), "hero", identity)
            val start = Instant.parse("2026-01-02T03:04:05Z")
            val ask = DecisionAsk("r", "sha256:f", recipe, run, "verdict", "sha256:m", key, start, LIMIT)
            return Decisions(door, 1000, 1_000_000, Long.MAX_VALUE).decide(ask)
        }

        fun Decided.again(recipe: RecipePiece) =
            Decisions({ error("nothing is read") }, 1000, 1_000_000, Long.MAX_VALUE)
                .again("r", recipe, Json.parseToJsonElement("$record").jsonObject, LIMIT)!!

        fun Decided.said() = verdicts.rows.map { "${it.route}: ${it.because}" }

        val kept = "keep: 1 overdue invoices, 900.00 owed"
        val free = "release: no overdue invoice"

        "an invoice counts for its block also when one of the two keys has blanks at its end" {
            val recipe = piece(PAYMENT).keyed("text", "text")
            for ((block, invoice) in listOf("A1" to "A1", "A1" to "A1   ", "A1   " to "A1", "A1 " to "A1   ")) {
                withClue("the block '$block', the invoice '$invoice'") {
                    val source = Source(blocks(block), invoices(invoice))
                    decide(source, recipe).said() shouldBe listOf(kept)
                    for (asked in listOf("A1", "A1  ")) {
                        val one = decide(source, recipe, mapOf("block_id" to BoundValue("text", asked)))
                        one.said() shouldBe listOf(kept)
                        // Told again it is the same, and the record has the rows as they were read.
                        one.again(recipe).said() shouldBe listOf(kept)
                        one.record.keysOf(INVOICES) shouldBe listOf(invoice)
                    }
                }
            }
        }

        "of two candidates each has its own rows, also when only one of them is written in two ways" {
            val source = Source(blocks("A1", "B2", "C3"), invoices("A1  ", "C3"))
            decide(source, piece(PAYMENT).keyed("text", "text")).said() shouldBe listOf(kept, free, kept)
        }

        "candidates that a statement finds over two databases meet the rows of both" {
            // The rule set reads what the second database has, in the place of the block's state.
            val plain = piece("block_before").keyed("text", "text")
            val file = plain.decision!!.combine.file
            val before = plain.statement(file).replace("r.\"state\"", "r.\"before\"")
            val recipe = plain.changed(texts = mapOf(file to before))
            for ((block, earlier) in listOf("A1" to "A1", "A1" to "A1  ", "A1  " to "A1")) {
                val source =
                    Source(
                        WHOLE_BLOCKS to listOf(listOf(block, 10L, "t", "active")),
                        EARLIER to listOf(listOf("r1", earlier, 10L, "removed"), listOf("r1", "B2", 20L, "active")),
                    )
                withClue("the block '$block', the earlier verdict '$earlier'") {
                    val key = mapOf("block_id" to BoundValue("text", "A1"))
                    val one = decide(source, recipe, key)
                    listOf(decide(source, recipe), one, one.again(recipe)).map { it.said() }.toSet() shouldBe
                        setOf(listOf("not_active: the block is already removed"))
                }
            }
        }

        "two databases meet by a column that is no key, however wide it is in each" {
            val recipe = piece("order_seen_before").typed("order_number", "text")
            for ((order, earlier) in listOf("N1" to "N1", "N1" to "N1  ", "N1  " to "N1")) {
                val source =
                    Source(
                        STATES to listOf(listOf(1L, order, "active")),
                        EARLIER to listOf(listOf("r1", 9L, earlier, "keep")),
                    )
                withClue("the order '$order', in the earlier verdict '$earlier'") {
                    val decided = decide(source, recipe, FIRST)
                    decided.said() shouldBe listOf("follow: 1 of the order were decided")
                    decided.again(recipe).said() shouldBe decided.said()
                }
            }
        }

        "a rule finds its constant in a column of a fixed width" {
            val recipe = piece("still_blocked")
            val narrow = decide(Source(STATES to listOf(listOf(1L, 10L, "active"))), recipe, FIRST)
            val wide = decide(Source(STATES to listOf(listOf(1L, 10L, "active    "))), recipe, FIRST)
            narrow.verdicts.rows
                .single()
                .route shouldBe "active"
            wide.verdicts.rows shouldBe narrow.verdicts.rows
            wide.again(recipe).verdicts.rows shouldBe narrow.verdicts.rows
        }

        "a blank in front, within a text or of another kind stays, and so does another case" {
            val recipe = piece("still_blocked")
            for (state in listOf(" active", "Active", "act ive", "active\t", "active\u00a0")) {
                withClue("'$state'") {
                    decide(Source(STATES to listOf(listOf(1L, 10L, state))), recipe)
                        .verdicts.rows
                        .single()
                        .route shouldBe "hand_over"
                }
            }
        }

        "the key of a verdict has no blanks at its end" {
            val decided = decide(Source(blocks("A1  "), invoices("A1")), piece(PAYMENT).keyed("text", "text"))
            decided.verdicts.rows.map { "${it.candidate}" } shouldBe listOf("""{"block_id":"A1"}""")
        }

        "a parameter with blanks at its end meets its text in a rule, and goes to a source as it is" {
            val plain = piece("clerk_block")
            val file = plain.decision!!.combine.file
            val rule = plain.statement(file).replace("p.c1 = 'active'", "p.c1 = p.c4")
            val recipe =
                plain.changed(mapOf(file to rule)) { block ->
                    block.copy(
                        parameters =
                            block.parameters.map {
                                if (it.name == "clerk") it.copy(value = "active  ") else it
                            },
                        parts = block.parts.map { it.copy(params = listOf("clerk")) },
                    )
                }
            for (state in listOf("active", "active    ")) {
                val source = Source(STATES to listOf(listOf(1L, 10L, state)))
                val decided = decide(source, recipe, FIRST)
                withClue("'$state'") {
                    decided.verdicts.rows
                        .single()
                        .route shouldBe "active"
                }
                source.given
                    .single()
                    .getValue("clerk")
                    .value shouldBe "active  "
                decided.record
                    .getValue("parameters")
                    .jsonObject
                    .getValue("clerk") shouldBe JsonPrimitive("active  ")
            }
        }

        "a workflow's expression has every text without the blanks at its end, and a write has it as it was given" {
            val workflow = bundle.pieces.getValue("release_blocked_order")
            val release = bundle.pieces.getValue("format_release")

            // Of a call in a `switch`, of an earlier step in an `if`, of the request in a `let`.
            for ((of, step, given, result) in listOf(
                Case(workflow, "by_type", "payment   ", JsonPrimitive("payment")),
                Case(workflow, "if_1", "release  ", JsonPrimitive(true)),
                Case(release, "outcome", "keep ", JsonPrimitive("not resolved")),
            )) {
                val performed = of.steps.single { it.name == step }
                val inputs =
                    performed.input!!.mapValues { (_, input) ->
                        ValuePerformers.bound(Reference(of, input.ref), JsonPrimitive(given))
                    }
                withClue(step) { Expressions.evaluate(performed.expr!!, inputs) shouldBe result }
            }
            for ((of, reference) in listOf(workflow to "block.block_type", release to "request.route")) {
                argument(Reference(of, reference), JsonPrimitive("A1  ")).value shouldBe "A1  "
            }
        }

        "a case of a switch that is written with blanks at its end is the same case" {
            val step =
                bundle.pieces
                    .getValue("release_blocked_order")
                    .steps
                    .single { it.name == "by_type" }
            val padded =
                step.copy(
                    branches =
                        step.branches!!.map { b ->
                            val case = b.value as? JsonPrimitive
                            if (case?.isString == true) b.copy(value = JsonPrimitive(case.content + "  ")) else b
                        },
                )
            padded.branches shouldNotBe step.branches
            for (type in listOf("payment", "payment ", "stock", " payment", "none")) {
                withClue("'$type'") {
                    ValuePerformers.branch(padded, JsonPrimitive(type)).getValue("branch") shouldBe
                        ValuePerformers.branch(step, JsonPrimitive(type.trimEnd(' '))).getValue("branch")
                }
            }
        }

        "a rule that compares a text with a constant that has blanks at its end is not decided" {
            val plain = piece("still_blocked")
            val file = plain.decision!!.combine.file
            val padded = plain.statement(file).replace("= 'active'", "= 'active  '")
            padded shouldNotBe plain.statement(file)
            for (state in listOf("active", "active  ")) {
                val source = Source(STATES to listOf(listOf(1L, 10L, state)))
                shouldThrow<NotDecided> { decide(source, plain.changed(mapOf(file to padded))) }.message shouldBe
                    "the recipe r compares a text with 'active  ', which has blanks at its end. This is refused, " +
                    "for no text that was read has them: write it without them"
                withClue("nothing is read for it") { source.given.size shouldBe 0 }
            }
        }

        "an expression that compares a text with such a constant is not computed" {
            val step =
                bundle.pieces
                    .getValue("release_blocked_order")
                    .steps
                    .single { it.name == "if_1" }
            val inputs = mapOf("route" to BoundValue("VARCHAR", "release"))
            Expressions.evaluate(step.expr!!, inputs) shouldBe JsonPrimitive(true)
            shouldThrow<ValueException> {
                Expressions.evaluate(step.expr.replace("'release'", "'release  '"), inputs)
            }.message shouldBe
                "the expression compares a text with 'release  ', which has blanks at its end. This is refused, " +
                "for no text that was read has them: write it without them"
        }

        "a text without blanks at its end is not copied" {
            val text = String(charArrayOf('A', ' ', '1'))
            unpadded(text) shouldBeSameInstanceAs text
        }

        "what is read whole for one candidate is not counted, and for all candidates it is" {
            val recipe = piece("block_before")
            val source =
                Source(
                    WHOLE_BLOCKS to listOf(listOf(1L, 10L, "t", "active")),
                    EARLIER to listOf(listOf("r1", 2L, 20L, "active"), listOf("r1", null, 20L, "active")),
                )
            decide(source, recipe).record.strays(recipe, EARLIER) shouldBe (1 to 1)
            decide(source, recipe, FIRST).record.strays(recipe, EARLIER) shouldBe (0 to 0)
        }

        "a key of two columns is one key when one of them is written in two ways" {
            val plain = piece(PAYMENT).keyed("text", "text")
            val file = plain.decision!!.combine.file
            val both =
                plain
                    .statement(file)
                    .replace("SELECT p.\"block_id\" AS k0", "SELECT p.\"block_id\" AS k0, p.\"customer\" AS k1")
                    .replace("WHERE r.\"block_id\" = p.k0", "WHERE r.\"block_id\" = p.k0 AND r.\"customer\" = p.k1")
                    .replace("SELECT p.k0 AS \"block_id\",", "SELECT p.k0 AS \"block_id\", p.k1 AS \"customer\",")
            val recipe =
                plain.changed(mapOf(file to both)) { it.copy(key = it.key + "customer_order.customer") }
            val source = Source(blocks("A1", "B2"), invoices("A1  ", "B2"))
            decide(source, recipe).said() shouldBe listOf(kept, kept)
        }

        "numbers and times that are written in two ways are one key" {
            val time = OffsetDateTime.parse("2026-01-02T10:00:00+02:00")
            for ((types, keys) in listOf(
                ("decimal" to "int") to (BigDecimal("1.00") to 1L),
                ("int" to "decimal") to (1L to BigDecimal("1.0")),
                ("float" to "decimal") to (10.4 to BigDecimal("10.4")),
                ("timestamptz" to "timestamptz") to (time to time.withOffsetSameInstant(ZoneOffset.UTC)),
            )) {
                withClue("$types $keys") {
                    val recipe = piece(PAYMENT).keyed(types.first, types.second)
                    decide(Source(blocks(keys.first), invoices(keys.second)), recipe).said() shouldBe listOf(kept)
                }
            }
        }

        "a number that fits no candidate is not rounded to one" {
            val recipe = piece(PAYMENT).keyed("int", "decimal")
            decide(Source(blocks(1L, 2L), invoices(BigDecimal("1.0"), BigDecimal("1.5"))), recipe).said() shouldBe
                listOf(kept, free)
        }

        "a row whose key fits no candidate is counted at its read, and one without a key apart" {
            val recipe = piece(PAYMENT).keyed("text", "text")
            val decided = decide(Source(blocks("A1", "B2"), invoices("A1 ", "a1", "Z9", null)), recipe)
            decided.said() shouldBe listOf(kept, free)
            decided.record.strays(recipe, INVOICES) shouldBe (2 to 1)
            // Nothing is said where there is nothing to say.
            decided.record
                .read(recipe, BLOCKS)
                .keys
                .none { it.startsWith("without") } shouldBe true
        }

        "a source that takes two keys for one stops the decision of one candidate, and its key is nowhere" {
            val recipe = piece(PAYMENT).keyed("text", "text")
            val key = mapOf("block_id" to BoundValue("text", "SECRET-A1"))
            for ((stray, counts) in listOf("secret-a1" to (1 to 0), null to (0 to 1))) {
                val source = Source(blocks("SECRET-A1"), invoices("SECRET-A1", stray), loose = true)
                lateinit var failed: NotDecided
                val lines = logged { failed = shouldThrow<NotDecided> { decide(source, recipe, key) } }
                withClue("the key $stray") {
                    val part = recipe.part(INVOICES)
                    failed.message shouldBe
                        "the recipe r asked for the rows of one candidate, and its read $part gave " +
                        "${counts.first} rows with another key and ${counts.second} without one"
                    failed.code shouldBe FailureCode.OWN
                    failed.record.strays(recipe, INVOICES) shouldBe counts
                    for (line in lines.map { it.formattedMessage }) line.lowercase() shouldNotContain "secret"
                }
            }
        }

        "without the candidate itself a row of another key stops nothing" {
            val recipe = piece(PAYMENT).keyed("text", "text")
            val source = Source(blocks(), invoices("a1"), loose = true)
            val decided = decide(source, recipe, mapOf("block_id" to BoundValue("text", "A1")))
            decided.found shouldBe false
            decided.record.strays(recipe, INVOICES) shouldBe (1 to 0)
        }

        "two candidates whose keys are one stay two, and are told before anything is changed" {
            val recipe = piece(PAYMENT).keyed("text", "text")
            shouldThrow<NotDecided> { decide(Source(blocks("A1", "A1  "), invoices("A1")), recipe) }
                .message shouldContain "(duplicate-key)"
        }
    })

private val LIMIT = Duration.ofSeconds(120)
private const val PAYMENT = "release_payment_block"
private val BLOCKS = listOf("block_id", "order_number", "state", "customer")
private val INVOICES = listOf("block_id", "customer", "invoice_id", "open_amount")
private val WHOLE_BLOCKS = listOf("block_id", "order_number", "block_type", "state")
private val FIRST = mapOf("block_id" to BoundValue("INTEGER", 1L))
private val STATES = listOf("block_id", "order_number", "state")
private val EARLIER = listOf("run", "block_id", "order_number", "route")

private fun blocks(vararg keys: Any?) = BLOCKS to keys.map { listOf(it, 10L, "active", 7L) }

private fun invoices(vararg keys: Any?) =
    INVOICES to keys.mapIndexed { i, key -> listOf(key, 7L, i.toLong(), BigDecimal("900.00")) }

/** A [step] of a workflow whose texts are all [given], and what its expression comes to. */
private data class Case(
    val of: LoadedPiece,
    val step: String,
    val given: String,
    val result: JsonPrimitive,
)

/** A database that compares keys as one with columns of a fixed width does; a [loose] one takes every key for the asked one. */
private class Source(
    private vararg val rows: Pair<List<String>, List<List<Any?>>>,
    private val loose: Boolean = false,
) : Door {
    /** What each read was given. */
    val given = CopyOnWriteArrayList<Map<String, BoundValue>>()

    override suspend fun read(read: DoorRead): ReadResult {
        given += read.bindings
        val names = read.columns.map { it.name }
        val all = rows.toMap().getValue(names)
        val asked = read.bindings["_au_port_0_0"]
        val found =
            all.filter {
                asked == null ||
                    loose ||
                    CandidateKeys.comparable(it[names.indexOf("block_id")]) ==
                    CandidateKeys.comparable(asked.value)
            }
        return ReadResult(Table(read.columns, found), emptySet())
    }
}

/** The recipe with a key of the type [candidates] in the read that the candidates come from, and [others] elsewhere. */
private fun RecipePiece.keyed(
    candidates: String,
    others: String,
): RecipePiece {
    fun List<ManifestColumn>.keyed(type: String) = map { if (it.name == "block_id") it.copy(type = type) else it }
    val islands =
        body.islands.map { island ->
            island.copy(outputs = island.outputs.map { it.copy(columns = it.columns.keyed(candidates)) })
        }
    return RecipePiece(body.copy(islands = islands), statements()).changed { block ->
        block.copy(
            parts =
                block.parts.map { part ->
                    val first = part.columns.any { it.name == "state" }
                    part.copy(columns = part.columns.keyed(if (first) candidates else others))
                },
        )
    }
}

/** The recipe with the [type] for every column of this name that a read has. */
private fun RecipePiece.typed(
    column: String,
    type: String,
) = changed { block ->
    block.copy(
        parts =
            block.parts.map { part ->
                part.copy(columns = part.columns.map { if (it.name == column) it.copy(type = type) else it })
            },
    )
}

private fun RecipePiece.statements() = RecipePiece.files(body).associate { (file, _) -> file to statement(file) }

private fun RecipePiece.changed(
    texts: Map<String, String> = emptyMap(),
    change: (RecipeBlock) -> RecipeBlock = { it },
) = RecipePiece(body.copy(recipe = change(recipe)), statements() + texts)

private fun RecipePiece.part(columns: List<String>) =
    recipe.parts.single { part -> part.columns.map { it.name } == columns }.name

/** What the record has of the read with these columns. */
private fun JsonObject.read(
    recipe: RecipePiece,
    columns: List<String>,
): JsonObject {
    val part = recipe.part(columns)
    return getValue("reads").jsonArray.map { it.jsonObject }.single {
        it
            .getValue(
                "part",
            ).jsonPrimitive.content == part
    }
}

/** Of the read with these columns: the rows whose key fits no candidate, and those without one. */
private fun JsonObject.strays(
    recipe: RecipePiece,
    columns: List<String>,
): Pair<Int, Int> {
    val read = read(recipe, columns)
    return listOf("withoutCandidate", "withoutKey").map { read[it]?.jsonPrimitive?.int ?: 0 }.let { (a, b) -> a to b }
}

/** The keys of the kept rows of the read with these columns. */
private fun JsonObject.keysOf(columns: List<String>): List<String> =
    getValue("inputs")
        .jsonObject.values
        .single { input ->
            input.jsonObject.getValue("columns").jsonArray.map {
                it.jsonObject
                    .getValue("name")
                    .jsonPrimitive.content
            } ==
                columns
        }.jsonObject
        .getValue("rows")
        .let { it as JsonArray }
        .map {
            it.jsonArray
                .first()
                .jsonPrimitive.content
        }

/** Everything that the service logs while [work] runs, at any level. */
private fun logged(work: () -> Unit): List<ILoggingEvent> {
    val root = LoggerFactory.getLogger("org.tatrman.automation") as Logger
    val before = root.level
    val seen = ListAppender<ILoggingEvent>().apply { start() }
    root.level = Level.ALL
    root.addAppender(seen)
    try {
        work()
    } finally {
        root.detachAppender(seen)
        root.level = before
    }
    return seen.list.toList()
}
