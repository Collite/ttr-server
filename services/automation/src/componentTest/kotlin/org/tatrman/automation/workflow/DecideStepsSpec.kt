// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.automation.api.RequestRefused
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.runner.ArrowTables
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.runner.Table
import org.tatrman.automation.staging.BoundedStagingStore
import org.tatrman.automation.staging.LocalStagingStore
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlin.io.path.readText
import kotlin.io.path.writeText
import org.tatrman.automation.staging.StagingStore

/** Compiled workflows that decide, from the request to the verdict rows, the protocol and the run's result. */
class DecideStepsSpec :
    StringSpec({
        lateinit var dir: Path
        lateinit var staging: LocalStagingStore
        beforeEach {
            WorkflowRig.reset()
            dir = WorkflowBundles.compiledNow()
            staging = LocalStagingStore(Files.createTempDirectory("decide-steps"))
        }
        afterEach { dir.toFile().deleteRecursively() }

        fun ledger(sql: String) = LedgerTestDb.ready().getDataSource().readCommitted { it.exec(sql) }

        fun performers(
            door: PartsDoor,
            store: StagingStore = staging,
        ): Performers {
            val decide = DecideStep(Decisions(door, 1_000, 1_000_000, Long.MAX_VALUE), store, Duration.ofSeconds(60))
            return ServicePerformers(QueryCall(door, setOf("hero/erp"), store, 100), CallDefaults(), decide)
        }

        fun failing(why: () -> Nothing): StagingStore =
            object : StagingStore by staging {
                override fun putIfAbsent(
                    path: String,
                    bytes: ByteArray,
                ): Boolean = why()
            }

        /** Every run is, as admission leaves it, one of a deployment that runs as its caller. */
        fun asCaller(block: () -> Unit) {
            ledger(
                "CREATE OR REPLACE FUNCTION automation.as_caller() RETURNS trigger LANGUAGE plpgsql AS " +
                    "'BEGIN NEW.deployment := ''release_blocked_order''; NEW.mode := ''caller''; RETURN NEW; END'",
            )
            ledger(
                "CREATE OR REPLACE TRIGGER as_caller BEFORE INSERT ON automation.runs " +
                    "FOR EACH ROW EXECUTE FUNCTION automation.as_caller()",
            )
            try {
                block()
            } finally {
                // After the engine is closed: a step in flight would wait for the table behind this, and this for the step.
                ledger("DROP FUNCTION automation.as_caller() CASCADE")
            }
        }

        fun served(
            door: PartsDoor,
            store: StagingStore = staging,
            block: (BundleReplica) -> Unit,
        ) = asCaller {
            BundleReplica("r0", { WorkflowBundles.checkout(dir) }, performers(door, store)).use {
                it.refresh()
                it.rig.engine.start()
                block(it)
            }
        }

        fun BundleReplica.ask(
            workflow: String,
            key: String,
            id: String = "one",
        ): UUID =
            rig.runs
                .request(WorkflowRig.CALLER, """{"workflow": "$workflow", "requestId": "$id", "key": $key}""")
                .id

        /** `step candidate ordinal route because values refused` per verdict row. */
        fun BundleReplica.verdicts(run: UUID): List<String> =
            rig.rows(
                "SELECT concat_ws(' | ', step_path, candidate, ordinal, coalesce(route, '-'), " +
                    "coalesce(because, '-'), \"values\", coalesce(refused::text, '-')) " +
                    "FROM automation.verdict_rows WHERE run_id = ? ORDER BY step_path, (candidate ->> (SELECT min(k) FROM jsonb_object_keys(candidate) k))::bigint, ordinal",
                run,
            ) { it.getString(1) }

        fun BundleReplica.protocol(
            run: UUID,
            section: String,
        ): List<JsonObject> =
            rig.rows(
                "SELECT payload::text FROM automation.run_protocol WHERE run = ? AND section = ? ORDER BY seq",
                run,
                section,
            ) {
                json(it.getString(1)).jsonObject
            }

        /** Neither the result nor a value that a later step can read; the ledger's own error may name it. */
        fun BundleReplica.saysNothingOfTheHost(
            run: UUID,
            result: JsonObject,
        ) {
            "$result" shouldNotContain HOST
            rig
                .rows(
                    "SELECT concat_ws(' ', output, effect_detail, verdicts) FROM automation.effects WHERE run_id = ?",
                    run,
                ) { it.getString(1) }
                .single() shouldNotContain HOST
        }

        fun BundleReplica.partial(run: UUID): Boolean =
            rig.rows("SELECT partial FROM automation.runs WHERE id = ?", run) { it.getBoolean(1) }.single()

        "a verdict is kept, named in the result, and read by the steps after it" {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active"), listOf(2L, 20L, "removed")))
            served(door) { b ->
                val run = b.ask("decide_state", """{"block": 2}""")
                val result = b.rig.sealed(run)
                withClue("$result") {
                    result.text("status") shouldBe "done"
                    result.getValue("returned") shouldBe
                        json("""{"route": "not_active", "because": "the block is already removed"}""")
                    result.getValue("decisions") shouldBe
                        json(
                            """[{"step": "verdict", "recipe": "still_blocked", "candidate": {"block_id": 2},
                                "route": "not_active", "because": "the block is already removed", "values": {}}]""",
                        )
                    result.getValue("refused") shouldBe json("[]")
                }
                b.partial(run) shouldBe false
                b.verdicts(run) shouldContainExactly
                    listOf("""verdict | {"block_id": 2} | 0 | not_active | the block is already removed | {} | -""")
                b.rig.journal(run).first() shouldBe "verdict finished ok - 1"
                val asked = door.asked.single()
                asked.run shouldBe run
                asked.identity.principal shouldBe WorkflowRig.CALLER.principal
                asked.identity.runAs shouldBe RunAsRef.Caller

                val step = b.protocol(run, "step").first()
                step.text("step") shouldBe "verdict"
                step.text("recipe") shouldBe "still_blocked"
                step
                    .getValue("inputs")
                    .jsonObject.values
                    .single()
                    .jsonObject
                    .getValue("rows") shouldBe
                    json("""[[2, 20, "removed"]]""")
                val started =
                    b.rig.rows(
                        "SELECT started_at FROM automation.runs WHERE id = ?",
                        run,
                    ) { it.getTimestamp(1).toInstant() }
                step.text("asOf") shouldBe started.single().toString()
            }
        }

        "a parameter, a shared context and a value of the verdict" {
            val door =
                PartsDoor(
                    PAYMENT_BLOCKS to listOf(listOf(1L, 10L, "active", 7L)),
                    INVOICES to listOf(listOf(1L, 7L, 100L, "90.00".toBigDecimal())),
                )
            served(door) { b ->
                val result = b.rig.sealed(b.ask("decide_payment", """{"block": 1}"""))
                withClue("$result") {
                    result.getValue("returned") shouldBe
                        json("""{"route": "keep", "because": "1 overdue invoices, 90.00 owed", "owed": 90.00}""")
                }
            }
        }

        "a candidate that is refused fails a step that is about it alone, and its reason is kept" {
            served(PartsDoor(LINES to listOf(listOf(1L, 5L, 1L)), LIMITS to emptyList())) { b ->
                val run = b.ask("decide_line", """{"line": 1}""")
                val result = b.rig.sealed(run)
                withClue("$result") {
                    result.text("status") shouldBe "failed"
                    result.getValue("failure") shouldBe
                        json(
                            """{"step": "verdict", "kind": "refused_candidate",
                                "message": "the recipe line_fits refused every candidate: missing_input (low, high)"}""",
                        )
                    result.getValue("refused") shouldBe
                        json(
                            """[{"step": "verdict", "candidate": {"line_id": 1}, "reason": "missing_input",
                                 "names": ["low", "high"]}]""",
                        )
                }
                b.partial(run) shouldBe false
                b.verdicts(run).single() shouldContain """| 0 | - | - |"""
                b.rig.journal(run) shouldContainExactly listOf("verdict failed failed - 1")
            }
        }

        "a key that names no candidate fails the step by its own kind, also a key without a value" {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            served(door) { b ->
                val why =
                    WhyNot(
                        b.rig.db,
                        b.bundles::bundle,
                        Decisions(door, 1_000, 1_000_000, Long.MAX_VALUE),
                        Duration.ofSeconds(20),
                        staging,
                        KeptRows { null },
                    )
                // Of a key without a value nothing was read, so there are no rows to explain it from.
                val told = mapOf("9" to "candidate_unknown", "null" to "inputs_not_kept")
                for ((id, key) in listOf("9" to "9", "none" to "null")) {
                    val run = b.ask("decide_state", """{"block": $key}""", id)
                    b.rig.sealed(run).getValue("failure") shouldBe
                        json(
                            """{"step": "verdict", "kind": "no_candidate",
                                "message": "the recipe still_blocked has no candidate with block_id = $key"}""",
                        )
                    b.verdicts(run).shouldBeEmpty()
                    shouldThrow<RequestRefused> { why.of(run, "verdict", """{"block_id": $key}""") }.code.code shouldBe
                        told.getValue(key)
                }
            }
        }

        "some candidates refused: the step succeeds, the set has the others, and the run is partial" {
            val door =
                PartsDoor(
                    LINES to listOf(listOf(1L, 5L, 1L), listOf(2L, 5L, 2L)),
                    LIMITS to listOf(listOf(1L, 6L, 9L)),
                )
            served(door) { b ->
                val run = b.ask("decide_lines", """{"order": 3}""")
                val result = b.rig.sealed(run)
                withClue("$result") {
                    result.text("status") shouldBe "partial"
                    result.getValue("returned") shouldBe json("""{"order": 3}""")
                    result.getValue("failure") shouldBe JsonNull
                    result.getValue("decisions").jsonArray.map { it.jsonObject.getValue("candidate") } shouldBe
                        listOf(json("""{"line_id": 1}"""))
                    result.getValue("refused").jsonArray.map { it.jsonObject.getValue("candidate") } shouldBe
                        listOf(json("""{"line_id": 2}"""))
                }
                b.partial(run) shouldBe true
                b.rig
                    .rows("SELECT status FROM automation.runs WHERE id = ?", run) { it.getString(1) }
                    .single() shouldBe "closed"
                b.verdicts(run).size shouldBe 2
                // The rows it was made from stand beside the set.
                val kept =
                    b
                        .protocol(run, "step")
                        .first()
                        .getValue("inputsRef")
                        .jsonObject
                kept.text("ref") shouldBe "runs/$run/steps/verdicts.1.inputs.jsonl"
                BatchInputs
                    .tables(staging.get(kept.text("ref")))
                    .values
                    .map { it.rows.size }
                    .sorted() shouldBe listOf(1, 2)
                val output =
                    b.rig
                        .rows("SELECT output::text FROM automation.effects WHERE run_id = ?", run) {
                            json(it.getString(1)).jsonObject
                        }.single()
                output.text("rows") shouldBe "1"
                val set = ArrowTables.decode(listOf(staging.get(output.text("ref"))))
                set.rows.single()[set.columns.indexOfFirst { it.name == "line_id" }] shouldBe 1L
            }
        }

        "every candidate refused fails the step; no candidate at all does not" {
            val lines = listOf(listOf(1L, 5L, 1L), listOf(2L, 5L, 2L))
            served(PartsDoor(LINES to lines, LIMITS to emptyList())) { b ->
                val result = b.rig.sealed(b.ask("decide_lines", """{"order": 3}"""))
                result.getValue("failure").jsonObject.text("kind") shouldBe "refused_candidate"
                result.getValue("refused").jsonArray.size shouldBe 2
            }
            WorkflowRig.reset()
            served(PartsDoor(LINES to emptyList(), LIMITS to emptyList())) { b ->
                b.rig.sealed(b.ask("decide_lines", """{"order": 3}""")).text("status") shouldBe "done"
            }
        }

        "a table in which every matching row counts has a verdict row for each" {
            served(PartsDoor(BLOCKS to listOf(listOf(1L, 95000L, "active"), listOf(2L, 0L, "removed")))) { b ->
                val run = b.ask("decide_notices", """{"block": 1}""")
                val result = b.rig.sealed(run)
                result.text("status") shouldBe "done"
                result.getValue("decisions").jsonArray.map { it.jsonObject.text("route") } shouldContainExactly
                    listOf("desk", "warehouse", "export")
                b.verdicts(run).map { it.split(" | ").slice(2..3) } shouldContainExactly
                    listOf(listOf("0", "desk"), listOf("1", "warehouse"), listOf("2", "export"))
                // No row matches: that is no refusal, and the run is whole.
                val none = b.ask("decide_notices", """{"block": 2}""", "none")
                b.rig.sealed(none).let { it.text("status") to it.getValue("decisions") } shouldBe ("done" to json("[]"))
                b.partial(none) shouldBe false
            }
        }

        "the verdict rows come with the end of their step or not at all, and replace what the step left before" {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            served(door) { b ->
                door.onRead = {
                    b.rig.execute(
                        "INSERT INTO automation.verdict_rows (run_id, step_path, candidate_hash, ordinal, candidate, " +
                            "\"values\") VALUES (?, 'verdict', 'old', 0, '{\"block_id\": 7}', '{}') ON CONFLICT DO NOTHING",
                        it.run,
                    )
                }
                // Raises once, at the first new verdict row; a sequence is not rolled back.
                b.rig.execute("CREATE SEQUENCE automation.lost")
                b.rig.execute(
                    // Only its own transaction sees the end of the step: rows of another one are refused.
                    "CREATE FUNCTION automation.lose() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN " +
                        "IF NOT EXISTS (SELECT 1 FROM automation.effects WHERE run_id = NEW.run_id " +
                        "AND step_path = NEW.step_path AND state <> ''started'') " +
                        "THEN RAISE EXCEPTION ''apart''; END IF; " +
                        "IF nextval(''automation.lost'') = 1 THEN RAISE EXCEPTION ''lost''; END IF; RETURN NEW; END'",
                )
                b.rig.execute(
                    "CREATE TRIGGER lose BEFORE INSERT ON automation.verdict_rows FOR EACH ROW " +
                        "WHEN (NEW.candidate_hash <> 'old') EXECUTE FUNCTION automation.lose()",
                )
                try {
                    val run = b.ask("decide_state", """{"block": 1}""")
                    await("the rows were lost") {
                        b.rig
                            .rows("SELECT last_value FROM automation.lost WHERE is_called") { it.getInt(1) }
                            .firstOrNull()
                    }
                    await("the engine takes the step up again") {
                        b.rig.execute(
                            "UPDATE engine.act_ru_job SET duedate_ = NULL, lock_exp_time_ = NULL, lock_owner_ = NULL " +
                                "WHERE type_ <> 'timer' AND retries_ > 0",
                        )
                        b.rig.result(run)
                    }.text("status") shouldBe "done"
                    door.asked.size shouldBe 2
                    door.asked
                        .map { it.bindings }
                        .distinct()
                        .size shouldBe 1
                    b.rig.journal(run).first() shouldBe "verdict finished ok - 2"
                    b.verdicts(run) shouldContainExactly
                        listOf("""verdict | {"block_id": 1} | 0 | active | the block is active | {} | -""")
                    // Both evaluations are at the run's start.
                    b.protocol(run, "step").count { it.text("step") == "verdict" } shouldBe 1
                } finally {
                    b.rig.execute("DROP FUNCTION automation.lose() CASCADE")
                    b.rig.execute("DROP SEQUENCE automation.lost")
                }
            }
        }

        /**
         * The first instance reads `first` and is held there; the second reads `second` and ends the step. Then the first
         * goes on, tries to end the step too, and is closed; only after that [check] looks. The steps behind the decision
         * wait until then, so where there is one the run is not sealed yet.
         */
        fun overtaken(
            workflow: String,
            key: String,
            first: PartsDoor,
            second: PartsDoor,
            /** The step that the first instance is held in. */
            step: String = "",
            check: (BundleReplica, UUID, proceed: () -> Unit) -> Unit,
        ) = asCaller {
            val reading = CountDownLatch(1)
            val go = CountDownLatch(1)
            val behind = CountDownLatch(1)

            fun Performers.withLet(before: () -> Unit): Performers =
                object : Performers by this {
                    override fun within(bundle: Bundle) = this@withLet.within(bundle).withLet(before)

                    override fun of(kind: String): Performer {
                        val performer = this@withLet.of(kind)
                        if (kind != WorkflowStep.LET) return performer
                        return Performer { piece, step, call ->
                            before()
                            performer.perform(piece, step, call)
                        }
                    }
                }
            val there = performers(second).withLet { behind.await(60, TimeUnit.SECONDS) }
            BundleReplica("r1", performers = there).use { b ->
                first.onRead = {
                    reading.countDown()
                    // What a long pause, or a cut to the database, does to an instance that lives.
                    b.rig.execute(
                        "UPDATE engine.act_ru_job SET lock_owner_ = NULL, lock_exp_time_ = NULL WHERE type_ <> 'timer'",
                    )
                    go.await(60, TimeUnit.SECONDS)
                }
                val here = performers(first).withLet { error("this instance ends no step") }
                lateinit var run: UUID
                try {
                    BundleReplica("r0", { WorkflowBundles.checkout(dir) }, here).use { a ->
                        a.refresh()
                        a.rig.engine.start()
                        run = a.ask(workflow, key)
                        reading.await(20, TimeUnit.SECONDS) shouldBe true
                        b.bundles.follow()
                        b.rig.engine.start()
                        await("the other instance ends the step", Duration.ofSeconds(40)) {
                            b.rig.journal(run).firstOrNull { it.startsWith(step) && " finished ok" in it }
                        }
                        go.countDown()
                    }
                    check(b, run) { behind.countDown() }
                } finally {
                    go.countDown()
                    behind.countDown()
                }
            }
        }

        "a decision interrupted on one instance is made again on the other, with one row for each candidate" {
            val blocks = STOCK_BLOCKS to listOf(listOf(1L, 10L, "active", null), listOf(2L, 20L, "active", true))
            overtaken(
                "decide_blocks",
                """{"order": 10}""",
                PartsDoor(blocks, MISSING to emptyList()),
                PartsDoor(blocks, MISSING to listOf(listOf(2L, 7L, 3L))),
            ) { b, run, _ ->
                b.rig.sealed(run).text("status") shouldBe "done"
                b.steps(run).single().split(' ')[1] shouldBe "r1"
                b.verdicts(run).map { it.split(" | ").subList(1, 5) } shouldContainExactly
                    listOf(
                        listOf("""{"block_id": 1}""", "0", "release", "every line is in stock"),
                        listOf("""{"block_id": 2}""", "0", "release", "the customer agreed to a substitute"),
                    )
                b.protocol(run, "step").count { it.text("step") == "verdicts" } shouldBe 1
            }
        }

        /** A door that a call gets [rows] from, and a decision the blocks 1 and 2. */
        fun giving(vararg rows: List<Any?>) =
            PartsDoor(AGREED to listOf(listOf(1L, false), listOf(2L, null))).also { door ->
                door.answers = { Table(SHORT, rows.toList()) }
            }

        "the set of one step is what the next one decides over, with several rows for one candidate and with none" {
            val door = giving(listOf(1L, 3L), listOf(1L, 4L))
            var queries = 0
            val rows = checkNotNull(door.answers)
            door.answers = { rows(it).also { queries++ } }
            served(door) { b ->
                val run = b.ask("decide_given", """{"order": 10}""")
                val result = b.rig.sealed(run)
                withClue("$result") {
                    result.text("status") shouldBe "done"
                    result.getValue("returned") shouldBe json("""{"order": 10}""")
                }
                b.verdicts(run).map { it.split(" | ").subList(1, 5) } shouldContainExactly
                    listOf(
                        listOf(
                            """{"block_id": 1}""",
                            "0",
                            "hand_over",
                            "2 order lines are not in stock, 7 pieces short",
                        ),
                        listOf("""{"block_id": 2}""", "0", "release", "every line is in stock"),
                    )
                // The set is read where it is staged, and never asked for again.
                queries to door.asked.size shouldBe (1 to 1)
                val record = b.protocol(run, "step").single { it.text("step") == "verdicts" }
                record.getValue("given") shouldBe json("""[{"part": "missing", "step": "lines", "rows": 2}]""")
                BatchInputs
                    .tables(staging.get(record.getValue("inputsRef").jsonObject.text("ref")))
                    .getValue("missing")
                    .rows shouldBe listOf(listOf(1L, 3L), listOf(1L, 4L))
            }
            WorkflowRig.reset()
            served(giving()) { b ->
                val run = b.ask("decide_given", """{"order": 10}""")
                b.rig.sealed(run).text("status") shouldBe "done"
                b.verdicts(run).map { it.split(" | ")[4] }.distinct() shouldBe listOf("every line is in stock")
            }
        }

        /** The step that decides over a set asks for one candidate, whose number is the request's. */
        fun byKey() =
            dir.resolve(WorkflowBundles.manifest("decide_given")).let {
                val key = "\"key\": {\"block_id\": \"request.order\"}"
                val keyed = it.readText().replace(Regex("\"key\": *\\{ *}"), key)
                check(key in keyed) { "the step has no empty key" }
                it.writeText(keyed)
            }

        fun BundleReplica.why() =
            WhyNot(
                rig.db,
                bundles::bundle,
                Decisions(PartsDoor(), 1_000, 1_000_000, Long.MAX_VALUE),
                Duration.ofSeconds(20),
                staging,
                KeptRows { null },
            )

        fun BundleReplica.release(run: UUID) {
            rig.execute("UPDATE automation.runs SET staging_released_at = clock_timestamp() WHERE id = ?", run)
            staging.deleteRun(run)
        }

        "a decision by a key over a set is explained when nothing is staged any more" {
            byKey()
            served(giving(listOf(1L, 3L), listOf(2L, 4L))) { b ->
                val run = b.ask("decide_given", """{"order": 1}""")
                b.rig.sealed(run).text("status") shouldBe "done"
                b.verdicts(run).single() shouldContain "1 order lines are not in stock, 3 pieces short"
                b.release(run)
                val told = checkNotNull(b.why().of(run, "verdicts", """{"block_id": 1}"""))
                "$told" shouldContain "1 order lines are not in stock, 3 pieces short"
            }
        }

        "without a key the rows of a decision are staged, and are gone with the staging" {
            served(giving(listOf(1L, 3L))) { b ->
                val run = b.ask("decide_given", """{"order": 10}""")
                b.rig.sealed(run).text("status") shouldBe "done"
                "${b.why().of(run, "verdicts", """{"block_id": 1}""")}" shouldContain "3 pieces short"
                b.release(run)
                shouldThrow<AutomationException> { b.why().of(run, "verdicts", """{"block_id": 1}""") }.code shouldBe
                    ErrorCode.STAGING_RELEASED
            }
        }

        "a set that is gone or broken fails the step that decides over it, before it reads anything" {
            val broken =
                object : StagingStore by staging {
                    override fun get(path: String): ByteArray = staging.get(path).copyOf(40)
                }
            val gone =
                object : StagingStore by staging {
                    override fun get(path: String): ByteArray = throw NoSuchFileException(path)
                }
            for ((store, why) in listOf(
                broken to "what is stored of the step lines is broken",
                gone to "the rows of the step lines are no longer kept",
            )) {
                WorkflowRig.reset()
                val door = giving(listOf(1L, 3L))
                served(door, store) { b ->
                    b.rig.sealed(b.ask("decide_given", """{"order": 10}""")).getValue("failure") shouldBe
                        json(
                            """{"step": "verdicts", "kind": "step", "message": "the set lines cannot be read: $why"}""",
                        )
                    door.asked.shouldBeEmpty()
                }
            }
        }

        "a step that has answered no set gives none, and that is no empty one" {
            val door = giving(listOf(1L, 3L))
            served(door) { b ->
                b.rig.execute(
                    "CREATE FUNCTION automation.lose() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN " +
                        "NEW.output := NULL; RETURN NEW; END'",
                )
                b.rig.execute(
                    "CREATE TRIGGER lose BEFORE UPDATE ON automation.effects FOR EACH ROW " +
                        "WHEN (NEW.step_path = 'lines') EXECUTE FUNCTION automation.lose()",
                )
                try {
                    b.rig
                        .sealed(b.ask("decide_given", """{"order": 10}"""))
                        .getValue("failure")
                        .jsonObject
                        .text("message") shouldBe "the set lines cannot be read: the step lines has answered none"
                    door.asked.shouldBeEmpty()
                } finally {
                    b.rig.execute("DROP FUNCTION automation.lose() CASCADE")
                }
            }
        }

        "a decision over a set that is interrupted on one instance is made on the other over the same set" {
            val first = giving(listOf(1L, 3L), listOf(1L, 4L))
            val second = giving().also { it.answers = { error("the set is there already") } }
            overtaken("decide_given", """{"order": 10}""", first, second, step = "verdicts") { b, run, _ ->
                b.rig.sealed(run).text("status") shouldBe "done"
                b.steps(run).last().split(' ')[1] shouldBe "r1"
                b.verdicts(run).size shouldBe 2
                b.verdicts(run).first() shouldContain "2 order lines are not in stock, 7 pieces short"
                b.protocol(run, "step").count { it.text("step") == "verdicts" } shouldBe 1
            }
        }

        "an evaluation that another instance has overtaken changes nothing, also while the run goes on" {
            overtaken(
                "decide_state",
                """{"block": 1}""",
                PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "removed"))),
                PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active"))),
            ) { b, run, proceed ->
                b.rig.result(run) shouldBe null
                b.steps(run).first().split(' ')[1] shouldBe "r1"
                b.verdicts(run) shouldContainExactly
                    listOf("""verdict | {"block_id": 1} | 0 | active | the block is active | {} | -""")
                b.protocol(run, "step").count { it.text("step") == "verdict" } shouldBe 1
                proceed()
                await("the engine goes on with the steps behind it", Duration.ofSeconds(40)) {
                    b.rig.execute(
                        "UPDATE engine.act_ru_job SET duedate_ = NULL, lock_exp_time_ = NULL, lock_owner_ = NULL " +
                            "WHERE type_ <> 'timer' AND retries_ > 0 AND lock_owner_ IS DISTINCT FROM 'r1'",
                    )
                    b.rig.result(run)
                }.getValue("returned") shouldBe json("""{"route": "active", "because": "the block is active"}""")
            }
        }

        "an answer that comes after the run was sealed leaves no verdict" {
            val door = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            val asked = CountDownLatch(1)
            val go = CountDownLatch(1)
            val answered = CountDownLatch(1)
            door.onRead = {
                asked.countDown()
                go.await(30, TimeUnit.SECONDS)
                answered.countDown()
            }
            lateinit var sealed: JsonObject
            served(door) { b ->
                val run = b.ask("decide_state", """{"block": 1}""")
                asked.await(30, TimeUnit.SECONDS) shouldBe true
                b.rig.due(run)
                sealed = b.rig.sealed(run)
                go.countDown()
                answered.await(30, TimeUnit.SECONDS) shouldBe true
            }
            // The engine is closed, so the step has ended with its late answer.
            sealed.getValue("failure").jsonObject.text("kind") shouldBe "deadline"
            sealed.getValue("decisions") shouldBe json("[]")

            fun count(sql: String) =
                LedgerTestDb.ready().getDataSource().readCommitted { c -> c.query(sql) { it.getInt(1) }.single() }
            count("SELECT count(*) FROM automation.verdict_rows") shouldBe 0
            count("SELECT count(*) FROM automation.effects WHERE verdicts IS NOT NULL OR state = 'finished'") shouldBe 0
        }

        "a refused read is told by its code: what the door said is in the protocol, and in nothing a caller reads" {
            val door = PartsDoor(BLOCKS to emptyList())
            for ((code, message) in listOf(
                "PERMISSION_DENIED" to "PERMISSION_DENIED: the policy does not allow it",
                "a code of $HOST" to "step-broken: an unexpected error ended the step",
            )) {
                WorkflowRig.reset()
                door.onRead = {
                    throw AutomationException(
                        ErrorCode.DOOR_REFUSED,
                        "no rights on $HOST",
                        buildJsonObject { put("code", code) },
                    )
                }
                served(door) { b ->
                    val run = b.ask("decide_state", """{"block": 1}""")
                    val result = b.rig.sealed(run)
                    result.getValue("failure") shouldBe
                        json("""{"step": "verdict", "kind": "step", "message": "$message"}""")
                    b.saysNothingOfTheHost(run, result)
                    b.protocol(run, "step").single().text("cause") shouldBe "no rights on $HOST"
                }
            }
        }

        "a staging store that refuses the verdicts is told by its code, and a set that is too large by its size" {
            val lines = PartsDoor(LINES to listOf(listOf(1L, 5L, 1L)), LIMITS to listOf(listOf(1L, 6L, 9L)))
            val full = failing { throw IOException("$HOST is full") }
            served(lines, BoundedStagingStore(full, 1_000_000)) { b ->
                val run = b.ask("decide_lines", """{"order": 3}""")
                val result = b.rig.sealed(run)
                result.getValue("failure") shouldBe
                    json(
                        """{"step": "verdicts", "kind": "step",
                            "message": "staging-failed: the answer could not be kept in the staging store"}""",
                    )
                b.saysNothingOfTheHost(run, result)
                b.protocol(run, "step").single().text("error") shouldContain HOST
                b.verdicts(run).shouldBeEmpty()
            }
            WorkflowRig.reset()
            served(lines, BoundedStagingStore(full, 10)) { b ->
                b.rig
                    .sealed(b.ask("decide_lines", """{"order": 3}"""))
                    .getValue("failure")
                    .jsonObject
                    .text("message") shouldEndWith "bytes, and at most 10 are allowed"
            }
        }

        "a store that takes the set and not the rows it was made from loses the rows, and not the step" {
            val lines = PartsDoor(LINES to listOf(listOf(1L, 5L, 1L)), LIMITS to listOf(listOf(1L, 6L, 9L)))
            val halfFull =
                object : StagingStore by staging {
                    override fun putIfAbsent(
                        path: String,
                        bytes: ByteArray,
                    ): Boolean =
                        if ("inputs" in path) throw IOException("$HOST is full") else staging.putIfAbsent(path, bytes)
                }
            served(lines, BoundedStagingStore(halfFull, 1_000_000)) { b ->
                val run = b.ask("decide_lines", """{"order": 3}""")
                b.rig.sealed(run).text("status") shouldBe "done"
                b.rig.journal(run).first() shouldBe "verdicts finished ok - 1"
                val said = b.protocol(run, "step").first().getValue("inputsRef")
                said shouldBe json("""{"notKept": true, "why": "the staging store did not take them"}""")
            }
        }

        "a staging store that does not answer until the deadline is named by its code" {
            val lines = PartsDoor(LINES to listOf(listOf(1L, 5L, 1L)), LIMITS to listOf(listOf(1L, 6L, 9L)))
            served(lines, failing { error("$HOST is away") }) { b ->
                val run = b.ask("decide_lines", """{"order": 3}""")
                await("the store has failed") {
                    b.rig
                        .rows("SELECT failure_code FROM automation.effects WHERE error IS NOT NULL") { it.getString(1) }
                        .firstOrNull()
                } shouldBe "staging-failed"
                b.rig.due(run)
                val result = b.rig.sealed(run)
                result.getValue("failure").jsonObject.text("message") shouldBe
                    "the run's deadline passed; step verdicts kept failing: staging-failed"
                b.saysNothingOfTheHost(run, result)
                b.verdicts(run).shouldBeEmpty()
            }
        }
    })

private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

/** Stands for what the installation has set up, and no caller may read. */
private const val HOST = "db1.internal"

private val BLOCKS = listOf("block_id", "order_number", "state")
private val PAYMENT_BLOCKS = listOf("block_id", "order_number", "state", "customer")
private val INVOICES = listOf("block_id", "customer", "invoice_id", "open_amount")
private val LINES = listOf("line_id", "quantity", "item")
private val LIMITS = listOf("line_id", "low", "high")
private val STOCK_BLOCKS = listOf("block_id", "order_number", "state", "substitute_agreed")
private val AGREED = listOf("block_id", "substitute_agreed")
private val SHORT = listOf(ManifestColumn("block_id", "int"), ManifestColumn("short_quantity", "int"))
private val MISSING = listOf("block_id", "line_id", "short_quantity")
