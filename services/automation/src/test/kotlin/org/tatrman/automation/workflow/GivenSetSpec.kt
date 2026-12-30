// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.ManifestGiven
import org.tatrman.automation.bundle.RecipePiece
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.runner.Table
import org.tatrman.automation.staging.LocalStagingStore
import java.io.IOException
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Decisions over a set that another step of the run answered. */
class GivenSetSpec :
    StringSpec({
        val recipe =
            WorkflowBundles
                .load(WorkflowBundles.compiledNow())
                .pieces
                .getValue("missing_given")
                .recipe!!
        val caller = Caller("svc", "svc", emptySet(), TokenKind.SERVICE, "")
        val identity = RunIdentity(caller, RunAsRef.Caller, "svc", credential = null)
        val blocks = AGREED to listOf(listOf(1L, false), listOf(2L, true), listOf(3L, false))
        val ample = Duration.ofSeconds(60)

        fun set(
            vararg rows: List<Any?>,
            columns: List<ManifestColumn> = SHORT,
            read: (() -> Unit) = {},
        ) = GivenSet("lines", rows.size) { held ->
            read()
            rows.forEach(held::add)
            Table(columns, rows.toList())
        }

        fun ask(
            given: Map<String, GivenSet>,
            key: Long? = null,
            of: RecipePiece = recipe,
        ) = DecisionAsk(
            "missing_given",
            "sha256:f",
            of,
            CallScope(UUID.randomUUID(), "hero", identity),
            "verdicts",
            "m",
            key?.let { mapOf("block_id" to BoundValue("int", it)) },
            Instant.parse("2026-01-02T03:04:05Z"),
            ample,
            given,
        )

        fun decisions(
            door: PartsDoor = PartsDoor(blocks),
            ceiling: Int = 1_000,
            most: Long = Long.MAX_VALUE,
        ) = Decisions(door, ceiling, 1_000_000, most)

        fun Decided.said() = verdicts.rows.map { "${it.candidate.values.single()} ${it.route}: ${it.because}" }

        val short = arrayOf(listOf(1L, 3L), listOf(1L, 4L), listOf(2L, 1L))
        val told =
            listOf(
                "1 hand_over: 2 order lines are not in stock, 7 pieces short",
                "2 release: the customer agreed to a substitute",
                "3 release: every line is in stock",
            )

        "each candidate is decided over its own rows of the set, and the record says which step answered them" {
            val door = PartsDoor(blocks)
            var reads = 0
            val decided = decisions(door).decide(ask(mapOf("missing" to set(*short, read = { reads++ }))))
            decided.said() shouldBe told
            // The door is asked for the recipe's own part alone.
            door.asked.size shouldBe 1
            reads shouldBe 1
            decided.record["given"] shouldBe json("""[{"part": "missing", "step": "lines", "rows": 3}]""")
            decided.record.getValue("reads").toString() shouldContain "p_bad63bb0"
        }

        "a set without a row decides that there is none, by the types of its columns" {
            val decided = decisions().decide(ask(mapOf("missing" to set())))
            decided.said().map { it.substringAfter(": ") } shouldBe
                listOf("every line is in stock", "every line is in stock", "every line is in stock")
            decided.record["given"] shouldBe json("""[{"part": "missing", "step": "lines", "rows": 0}]""")
        }

        "a decision by a key is given the whole set, and comes to the same" {
            for ((i, line) in told.withIndex()) {
                val decided = decisions().decide(ask(mapOf("missing" to set(*short)), key = i + 1L))
                decided.said() shouldBe listOf(line)
                decided.record["given"] shouldBe json("""[{"part": "missing", "step": "lines", "rows": 3}]""")
                decided.record
                    .getValue("inputs")
                    .jsonObject
                    .getValue("missing")
                    .jsonObject
                    .getValue("rows") shouldBe json("[[1, 3], [1, 4], [2, 1]]")
            }
        }

        "rows of the set about no candidate are counted where every candidate is decided, and end nothing" {
            val more = short.toList() + listOf(listOf(9L, 1L), listOf(null, 1L))

            fun given(key: Long?) =
                decisions().decide(ask(mapOf("missing" to set(*more.toTypedArray())), key)).record["given"]
            given(null) shouldBe
                json(
                    """[{"part": "missing", "step": "lines", "rows": 5, "withoutCandidate": 1, "withoutKey": 1}]""",
                )
            given(1L) shouldBe json("""[{"part": "missing", "step": "lines", "rows": 5}]""")
        }

        "the decision is made again from its record, and nobody is asked for the set" {
            val nowhere = decisions(PartsDoor())
            val keyed = decisions().decide(ask(mapOf("missing" to set(*short)), key = 1L))
            val record = Json.parseToJsonElement("${keyed.record}").jsonObject
            nowhere.again("missing_given", recipe, record, ample)!!.said() shouldBe told.take(1)

            val all = decisions().decide(ask(mapOf("missing" to set(*short))))
            val staging = LocalStagingStore(Files.createTempDirectory("given"))
            all.inputs!!.stage(staging, "runs/a.jsonl", ample)
            val kept =
                RecordedDecision(
                    "missing_given",
                    recipe,
                    Json.parseToJsonElement("${all.record}").jsonObject,
                    BatchInputs.tables(staging.get("runs/a.jsonl")),
                )
            for ((i, line) in told.withIndex()) {
                val key = mapOf("block_id" to BoundValue("int", i + 1L))
                nowhere.again(kept, key, ample)!!.said() shouldBe listOf(line)
            }
        }

        "as many rows as a read may have are decided, and more are refused before anything is loaded" {
            val door = PartsDoor(blocks)
            // A read of three rows would come to this bound, so the parts have fewer.
            val two = PartsDoor(AGREED to blocks.second.take(2))
            decisions(two, ceiling = 3).decide(ask(mapOf("missing" to set(*short)))).said() shouldBe told.take(2)
            val failed =
                shouldThrow<NotDecided> {
                    decisions(door, ceiling = 2)
                        .decide(ask(mapOf("missing" to set(*short, read = { error("nobody loads it") }))))
                }
            failed.message shouldBe
                "the recipe missing_given is given 3 rows by the step lines, and at most 2 are allowed"
            failed.code shouldBe FailureCode.OWN
            failed.record["given"] shouldBe json("""[{"part": "missing", "step": "lines", "rows": 3}]""")
            door.asked.shouldBeEmpty()
        }

        "the rows of the set count in what a decision may hold, and its size is told" {
            val sizes = mutableListOf<Pair<Long, Boolean>>()

            fun sized(vararg rows: List<Any?>) =
                decisions().decide(ask(mapOf("missing" to set(*rows)))) { bytes, all -> sizes += bytes to all }
            sized()
            sized(*short)
            sizes.map { it.second } shouldBe listOf(true, true)
            // Six small numbers.
            sizes[1].first - sizes[0].first shouldBe 30
            val door = PartsDoor(blocks)
            shouldThrow<NotDecided> { decisions(door, most = 25).decide(ask(mapOf("missing" to set(*short)))) }
                .message
                .orEmpty() shouldContain "reads more than one decision may hold in memory"
            door.asked.shouldBeEmpty()
        }

        "a set that cannot be read ends the decision before anything else is read" {
            val door = PartsDoor(blocks)
            val gone = "the set lines cannot be read: the rows of the step lines are no longer kept"
            shouldThrow<NotDecided> {
                decisions(door).decide(
                    ask(mapOf("missing" to set(read = { throw ValueException(gone, FailureCode.OWN) }))),
                )
            }.message shouldBe gone
            // A store that does not answer may the next time: that is for who asked, and no end of the decision.
            shouldThrow<StagingFailed> {
                decisions(door).decide(
                    ask(mapOf("missing" to set(read = { throw StagingFailed(IOException("away")) }))),
                )
            }
            door.asked.shouldBeEmpty()
        }

        "of the set the recipe's columns are taken, in any order, and one that is not there is named" {
            val wide = listOf(ManifestColumn("remark", "text"), SHORT[1], SHORT[0])
            val rows = short.map { (block, quantity) -> listOf("r", quantity, block) }.toTypedArray()
            val decided = decisions().decide(ask(mapOf("missing" to set(*rows, columns = wide)), key = 1L))
            decided.said() shouldBe told.take(1)
            "${decided.record.getValue("inputs").jsonObject.getValue("missing")}".contains("remark") shouldBe false
            shouldThrow<NotDecided> {
                decisions().decide(ask(mapOf("missing" to set(listOf(1L), columns = SHORT.take(1)))))
            }.message shouldBe "the recipe missing_given is given no column short_quantity by the step lines"
        }

        "a column keeps the type that the set has it in, whatever the recipe says of it" {
            val more = listOf("packed", "agreed").map { ManifestColumn(it, "text") }
            val block = recipe.recipe.copy(given = listOf(ManifestGiven("missing", SHORT + more)))
            val texts = RecipePiece.files(recipe.body).associate { (file, _) -> file to recipe.statement(file) }
            val columns = SHORT + listOf(ManifestColumn("packed", "int"), ManifestColumn("agreed", "bool"))
            val rows = short.mapIndexed { i, row -> row + listOf(i.toLong(), i == 0) }.toTypedArray()
            val given = mapOf("missing" to set(*rows, columns = columns))
            val decided =
                decisions().decide(ask(given, key = 1L, of = RecipePiece(recipe.body.copy(recipe = block), texts)))
            decided.said() shouldBe told.take(1)
            decided.record
                .getValue("inputs")
                .jsonObject
                .getValue("missing")
                .jsonObject
                .getValue("rows") shouldBe json("[[1, 3, 0, true], [1, 4, 1, false], [2, 1, 2, false]]")
        }

        "a text of the set is compared without the blanks at its end" {
            val columns = listOf(SHORT[0], ManifestColumn("mark", "text"))
            val statement =
                """SELECT p."block_id", 'release' AS route, (SELECT CAST(count(*) AS TEXT) FROM "missing" r """ +
                    """WHERE r."block_id" = p."block_id" AND r."mark" = 'AB') AS because, NULL AS ttr_refused, """ +
                    """NULL AS ttr_refused_names, NULL AS ttr_explain FROM "p_bad63bb0" p ORDER BY 1"""
            val block = recipe.recipe.copy(given = listOf(ManifestGiven("missing", columns)))
            val texts = RecipePiece.files(recipe.body).associate { (file, _) -> file to recipe.statement(file) }
            val other =
                RecipePiece(
                    recipe.body.copy(recipe = block),
                    texts + (recipe.decision!!.combine.file to statement),
                )
            val marked = arrayOf(listOf(1L, "AB  "), listOf(1L, "AB"), listOf(1L, " AB"), listOf(2L, "ab"))
            val decided = decisions().decide(ask(mapOf("missing" to set(*marked, columns = columns)), of = other))
            withClue(decided.said()) {
                decided.verdicts.rows.map { it.because } shouldBe listOf("2", "0", "0")
            }
        }

        "a recipe that nobody gives its set to is not performed" {
            shouldThrow<NotDecided> { decisions().decide(ask(emptyMap())) }.message shouldBe
                "the recipe missing_given cannot be performed as its manifest has it"
        }
    })

private val AGREED = listOf("block_id", "substitute_agreed")
private val SHORT = listOf(ManifestColumn("block_id", "int"), ManifestColumn("short_quantity", "int"))

private fun json(text: String): JsonElement = Json.parseToJsonElement(text)
