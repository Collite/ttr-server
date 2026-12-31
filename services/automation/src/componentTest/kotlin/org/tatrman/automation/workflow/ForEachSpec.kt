// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.runner.CallOutcome
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorCall
import org.tatrman.automation.runner.DoorQuery
import org.tatrman.automation.runner.DoorRead
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.runner.ProcedureRoute
import org.tatrman.automation.runner.QueryAnswer
import org.tatrman.automation.runner.StandInDoor
import org.tatrman.automation.runner.StandInDoor.Meets
import org.tatrman.automation.runner.Table
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.automation.staging.StagingStore
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Compiled workflows with a loop, and with expressions over a set, from their request to their result. */
class ForEachSpec :
    StringSpec({
        lateinit var dir: Path

        /** Where the sets of the replica that was served last are. */
        lateinit var kept: StagingStore
        beforeEach {
            WorkflowRig.reset()
            dir = WorkflowBundles.compiledNow()
        }
        afterEach { dir.toFile().deleteRecursively() }

        fun served(
            door: Door,
            storeOf: (StagingStore) -> StagingStore = { it },
            maxRounds: Int = 1_000,
            bound: ((closing: Boolean) -> Int)? = null,
            maxHeldBytes: Long = Long.MAX_VALUE,
            configured: (WorkflowConfig) -> WorkflowConfig = { it },
            block: (BundleReplica) -> Unit,
        ) {
            val staging = storeOf(LocalStagingStore(Files.createTempDirectory("for-each")))
            kept = staging
            val performers =
                { most: Int ->
                    ServicePerformers(
                        QueryCall(door, setOf("hero/erp"), staging, 5_000),
                        CallDefaults(),
                        DecideStep(Decisions(door, 1_000, 1_000_000, Long.MAX_VALUE), staging, Duration.ofSeconds(60)),
                        ProcedureCall(door, mapOf("hero/hartland_erp" to ProcedureRoute("erp-write", "erp-main"))),
                        most,
                        maxHeldBytes,
                    )
                }.let { of -> bound?.let { Bounded(of, it) } ?: of(maxRounds) }
            asCaller {
                BundleReplica("r0", { WorkflowBundles.checkout(dir) }, performers, configured = configured).use {
                    it.refresh()
                    it.rig.engine.start()
                    block(it)
                }
            }
        }

        fun BundleReplica.ask(
            workflow: String,
            more: String = "",
        ): UUID =
            rig.runs
                .request(
                    WorkflowRig.CALLER,
                    """{"workflow": "$workflow", "requestId": "one", "key": {"order": 3}$more}""",
                ).id

        /** Three blocks: of the first one line in two is too many, of the second its only one, and the third has none. */
        fun stockNoteNone() =
            RoundsDoor {
                when {
                    it.label == "blocks" -> listOf(listOf(1L, "stock"), listOf(2L, "note"), listOf(3L, "none"))
                    it.label.endsWith("/lines") ->
                        when (it.only()) {
                            1L -> listOf(listOf(11L, 1L), listOf(12L, 20L))
                            2L -> listOf(listOf(21L, 20L))
                            else -> emptyList()
                        }
                    else -> listOf(listOf("of ${it.only()}", null))
                }
            }

        fun BundleReplica.case(run: UUID): JsonObject =
            json(checkNotNull(RunCases(rig.db, kept, 1_000_000, KeptRows { null }).of(run)))

        fun BundleReplica.paths(run: UUID) = rig.journal(run).map { it.substringBefore(' ') }

        fun BundleReplica.record(
            run: UUID,
            path: String,
        ) = rig.protocol(run).single { it.text("step") == path }

        fun BundleReplica.partial(run: UUID) =
            rig.rows("SELECT partial FROM automation.runs WHERE id = ?", run) { it.getBoolean(1) }.single()

        fun JsonObject.failure() =
            getValue("failure").jsonObject.let { Triple(it.text("step"), it.text("kind"), it.text("message")) }

        fun JsonObject.effects() =
            getValue("effects").jsonArray.map { it.jsonObject.text("step") to it.jsonObject.text("effect") }

        "every round runs the workflow it names for its own row, and what comes after the loop reads the set again" {
            val door =
                RoundsDoor(
                    PartsDoor(
                        STOCK_BLOCKS to listOf(1L, 2L, 3L).map { listOf(it, 3L, "active", null) },
                        MISSING to emptyList(),
                    ),
                ) {
                    when {
                        it.label == "blocks" -> listOf(listOf(1L, "stock"), listOf(2L, "stock"), listOf(3L, "stock"))
                        it.label == "left" -> listOf(listOf(9L, "credit"))
                        else -> listOf(listOf("stock", null))
                    }
                }
            served(door) { b ->
                val run = b.ask("release_order")
                val result = b.rig.sealed(run)
                withClue("$result\n${b.rig.journal(run).joinToString("\n")}") {
                    result.text("status") shouldBe "done"
                    result.getValue("returned") shouldBe json("""{"outcome": "blocks left", "blocks_left": 1}""")
                    result.getValue("rounds") shouldBe
                        array(
                            """[{"step": "per_block", "round": 0, "item": {"block_id": 1}, "outcome": "done"},
                                {"step": "per_block", "round": 1, "item": {"block_id": 2}, "outcome": "done"},
                                {"step": "per_block", "round": 2, "item": {"block_id": 3}, "outcome": "done"}]""",
                        )
                    result.effects() shouldBe
                        (0..2).map { "per_block[$it]/released/release" to "done_confirmed" }
                    b.partial(run) shouldBe false
                }
                door.calls.sends.map { it.key } shouldBe (0..2).map { "$run/per_block[$it]/released/release" }
                // Each round asks about its own block, and its rows are staged under its own path.
                door.queries.filter { it.label.endsWith("/block") }.map { it.label to it.only() } shouldBe
                    (0..2).map { "per_block[$it]/released/block" to it + 1L }
                b.rig.journal(run).filter { "/" !in it } shouldContainExactly
                    listOf("blocks", "per_block[0]", "per_block[1]", "per_block[2]", "per_block", "left", "blocks_left")
                        .plus("outcome")
                        .map { "$it finished ok - 1" }
                // Nothing of the rows is with the engine, and the whole row is with the round's record.
                b.record(run, "per_block[1]").getValue("item") shouldBe
                    json("""{"block_id": 2, "block_type": "stock"}""")
                b.rig.engineIsEmpty()
            }
        }

        "a round that fails ends alone: by its text, by the one of a workflow it runs, and by a step" {
            val door =
                RoundsDoor {
                    when {
                        it.label == "blocks" ->
                            listOf(
                                listOf(1L, "stock"),
                                listOf(2L, "credit"),
                                listOf(-3L, "stock"),
                                listOf(4L, "stock"),
                                listOf(5L, "stock"),
                            )
                        else -> listOf(listOf("stock", null))
                    }
                }
            door.refused = { it.only() == 4L }
            served(door) { b ->
                val run = b.ask("release_each")
                val result = b.rig.sealed(run)
                withClue("$result\n${b.rig.journal(run).joinToString("\n")}") {
                    result.text("status") shouldBe "partial"
                    result.getValue("returned") shouldBe json("""{"order": 3}""")
                    result.getValue("failure") shouldBe Json.parseToJsonElement("null")
                    b.partial(run) shouldBe true
                    result.rounds() shouldContainExactly
                        listOf(
                            "per_block 0 done -",
                            "per_block 1 failed per_block[1]/ttr_fail_1",
                            "per_block 2 failed per_block[2]/checked/ttr_fail_1",
                            "per_block 3 failed per_block[3]/checked/said/block",
                            "per_block 4 done -",
                        )
                    result.items()[1] shouldBe json("""{"block_id": 2, "block_type": "credit"}""")
                    result.effects() shouldBe
                        listOf(0, 4).map { "per_block[$it]/freed" to "done_confirmed" }
                }
                b.record(run, "per_block[1]").text("error") shouldBe "a person releases a credit block"
                b.record(run, "per_block[1]").text("failedAt") shouldBe "per_block[1]/ttr_fail_1"
            }
        }

        "when every round has failed the loop has, and says how many there were and what the first one met" {
            val door =
                RoundsDoor {
                    if (it.label == "blocks") listOf(listOf(1L, "credit"), listOf(-2L, "stock")) else error("not asked")
                }
            served(door) { b ->
                val run = b.ask("release_each")
                val result = b.rig.sealed(run)
                withClue("$result\n${b.rig.journal(run).joinToString("\n")}") {
                    result.failure() shouldBe
                        Triple(
                            "per_block",
                            "step",
                            "each of the 2 rounds failed, the first one at per_block[0]/ttr_fail_1: " +
                                "a person releases a credit block",
                        )
                    ("returned" in result) shouldBe false
                    b.partial(run) shouldBe false
                    result.rounds().map { it.split(' ')[2] } shouldBe listOf("failed", "failed")
                }
            }
        }

        "a set without rows has no round, and the loop has succeeded" {
            val door = RoundsDoor { emptyList() }
            served(door) { b ->
                val run = b.ask("release_each")
                val result = b.rig.sealed(run)
                result.text("status") shouldBe "done"
                result.getValue("rounds") shouldBe array("[]")
                b.rig.journal(run) shouldContainExactly listOf("blocks finished ok - 1", "per_block finished ok - 1")
            }
        }

        "a round is partial when a decision in it, or in a workflow it runs, refused some of its candidates" {
            val door =
                RoundsDoor(
                    PartsDoor(
                        BLOCKS to listOf(listOf(1L, 3L, "active")),
                        LINES to listOf(listOf(1L, 5L, 1L), listOf(2L, 5L, 2L)),
                        LIMITS to listOf(listOf(1L, 6L, 9L)),
                    ),
                ) { listOf(listOf(1L, "stock"), listOf(2L, "stock")) }
            served(door) { b ->
                val run = b.ask("judge_each")
                val result = b.rig.sealed(run)
                withClue("$result") {
                    result.text("status") shouldBe "partial"
                    result.rounds() shouldContainExactly
                        listOf("per_block 0 partial -", "per_block 1 failed per_block[1]/verdict")
                    result.getValue("refused").jsonArray.map { it.jsonObject.text("step") } shouldContainExactly
                        listOf("per_block[0]/lines/seen/verdicts")
                    result.getValue("decisions").jsonArray.map { it.jsonObject.text("step") } shouldContainExactly
                        listOf("per_block[0]/verdict", "per_block[0]/lines/seen/verdicts")
                }
            }
        }

        "a loop in a loop: each round reads the rows of both, and a round is as good as the rounds in it" {
            val door = stockNoteNone()
            served(door) { b ->
                val run = b.ask("lines_of_each")
                val result = b.rig.sealed(run)
                withClue("$result\n${b.rig.journal(run).joinToString("\n")}") {
                    result.text("status") shouldBe "partial"
                    result.rounds() shouldContainExactly
                        listOf(
                            "for_each_1 0 partial -",
                            "for_each_1[0]/per_line 0 done -",
                            "for_each_1[0]/per_line 1 failed for_each_1[0]/per_line[1]/ttr_fail_1",
                            "for_each_1 1 failed for_each_1[1]/per_line",
                            "for_each_1[1]/per_line 0 failed for_each_1[1]/per_line[0]/ttr_fail_1",
                            "for_each_1 2 done -",
                        )
                    // The outer one's columns are those that the loop inside names too.
                    result.items()[0] shouldBe json("""{"block_id": 1, "block_type": "stock"}""")
                    result.items()[1] shouldBe json("""{"block_id": 11, "short_quantity": 1}""")
                }
                val said = "for_each_1[0]/per_line[0]/said"
                b.record(run, said).getValue("inputs") shouldBe json("""{"block": 11, "note": "stock"}""")
                b.record(run, "for_each_1[1]").text("error") shouldBe
                    "the only round failed, at for_each_1[1]/per_line[0]/ttr_fail_1: too many are missing"
            }
        }

        "a dry run whose rounds failed by the piece's own word is a golden case, with the answers of every round" {
            served(stockNoteNone()) { b ->
                val run = b.ask("lines_of_each", DRY)
                val result = b.rig.sealed(run)
                val case = b.case(run)
                withClue("$case") {
                    result.text("status") shouldBe "partial"
                    case.getValue("result").jsonObject.let {
                        it.getValue("rounds") shouldBe result.getValue("rounds")
                        it.rounds() shouldHaveSize 6
                    }
                    case.getValue("responses").jsonObject.let {
                        it.keys shouldBe
                            setOf("blocks", "for_each_1[0]/per_line[0]/said/block") +
                            (0..2).map { n -> "for_each_1[$n]/lines" }
                        it.getValue("for_each_1[1]/lines") shouldBe
                            json("""{"rows": [{"block_id": 21, "short_quantity": 20}]}""")
                    }
                }
            }
        }

        "a dry run with a round that failed by something else has no golden case, though the run came to its end" {
            val broken = { own: StagingStore ->
                object : StagingStore by own {
                    override fun get(path: String) =
                        own.get(path).also { if ("/for_each_1[1]/lines." in path) it[it.size / 2]++ }
                }
            }

            fun none(
                at: String,
                failed: String,
                maxRounds: Int = 1_000,
                storeOf: (StagingStore) -> StagingStore = { it },
            ) {
                WorkflowRig.reset()
                served(stockNoteNone(), storeOf, maxRounds) { b ->
                    val run = b.ask("lines_of_each", DRY)
                    val result = b.rig.sealed(run)
                    withClue("$result") {
                        result.text("status") shouldBe "partial"
                        shouldThrow<RequestRefused> { b.case(run) }.let {
                            it.code shouldBe RequestErrorCode.CASE_NOT_AVAILABLE
                            it.message shouldEndWith
                                "the round $at failed at $failed, and that is not what the piece decides"
                        }
                    }
                }
            }
            // The outer round failed because the only one in it did, and that one could not read its row.
            none("for_each_1[1]/per_line[0]", "for_each_1[1]/per_line[0]/if_1", storeOf = broken)
            // The bound of the service was met by the loop inside, which has no round.
            none("for_each_1[1]", "for_each_1[1]/per_line", maxRounds = 3)
        }

        "a decision in a round is explained by the round's path, by a key and of all candidates" {
            val door =
                RoundsDoor(
                    PartsDoor(
                        BLOCKS to listOf(listOf(1L, 3L, "active")),
                        LINES to listOf(listOf(1L, 5L, 1L), listOf(2L, 5L, 2L)),
                        LIMITS to listOf(listOf(1L, 6L, 9L)),
                    ),
                ) { listOf(listOf(1L, "stock")) }
            served(door) { b ->
                val run = b.ask("judge_each")
                val decisions =
                    b.rig
                        .sealed(run)
                        .getValue("decisions")
                        .jsonArray
                val why =
                    Decisions(door, 1_000, 1_000_000, Long.MAX_VALUE).let {
                        WhyNot(b.rig.db, b.bundles::bundle, it, Duration.ofSeconds(20), kept, KeptRows { null })
                    }
                val asked =
                    mapOf(
                        "per_block[0]/verdict" to """{"block_id": 1}""",
                        "per_block[0]/lines/seen/verdicts" to """{"line_id": 1}""",
                    )
                decisions.map { it.jsonObject.text("step") } shouldContainExactly asked.keys.toList()
                asked.forEach { (path, key) ->
                    val told = checkNotNull(why.of(run, path, key))
                    withClue("$told") {
                        told.text("step") shouldBe path
                        told.getValue("key") shouldBe json(key)
                        told.getValue("decisions").jsonArray shouldHaveSize 1
                    }
                }
            }
        }

        /** Blocks to decide about, and in each round, by its block, lines of all blocks: those of another round would tell. */
        fun linesOf(rounds: Map<Long, List<List<Any?>>>) =
            RoundsDoor(PartsDoor(AGREED to rounds.keys.map { listOf(it, false) })) { query ->
                if (query.label == "blocks") {
                    rounds.keys.map { listOf(it, "stock") }
                } else {
                    rounds.getValue(query.only() as Long)
                }
            }

        "a decision in a round is given the set of this round, and not the one of the round before" {
            val door =
                linesOf(
                    mapOf(
                        1L to listOf(listOf(1L, 3L), listOf(1L, 4L), listOf(2L, 30L)),
                        2L to listOf(listOf(2L, 5L), listOf(1L, 50L)),
                    ),
                )
            served(door) { b ->
                val run = b.ask("given_each")
                val result = b.rig.sealed(run)
                val told =
                    listOf(
                        "2 order lines are not in stock, 7 pieces short",
                        "1 order lines are not in stock, 5 pieces short",
                    )
                withClue("$result") {
                    result.text("status") shouldBe "done"
                    result.becauses() shouldContainExactly
                        listOf("per_block[0]/verdict: ${told[0]}", "per_block[1]/verdict: ${told[1]}")
                }
                val why =
                    Decisions(door, 1_000, 1_000_000, Long.MAX_VALUE).let {
                        WhyNot(b.rig.db, b.bundles::bundle, it, Duration.ofSeconds(20), kept, KeptRows { null })
                    }
                listOf(3, 2).forEachIndexed { round, rows ->
                    val path = "per_block[$round]/verdict"
                    b.record(run, path).getValue("given") shouldBe
                        array("""[{"part": "missing", "step": "per_block[$round]/lines", "rows": $rows}]""")
                    "${why.of(run, path, """{"block_id": ${round + 1}}""")}" shouldContain told[round]
                }
            }
        }

        "a round whose set has no row decides over none, and a golden case has each set under its own round" {
            served(linesOf(mapOf(1L to listOf(listOf(1L, 3L), listOf(2L, 30L)), 2L to emptyList()))) { b ->
                val run = b.ask("given_each", DRY)
                val result = b.rig.sealed(run)
                val case = b.case(run)
                withClue("$case") {
                    result.becauses() shouldContainExactly
                        listOf(
                            "per_block[0]/verdict: 1 order lines are not in stock, 3 pieces short",
                            "per_block[1]/verdict: every line is in stock",
                        )
                    b.record(run, "per_block[1]/verdict").getValue("given") shouldBe
                        array("""[{"part": "missing", "step": "per_block[1]/lines", "rows": 0}]""")
                    val responses = case.getValue("responses").jsonObject
                    responses
                        .getValue("per_block[0]/lines")
                        .jsonObject
                        .getValue("rows")
                        .jsonArray shouldHaveSize 2
                    responses.getValue("per_block[1]/lines") shouldBe json("""{"rows": []}""")
                    // What the recipe read itself, and not the set once more.
                    (1..2).map {
                        responses
                            .getValue("per_block[${it - 1}]/verdict")
                            .jsonObject
                            .getValue("reads")
                            .jsonObject.values
                            .single()
                    } shouldBe (1..2).map { array("""[{"block_id": $it, "substitute_agreed": false}]""") }
                }
            }
        }

        "the deadline, a cancel and a pause in a round end the run there, and no other round begins" {
            val ends =
                listOf<Pair<String, (BundleReplica, UUID) -> Any?>>(
                    "deadline" to { b, run -> b.rig.expire(run) },
                    "cancelled" to { b, run -> b.rig.cancel(run) },
                    "paused" to { b, _ -> b.rig.pause.set(true, "a test", "olga") },
                )
            for ((kind, end) in ends) {
                WorkflowRig.reset()
                lateinit var replica: BundleReplica
                val door =
                    RoundsDoor {
                        if (it.label == "blocks") {
                            listOf(listOf(1L, "stock"), listOf(2L, "stock"), listOf(3L, "stock"))
                        } else {
                            if (it.label.startsWith("per_block[1]")) end(replica, it.run)
                            listOf(listOf("stock", null))
                        }
                    }
                served(door) { b ->
                    replica = b
                    try {
                        val run = b.ask("release_each")
                        val result = b.rig.sealed(run)
                        withClue("$kind: $result\n${b.rig.journal(run).joinToString("\n")}") {
                            result.text("status") shouldBe "failed"
                            result.failure().second shouldBe kind
                            result.failure().first shouldStartWith "per_block[1]/"
                            result.rounds().map { it.substringBeforeLast(' ') } shouldContainExactly
                                listOf("per_block 0 done", "per_block 1 failed")
                            result.effects() shouldBe listOf("per_block[0]/freed" to "done_confirmed")
                        }
                        // The engine walks through what is left of the loop, and nothing is done there.
                        b.rig.engineIsEmpty()
                        b.paths(run).none { it.startsWith("per_block[2]") } shouldBe true
                        door.calls.sends shouldHaveSize 1
                    } finally {
                        b.rig.pause.set(false, null, "olga")
                    }
                }
            }
        }

        "a fail that a round ends with is not the run's, also when the run then runs out of its time" {
            lateinit var replica: BundleReplica
            val door =
                RoundsDoor {
                    if (it.label == "blocks") {
                        listOf(listOf(-1L, "stock"), listOf(2L, "stock"))
                    } else {
                        replica.rig.expire(it.run)
                        listOf(listOf("stock", null))
                    }
                }
            served(door) { b ->
                replica = b
                val run = b.ask("release_each")
                val result = b.rig.sealed(run)
                withClue("$result") {
                    result.failure().second shouldBe "deadline"
                    result.failure().third shouldBe "the run's deadline passed"
                    result.rounds().first() shouldBe "per_block 0 failed per_block[0]/checked/ttr_fail_1"
                }
            }
        }

        "a set with more rows than a run may have rounds fails the loop before the first of them" {
            val rows = listOf(listOf(1L, "stock"), listOf(2L, "stock"), listOf(3L, "stock"))
            val door = RoundsDoor { if (it.label == "blocks") rows else listOf(listOf("stock", null)) }
            served(door, maxRounds = 2) { b ->
                val run = b.ask("release_each")
                val result = b.rig.sealed(run)
                result.failure() shouldBe
                    Triple("per_block", "step", "blocks has 3 rows, and a run may have 2 rounds in its loops")
                result.getValue("rounds") shouldBe array("[]")
                door.queries.map { it.label } shouldBe listOf("blocks")
            }
            WorkflowRig.reset()
            served(door, maxRounds = 3) { it.rig.sealed(it.ask("release_each")).text("status") shouldBe "done" }
        }

        "the rounds of all the loops of a run count together, and a loop inside asks before its first round" {
            // Two outer rounds and two inside the first of them; the second would come to three more.
            val door =
                RoundsDoor {
                    when {
                        it.label == "blocks" -> listOf(listOf(1L, "stock"), listOf(2L, "note"))
                        it.label.endsWith("/lines") -> (1L..it.only() as Long + 1).map { n -> listOf(n, 1L) }
                        else -> listOf(listOf("said", null))
                    }
                }
            served(door, maxRounds = 6) { b ->
                val run = b.ask("lines_of_each")
                val result = b.rig.sealed(run)
                withClue("$result") {
                    result.text("status") shouldBe "partial"
                    result.rounds() shouldContainExactly
                        listOf(
                            "for_each_1 0 done -",
                            "for_each_1[0]/per_line 0 done -",
                            "for_each_1[0]/per_line 1 done -",
                            "for_each_1 1 failed for_each_1[1]/per_line",
                        )
                }
                b.record(run, "for_each_1[1]/per_line").text("error") shouldBe
                    "lines has 3 rows; with the 4 rounds that the run has had in its loops they are more than the 6 " +
                    "it may have"
            }
            WorkflowRig.reset()
            served(door, maxRounds = 7) { it.rig.sealed(it.ask("lines_of_each")).text("status") shouldBe "done" }
            // What the outer loop has still ahead is not counted, so there can be more. One without rows needs no round.
            WorkflowRig.reset()
            served(stockNoteNone(), maxRounds = 3) { b ->
                b.rig.sealed(b.ask("lines_of_each")).rounds() shouldContainExactly
                    listOf(
                        "for_each_1 0 partial -",
                        "for_each_1[0]/per_line 0 done -",
                        "for_each_1[0]/per_line 1 failed for_each_1[0]/per_line[1]/ttr_fail_1",
                        "for_each_1 1 failed for_each_1[1]/per_line",
                        "for_each_1 2 done -",
                    )
            }
        }

        "a loop that has begun is not asked for the bound again, and one that was refused has failed under any other" {
            fun ended(
                began: AtomicInteger,
                bound: (Boolean) -> Int,
                check: BundleReplica.(UUID, JsonObject, Int) -> Unit,
            ) {
                WorkflowRig.reset()
                val door =
                    RoundsDoor {
                        if (it.label.startsWith("per_block[1]/")) began.set(1)
                        if (it.label == "blocks") {
                            (1L..3L).map { n -> listOf(n, "stock") }
                        } else {
                            listOf(listOf("stock", null))
                        }
                    }
                served(door, bound = bound) { b ->
                    val run = b.ask("release_each")
                    val result = b.rig.sealed(run)
                    withClue("$result\n${b.rig.journal(run)}") { b.check(run, result, door.calls.sends.size) }
                }
            }
            // As when another replica with another setting takes the run over: in the second round, and before the loop's end.
            val second = AtomicInteger()
            for (lowered in listOf<(Boolean) -> Int>({ if (second.get() == 1) 2 else 3 }, { if (it) 2 else 3 })) {
                second.set(0)
                ended(second, lowered) { _, result, sends ->
                    result.rounds() shouldContainExactly (0..2).map { "per_block $it done -" }
                    result.text("status") to sends shouldBe ("done" to 3)
                }
            }
            ended(second, { if (it) 3 else 2 }) { run, result, sends ->
                result.failure() shouldBe
                    Triple(
                        "per_block",
                        "step",
                        "blocks has 3 rows, more than the rounds that the run had left when the loop was to begin",
                    )
                sends shouldBe 0
                // At its first try.
                rig.journal(run).single { it.startsWith("per_block ") } shouldEndWith " 1"
            }
        }

        "a loop whose rounds name nothing of their row says so in the result, and the record has the whole row" {
            val door = RoundsDoor { listOf(listOf(1L, "stock"), listOf(2L, null)) }
            served(door) { b ->
                val run = b.ask("nothing_each")
                val result = b.rig.sealed(run)
                result.text("status") shouldBe "done"
                result.items() shouldBe listOf(json("{}"), json("{}"))
                b.record(run, "per_block[1]").getValue("item") shouldBe json("""{"block_id": 2, "block_type": null}""")
            }
        }

        "a row that can no longer be read fails the step that names it, and the round's record says why" {
            val broken = { own: StagingStore ->
                object : StagingStore by own {
                    override fun get(path: String) = own.get(path).also { it[it.size / 2]++ }
                }
            }
            val door = RoundsDoor { if (it.label == "blocks") listOf(listOf(1L, "stock")) else error("not asked") }
            served(door, storeOf = broken) { b ->
                val run = b.ask("release_each")
                val result = b.rig.sealed(run)
                val why = "cannot be read: what is stored of the step blocks is broken"
                withClue("$result") {
                    result.failure().third shouldBe
                        "the only round failed, at per_block[0]/if_1: block.block_type $why"
                    result.items() shouldBe listOf(json("{}"))
                }
                b.record(run, "per_block[0]").getValue("unread") shouldBe
                    json("""{"block_id": "block.block_id $why", "block_type": "block.block_type $why"}""")
            }
        }

        "rounds without a step run in one job, which stays ours for longer than a lock lasts" {
            val door = RoundsDoor { (1L..1_000L).map { listOf(it, "stock") } }
            lateinit var replica: BundleReplica
            val left = CopyOnWriteArrayList<Double>()
            // Each reading of the row takes a while, so that all of them take longer than the lock.
            val slow = { own: StagingStore ->
                object : StagingStore by own {
                    override fun get(path: String): ByteArray {
                        left +=
                            replica.rig.rows(
                                "SELECT extract(epoch FROM lock_exp_time_ - now()) FROM engine.act_ru_job " +
                                    "WHERE lock_owner_ IS NOT NULL",
                            ) { it.getDouble(1) }
                        Thread.sleep(3)
                        return own.get(path)
                    }
                }
            }
            val short = { c: WorkflowConfig ->
                c.copy(lockTime = Duration.ofSeconds(2), lockRenew = Duration.ofMillis(500))
            }
            served(door, storeOf = slow, configured = short) { b ->
                replica = b
                val run = b.ask("nothing_each")
                val asked = System.nanoTime()
                val result = b.rig.sealed(run, Duration.ofMinutes(2))
                result.text("status") shouldBe "done"
                result.rounds() shouldHaveSize 1_000
                Duration.ofNanos(System.nanoTime() - asked) shouldBeGreaterThan Duration.ofSeconds(4)
                // It was never up. Another replica would have taken the job then, though nothing would be written twice.
                left.min() shouldBeGreaterThan 0.0
                b.rig.protocol(run).count { it.text("kind") == "round" } shouldBe 1_000
                b.rig.engineIsEmpty()
            }
        }

        "an expression over a set counts, compares and sums its rows, and also a set without any has its columns" {
            val cases =
                listOf(
                    Triple(
                        listOf(listOf(3L, 5L), listOf(4L, 2L)),
                        listOf(listOf<Any?>("stock", "hold")),
                        """{"how_many": 2, "largest": 5, "total": 7, "all_big": true, "asks": true,
                            "of_order": true, "both": 3}""",
                    ),
                    Triple(
                        emptyList(),
                        emptyList(),
                        """{"how_many": 0, "largest": null, "total": 0, "all_big": true, "asks": false,
                            "of_order": false, "both": 0}""",
                    ),
                )
            for ((lines, block, returned) in cases) {
                WorkflowRig.reset()
                val door = RoundsDoor { if (it.label == "lines") lines else block }
                served(door) { b ->
                    val run = b.ask("count_lines")
                    val result = b.rig.sealed(run)
                    withClue("$result") { result.getValue("returned") shouldBe json(returned) }
                    val inputs = b.record(run, "number").getValue("inputs").jsonObject
                    // The record says which rows were read, and has none of them.
                    inputs.keys shouldBe setOf("lines")
                    val set = inputs.getValue("lines").jsonObject
                    set.keys shouldBe setOf("ref", "rows")
                    set.text("rows") shouldBe "${lines.size}"
                    set.text("ref") shouldEndWith "/lines.1.arrow"
                }
            }
        }

        "a value that is missing in one row of a set makes its sum and its largest unknown" {
            val door =
                RoundsDoor {
                    if (it.label == "lines") {
                        listOf(listOf(3L, null), listOf(4L, 2L))
                    } else {
                        listOf(listOf("stock", null))
                    }
                }
            served(door) { b ->
                val sealed = b.rig.sealed(b.ask("count_lines"))
                val returned = sealed.getValue("returned").jsonObject
                withClue("$returned") {
                    returned.text("how_many") shouldBe "2"
                    returned.text("largest") shouldBe "null"
                    returned.text("total") shouldBe "null"
                }
            }
        }

        "a branch is taken by what a set has" {
            val door =
                RoundsDoor {
                    if (it.label == "lines") listOf(listOf(3L, 101L)) else listOf(listOf("stock", null))
                }
            served(door) { b ->
                b.rig.sealed(b.ask("count_lines")).failure() shouldBe
                    Triple("ttr_fail_1", "fail", "far too many are missing")
            }
        }

        "sets that hold more than one evaluation may fail the expression that reads them" {
            val rows = (1L..500L).map { listOf(it, 1000L + it) }
            val door = RoundsDoor { if (it.label == "lines") rows else listOf(listOf("stock", null)) }
            served(door, maxHeldBytes = 10_000) { b ->
                val failure = b.rig.sealed(b.ask("count_lines")).failure()
                failure.first shouldBe "number"
                failure.third shouldContain "more than one step may hold in memory"
            }
        }

        "a store that is away for a moment when a round begins costs the run nothing" {
            val reads = AtomicInteger()
            val away = { own: StagingStore ->
                object : StagingStore by own {
                    override fun get(path: String) =
                        if (reads.incrementAndGet() == 1) error("the store is away") else own.get(path)
                }
            }
            val door =
                RoundsDoor { if (it.label == "blocks") listOf(listOf(1L, "stock")) else listOf(listOf("stock", null)) }
            served(door, storeOf = away) { b ->
                val result = b.rig.sealed(b.ask("release_each"))
                result.text("status") shouldBe "done"
                result.items() shouldBe listOf(json("""{"block_id": 1, "block_type": "stock"}"""))
            }
        }
    })

private fun JsonObject.rounds(): List<String> =
    getValue("rounds").jsonArray.map { it.jsonObject }.map {
        val at = if ("failedAt" in it) it.text("failedAt") else "-"
        "${it.text("step")} ${it.text("round")} ${it.text("outcome")} $at"
    }

/** Of every decision its step, and why it was made. */
private fun JsonObject.becauses(): List<String> =
    getValue("decisions").jsonArray.map { it.jsonObject }.map { "${it.text("step")}: ${it.text("because")}" }

private fun JsonObject.items(): List<JsonElement> = getValue("rounds").jsonArray.map { it.jsonObject.getValue("item") }

/**
 * Every run that [block] starts is, as admission leaves it, one of a deployment that runs as its caller; but not that of a
 * check's case. No run may be under way when it begins or when it ends, for the trigger needs the table for itself.
 */
internal fun asCaller(block: () -> Unit) {
    // Taking the trigger off waits for whatever writes to the table: not for ever, when a case fails in the middle of runs.
    fun ledger(sql: String) =
        LedgerTestDb.ready().getDataSource().readCommitted {
            it.exec("SET LOCAL lock_timeout = '30s'")
            it.exec(sql)
        }
    ledger(
        "CREATE OR REPLACE FUNCTION automation.as_caller() RETURNS trigger LANGUAGE plpgsql AS " +
            "'BEGIN NEW.deployment := ''release_blocked_order''; NEW.mode := ''caller''; RETURN NEW; END'",
    )
    ledger(
        "CREATE OR REPLACE TRIGGER as_caller BEFORE INSERT ON automation.runs " +
            "FOR EACH ROW WHEN (NEW.kind <> 'check') EXECUTE FUNCTION automation.as_caller()",
    )
    // `use` and not `finally`: when both fail, the case's own failure is the one that is told.
    AutoCloseable { ledger("DROP FUNCTION automation.as_caller() CASCADE") }.use { block() }
}

/** With a bound of rounds that may be another one each time it is asked, and another one at the end of a loop. */
private class Bounded(
    private val most: (Int) -> Performers,
    private val bound: (closing: Boolean) -> Int,
) : Performers by most(1_000) {
    override fun within(bundle: Bundle): Performers =
        object : Performers by most(1_000).within(bundle) {
            override val maxRounds get() = bound(false)

            override fun of(kind: String) =
                most(if (kind == WorkflowStep.FOR_EACH) bound(true) else 1_000).within(bundle).of(kind)
        }
}

/** The one value that a query is asked with. */
private fun DoorQuery.only(): Any? = bindings.values.single().value

/** Everything a step can ask: rows by the step that asks, a recipe's parts, and a procedure that says 0. */
internal class RoundsDoor(
    private val parts: PartsDoor = PartsDoor(),
    private val rows: (DoorQuery) -> List<List<Any?>>,
) : Door {
    val queries = CopyOnWriteArrayList<DoorQuery>()
    val calls = StandInDoor("action_id").apply { script(Meets.Answer(CallOutcome.Returned(0, emptyMap()))) }

    /** The queries that the policy does not allow. */
    var refused: (DoorQuery) -> Boolean = { false }

    override suspend fun read(read: DoorRead) = parts.read(read)

    override suspend fun call(call: DoorCall) = calls.call(call)

    override suspend fun query(query: DoorQuery): QueryAnswer {
        queries += query
        if (refused(query)) {
            val code = buildJsonObject { put("code", "PERMISSION_DENIED") }
            throw AutomationException(ErrorCode.DOOR_REFUSED, "no", code)
        }
        val columns = COLUMNS.getValue(query.label.substringAfterLast('/'))
        return QueryAnswer(Table(columns, rows(query)), false, emptySet(), "hero_world")
    }

    private companion object {
        val ID = ManifestColumn("block_id", "int")
        val TYPE = ManifestColumn("block_type", "text")
        val COLUMNS =
            mapOf(
                "blocks" to listOf(ID, TYPE),
                "left" to listOf(ID, TYPE),
                "lines" to listOf(ID, ManifestColumn("short_quantity", "int")),
                "block" to listOf(TYPE, ManifestColumn("remark", "text")),
            )
    }
}

private const val DRY = """, "dryRun": true"""
private val BLOCKS = listOf("block_id", "order_number", "state")
private val AGREED = listOf("block_id", "substitute_agreed")
private val STOCK_BLOCKS = listOf("block_id", "order_number", "state", "substitute_agreed")
private val MISSING = listOf("block_id", "line_id", "short_quantity")
private val LINES = listOf("line_id", "quantity", "item")
private val LIMITS = listOf("line_id", "low", "high")

private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

private fun array(text: String) = Json.parseToJsonElement(text).jsonArray
