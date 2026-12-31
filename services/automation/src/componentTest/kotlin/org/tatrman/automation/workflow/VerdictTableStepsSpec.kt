// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.bundle.Fingerprints
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.journal.VerdictTable
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.automation.workflow.VerdictRuns.Answer
import org.tatrman.automation.writer.Ddl
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.RowWriteOp
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Compiled workflows that decide, with their verdicts in the model's own table: from the request to its rows. */
class VerdictTableStepsSpec :
    StringSpec({
        lateinit var dir: Path
        val ds = LedgerTestDb.ready().getDataSource()

        fun sql(text: String) = ds.readCommitted { it.exec(text) }
        beforeEach {
            WorkflowRig.reset()
            sql("DROP SCHEMA IF EXISTS ${VerdictRuns.SCHEMA} CASCADE")
            dir = WorkflowBundles.compiledNow()
        }
        afterEach { dir.toFile().deleteRecursively() }
        afterSpec { sql("DROP SCHEMA IF EXISTS ${VerdictRuns.SCHEMA} CASCADE") }

        fun served(
            parts: PartsDoor,
            routes: Set<String> = VerdictRuns.ROUTES,
            longest: Duration = Duration.ofSeconds(60),
            /** As it ships; with 0 every decision that has rows is a large one. */
            smallBytes: Long = WorkflowConfig("r0").smallBytes,
            block: (BundleReplica, VerdictRuns) -> Unit,
        ) {
            sql(
                "CREATE OR REPLACE FUNCTION automation.as_caller() RETURNS trigger LANGUAGE plpgsql AS " +
                    "'BEGIN NEW.deployment := ''release_blocked_order''; NEW.mode := ''caller''; RETURN NEW; END'",
            )
            sql(
                "CREATE OR REPLACE TRIGGER as_caller BEFORE INSERT ON automation.runs " +
                    "FOR EACH ROW EXECUTE FUNCTION automation.as_caller()",
            )
            lateinit var replica: BundleReplica
            val door = VerdictRuns(parts) { checkNotNull(replica.bundles.served) }
            val staging = LocalStagingStore(Files.createTempDirectory("verdict-table"))
            val table = VerdictTable(door, ds, routes, CEILING)
            val decide = DecideStep(Decisions(door, CEILING, 4_000_000, Long.MAX_VALUE), staging, longest, table)
            val performers = ServicePerformers(QueryCall(door, emptySet(), staging, 100), CallDefaults(), decide)
            try {
                BundleReplica("r0", { WorkflowBundles.checkout(dir) }, performers, smallBytes = smallBytes).use {
                    replica = it
                    Ddl(ds, { listOf(VerdictRuns.SCHEMA) }).refresh(it.refresh())
                    it.rig.engine.start()
                    block(it, door)
                }
            } finally {
                sql("DROP FUNCTION automation.as_caller() CASCADE")
            }
        }

        fun BundleReplica.ask(
            workflow: String,
            key: String,
            id: String = "one",
            dry: Boolean = false,
        ): UUID =
            rig.runs
                .request(
                    WorkflowRig.CALLER,
                    """{"workflow": "$workflow", "requestId": "$id", "key": $key${if (dry) """, "dryRun": true""" else ""}}""",
                ).id

        /** `step key ordinal route refused` per row of the verdict table of [recipe]. */
        fun rows(
            run: UUID,
            recipe: String,
            key: String = "block_id",
        ): List<String> =
            ds.readCommitted { c ->
                c.query(
                    "SELECT concat_ws(' ', step, \"$key\", ordinal, coalesce(route, '-'), coalesce(refused, '-')) " +
                        "FROM ${VerdictRuns.SCHEMA}.${recipe}_verdict WHERE run = ? ORDER BY step, \"$key\", ordinal",
                    run.toString(),
                ) { it.getString(1) }
            }

        fun BundleReplica.table(run: UUID): JsonObject =
            rig
                .protocol(run)
                .first { "verdictTable" in it }
                .getValue("verdictTable")
                .jsonObject

        /** `step candidate ordinal route because refused` per decision of [run] as an operator reads it. */
        fun BundleReplica.decisions(run: UUID): List<String> =
            rig.rows(
                "SELECT concat_ws(' | ', step_path, candidate, ordinal, coalesce(route, '-'), " +
                    "coalesce(because, '-'), coalesce(refused_reason, '-')) " +
                    "FROM automation.ops_decisions WHERE run_id = ? " +
                    "ORDER BY step_path, candidate, ordinal",
                run.toString(),
            ) { it.getString(1) }

        /** How many rows of the ledger have values. */
        fun BundleReplica.withValues(): Int =
            rig
                .rows("SELECT count(\"values\") FROM automation.verdict_rows") { it.getInt(1) }
                .single()

        /** The first end of the step `verdict`, or `verdicts`, is lost: its process enters the step again. */
        fun losingTheEnd(block: () -> Unit) {
            sql("CREATE SEQUENCE automation.lost")
            sql(
                "CREATE FUNCTION automation.lose() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN " +
                    "IF nextval(''automation.lost'') = 1 THEN RAISE EXCEPTION ''lost''; END IF; RETURN NEW; END'",
            )
            sql(
                "CREATE TRIGGER lose BEFORE UPDATE ON automation.effects FOR EACH ROW " +
                    "WHEN (NEW.state = 'finished' AND NEW.step_path LIKE 'verdict%') EXECUTE FUNCTION automation.lose()",
            )
            try {
                block()
            } finally {
                sql("DROP FUNCTION automation.lose() CASCADE")
                sql("DROP SEQUENCE automation.lost")
            }
        }

        /** The run's result, with every wait of the engine's between two tries cut short. */
        fun BundleReplica.ended(
            run: UUID,
            within: Duration = Duration.ofSeconds(40),
        ): JsonObject =
            await("run $run is sealed", within) {
                rig.execute(
                    "UPDATE engine.act_ru_job SET duedate_ = NULL WHERE type_ <> 'timer' AND retries_ > 0 " +
                        "AND lock_owner_ IS NULL AND duedate_ > clock_timestamp()",
                )
                rig.result(run)
            }

        "a decision with a key leaves one row, with all its columns, and one in the ledger without the values" {
            val parts =
                PartsDoor(
                    PAYMENT_BLOCKS to listOf(listOf(1L, 10L, "active", 7L)),
                    INVOICES to listOf(listOf(1L, 7L, 100L, "90.10".toBigDecimal())),
                )
            served(parts) { b, door ->
                val run = b.ask("decide_payment", """{"block": 1}""")
                val result = b.ended(run)
                withClue("$result") { result.text("status") shouldBe "done" }
                rows(run, "release_payment_block") shouldContainExactly listOf("verdict 1 0 keep -")
                val row =
                    b.rig
                        .rows(
                            "SELECT v.verdict_reason, v.amount_owed::text, v.run_as, v.parameters_fp, " +
                                "v.as_of = r.started_at AT TIME ZONE 'UTC', " +
                                "abs(extract(epoch FROM v.written_at - clock_timestamp() AT TIME ZONE 'UTC')) < 60 " +
                                "FROM ${VerdictRuns.SCHEMA}.release_payment_block_verdict v " +
                                "JOIN automation.runs r ON r.id::text = v.run",
                        ) { rs -> (1..6).map { rs.getObject(it) } }
                        .single()
                row[0] shouldBe "1 overdue invoices, 90.10 owed"
                "${row[1]}".toBigDecimal().compareTo("90.10".toBigDecimal()) shouldBe 0
                row[2] shouldBe WorkflowRig.CALLER.principal
                row[3] shouldBe
                    b.bundles.served!!
                        .pieces
                        .getValue("release_payment_block")
                        .manifest.fingerprints.values
                withClue("as_of is the run's start, in UTC") { row[4] shouldBe true }
                withClue("written_at is now, in UTC") { row[5] shouldBe true }
                b.table(run).text("outcome") shouldBe "written"
                b.decisions(run) shouldContainExactly
                    listOf("""verdict | {"block_id": 1} | 0 | keep | 1 overdue invoices, 90.10 owed | -""")
                b.withValues() shouldBe 0
                door.requests.size shouldBe 1
            }
        }

        "every candidate has its row, a refused one too, and every matching row of a candidate" {
            val parts =
                PartsDoor(
                    LINES to listOf(listOf(1L, 5L, 1L), listOf(2L, 5L, 2L)),
                    LIMITS to listOf(listOf(1L, 6L, 9L)),
                    BLOCKS to listOf(listOf(1L, 95000L, "active")),
                )
            served(parts) { b, _ ->
                val run = b.ask("decide_lines", """{"order": 3}""")
                b.ended(run).text("status") shouldBe "partial"
                rows(run, "line_fits", "line_id").let {
                    it.size shouldBe 2
                    it.first() shouldContain "verdicts 1 0 "
                    it.last() shouldContain "verdicts 2 0 - {\"reason\":\"missing_input\""
                }
                b.decisions(run).let {
                    it.size shouldBe 2
                    it.first() shouldContain """verdicts | {"line_id": 1} | 0 | """
                    it.last() shouldBe """verdicts | {"line_id": 2} | 0 | - | - | missing_input"""
                }
                val notices = b.ask("decide_notices", """{"block": 1}""", "notices")
                b.ended(notices).text("status") shouldBe "done"
                rows(notices, "notify_block") shouldContainExactly
                    listOf("notices 1 0 desk -", "notices 1 1 warehouse -", "notices 1 2 export -")
                b.decisions(notices).map { it.split(" | ").subList(2, 4) } shouldContainExactly
                    listOf(listOf("0", "desk"), listOf("1", "warehouse"), listOf("2", "export"))
            }
        }

        "a step that is entered again and finds fewer candidates leaves exactly its own rows" {
            val all = listOf(listOf(1L, 10L, "active", null), listOf(2L, 20L, "active", true))
            val first = PartsDoor(STOCK_BLOCKS to all, MISSING to emptyList())
            val second = PartsDoor(STOCK_BLOCKS to all.take(1), MISSING to emptyList())
            losingTheEnd {
                served(first) { b, door ->
                    // The first request to the table is the end of the first evaluation.
                    door.onWrite = { door.parts = second }
                    val run = b.ask("decide_blocks", """{"order": 10}""")
                    b.ended(run).text("status") shouldBe "done"
                    b.rig.journal(run).first() shouldBe "verdicts finished ok - 2"
                    door.requests.size shouldBe 2
                    rows(run, "release_stock_block") shouldContainExactly listOf("verdicts 1 0 release -")
                    b.decisions(run).single() shouldContain """verdicts | {"block_id": 1} | 0 | release | """
                }
            }
        }

        "two steps that ask one recipe keep their rows apart" {
            served(PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active"), listOf(2L, 20L, "removed")))) { b, _ ->
                val run = b.ask("decide_twice", """{"block": 1}""")
                val result = b.ended(run)
                withClue("$result") { result.text("status") shouldBe "done" }
                rows(run, "still_blocked") shouldContainExactly
                    listOf("again 1 0 active -", "verdict 1 0 active -")
            }
        }

        "after a lost answer or a refusal there is one row for each candidate, committed or not" {
            val outcomes =
                mapOf(
                    Answer.LOST_AFTER_COMMIT to "no_answer",
                    Answer.QUERY_LOST_AFTER_COMMIT to "no_answer",
                    Answer.LOST_BEFORE to "no_answer",
                    Answer.UNAVAILABLE to "no_answer",
                    Answer.NO_ROOM to "refused",
                    Answer.ROW_FAILED to "row_failed",
                )
            for ((lost, outcome) in outcomes) {
                withClue("$lost") {
                    val blocks = listOf(listOf(1L, 10L, "active", null), listOf(2L, 20L, "active", true))
                    served(PartsDoor(STOCK_BLOCKS to blocks, MISSING to emptyList())) { b, door ->
                        door.answers += lost
                        val run = b.ask("decide_blocks", """{"order": 10}""", "$lost")
                        b.ended(run).text("status") shouldBe "done"
                        rows(run, "release_stock_block").map { it.substringBefore(" 0") } shouldContainExactly
                            listOf("verdicts 1", "verdicts 2")
                        // The rows that were read back were deleted: their time compares equal.
                        b
                            .table(run)
                            .getValue("lost")
                            .jsonArray
                            .map { it.jsonObject.text("outcome") } shouldBe listOf(outcome)
                        b.rig.journal(run).first() shouldBe "verdicts finished ok - 1"
                    }
                    WorkflowRig.reset()
                }
            }
        }

        "the rows of a step whose path differs in case only are neither read nor deleted" {
            served(PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))) { b, door ->
                door.onWrite = {
                    if (door.requests.isEmpty()) {
                        b.rig.execute(
                            "INSERT INTO ${VerdictRuns.SCHEMA}.still_blocked_verdict " +
                                "(run, step, block_id, ordinal, route, as_of, parameters_fp, run_as, written_at) " +
                                "VALUES (?, 'VERDICT', 7, 0, 'other', now(), 'f', 'svc', now())",
                            "${it.run}",
                        )
                    }
                }
                // The step reads again, and finds the one row of its own.
                door.answers += Answer.LOST_AFTER_COMMIT
                val run = b.ask("decide_state", """{"block": 1}""")
                b.ended(run).text("status") shouldBe "done"
                door.requests.map { request ->
                    PlanNode
                        .parseFrom(request.source.toByteArray(Charsets.ISO_8859_1))
                        .rowWrites.rowsList
                        .map { it.op }
                } shouldBe listOf(listOf(RowWriteOp.INSERT), listOf(RowWriteOp.DELETE, RowWriteOp.INSERT))
                rows(run, "still_blocked") shouldContainExactlyInAnyOrder
                    listOf("VERDICT 7 0 other -", "verdict 1 0 active -")
            }
        }

        "without an answer the step fails when its time is over, and says nothing of the place" {
            val parts = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            served(parts, longest = Duration.ofSeconds(2)) { b, door ->
                repeat(20) { door.answers += Answer.LOST_BEFORE }
                val run = b.ask("decide_state", """{"block": 1}""")
                val result = b.ended(run)
                result.text("status") shouldBe "failed"
                result.getValue("failure").jsonObject.text("message") shouldContain "no answer came in time"
                "$result" shouldNotContain "db1"
                b.table(run).text("outcome") shouldBe "no_answer"
                rows(run, "still_blocked").shouldBeEmpty()
            }
        }

        /** Another run asks for the same decision while [first] holds it; [free] then lets that one end. */
        fun BundleReplica.behind(
            first: UUID,
            parts: PartsDoor,
            free: () -> Unit,
        ): JsonObject {
            val second = ask("decide_state", """{"block": 1}""", "two")
            await("the second one's job has gone back to the engine") {
                check(parts.asked.none { it.run == second }) { "the second one reads beside the first" }
                rig
                    .rows(
                        "SELECT count(*) FROM engine.act_ru_job " +
                            "WHERE type_ = 'message' AND lock_owner_ IS NULL AND duedate_ IS NOT NULL",
                    ) { it.getInt(1) }
                    .single()
                    .takeIf { it == 1 }
            }
            parts.asked.map { it.run } shouldBe listOf(first)
            rig.journal(second).shouldBeEmpty()
            free()
            // Without `ended`, which would offer the job itself.
            rig.sealed(second).text("status") shouldBe "done"
            parts.asked.map { it.run } shouldBe listOf(first, second)
            return rig.sealed(first)
        }

        "a decision that runs out of time gives the place to the one that waits" {
            val parts = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            served(parts, longest = Duration.ofSeconds(4)) { b, _ ->
                parts.onRead = { if (parts.asked.size == 1) awaitCancellation() }
                val first = b.ask("decide_state", """{"block": 1}""")
                await("the first one reads") { parts.asked.firstOrNull() }
                b
                    .behind(first, parts) {}
                    .getValue("failure")
                    .jsonObject
                    .text("message") shouldContain
                    "was not decided within"
            }
        }

        "a large decision keeps the place until its write is over, also when that fails" {
            val parts = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            served(parts, smallBytes = 0) { b, door ->
                val writing = CountDownLatch(1)
                val go = CountDownLatch(1)
                door.answers += Answer.REFUSED
                door.onWrite = {
                    writing.countDown()
                    check(go.await(60, TimeUnit.SECONDS)) { "the spec never let the write go" }
                }
                try {
                    val first = b.ask("decide_state", """{"block": 1}""")
                    writing.await(20, TimeUnit.SECONDS) shouldBe true
                    b
                        .behind(first, parts, go::countDown)
                        .getValue("failure")
                        .jsonObject
                        .text("message") shouldContain
                        "access_denied"
                } finally {
                    go.countDown()
                }
            }
        }

        "a row that fails twice and a refusal of the policy fail the step, and leave no row" {
            for ((answers, code) in listOf(
                listOf(Answer.ROW_FAILED, Answer.ROW_FAILED) to "worker_execution_failed",
                listOf(Answer.REFUSED) to "access_denied",
            )) {
                withClue(code) {
                    served(PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))) { b, door ->
                        door.answers += answers
                        val run = b.ask("decide_state", """{"block": 1}""", code)
                        val failure = b.ended(run).getValue("failure").jsonObject
                        failure.text("message") shouldContain code
                        door.answers.shouldBeEmpty()
                        rows(run, "still_blocked").shouldBeEmpty()
                        b.decisions(run).shouldBeEmpty()
                        b.table(run).text("outcome") shouldBe "not_written"
                    }
                    WorkflowRig.reset()
                }
            }
        }

        "an entry that another one has overtaken sends nothing" {
            val parts = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            served(parts) { b, door ->
                val sent = mutableListOf<Int>()
                parts.onRead = {
                    sent += door.requests.size
                    // Another process entered the step meanwhile.
                    if (sent.size == 1) {
                        b.rig.execute("UPDATE automation.effects SET attempt = attempt + 1 WHERE run_id = ?", it.run)
                    }
                }
                val run = b.ask("decide_state", """{"block": 1}""")
                b.ended(run).text("status") shouldBe "done"
                withClue("nothing was sent before the second evaluation") { sent shouldBe listOf(0, 0) }
                door.requests.size shouldBe 1
                rows(run, "still_blocked") shouldContainExactly listOf("verdict 1 0 active -")
                b.rig
                    .rows("SELECT error FROM automation.effects WHERE run_id = ? AND step_path = 'verdict'", run) {
                        it.getString(1)
                    }.single() shouldBe null
            }
        }

        "a request that comes after a later entry's rows is rolled back whole" {
            val parts = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
            served(parts) { b, door ->
                fun put(
                    run: UUID,
                    block: Int,
                    route: String,
                    at: String,
                ) = b.rig.execute(
                    "INSERT INTO ${VerdictRuns.SCHEMA}.still_blocked_verdict " +
                        "(run, step, block_id, ordinal, route, as_of, parameters_fp, run_as, written_at) " +
                        "VALUES (?, 'verdict', ?, 0, ?, now(), 'f', 'svc', ?::timestamp)",
                    run.toString(),
                    block,
                    route,
                    at,
                )
                val left = mutableListOf<List<String>>()
                parts.onRead = {
                    // What an entry before this one left, and later what this one's request left.
                    if (left.isEmpty()) put(it.run, 1, "earlier", "2026-01-02 03:04:05.000001")
                    left += rows(it.run, "still_blocked")
                }
                door.onWrite = {
                    if (door.requests.isEmpty()) {
                        b.rig.execute("UPDATE automation.effects SET attempt = attempt + 1 WHERE run_id = ?", it.run)
                        b.rig.execute(
                            "DELETE FROM ${VerdictRuns.SCHEMA}.still_blocked_verdict WHERE run = ?",
                            it.run.toString(),
                        )
                        put(it.run, 1, "later", "2026-01-02 03:04:05.000002")
                        put(it.run, 2, "later", "2026-01-02 03:04:05.000002")
                    }
                }
                val run = b.ask("decide_state", """{"block": 1}""")
                b.ended(run).text("status") shouldBe "done"
                left shouldBe
                    listOf(
                        listOf("verdict 1 0 earlier -"),
                        listOf("verdict 1 0 later -", "verdict 2 0 later -"),
                    )
                door.requests.size shouldBe 2
                rows(run, "still_blocked") shouldContainExactly listOf("verdict 1 0 active -")
            }
        }

        "an entry that was overtaken after its request does not end the step" {
            val parts = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "removed")))
            served(parts) { b, door ->
                door.onWritten = {
                    if (door.requests.size == 1) {
                        door.parts = PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))
                        b.rig.execute("UPDATE automation.effects SET attempt = attempt + 1 WHERE run_id = ?", it.run)
                    }
                }
                val run = b.ask("decide_state", """{"block": 1}""")
                val result = b.ended(run)
                result.getValue("decisions").jsonArray.map { it.jsonObject.text("route") } shouldBe listOf("active")
                rows(run, "still_blocked") shouldContainExactly listOf("verdict 1 0 active -")
                door.requests.size shouldBe 2
            }
        }

        "nothing is sent a second time after a cancel" {
            served(PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))) { b, door ->
                door.answers += Answer.LOST_BEFORE
                door.onWrite = { b.rig.cancel(it.run) }
                val run = b.ask("decide_state", """{"block": 1}""")
                b
                    .ended(run)
                    .getValue("failure")
                    .jsonObject
                    .text("kind") shouldBe "cancelled"
                // The step in flight may end after the run.
                await("the step has ended") { b.rig.protocol(run).firstOrNull { "verdictTable" in it } }
                door.requests.shouldBeEmpty()
                rows(run, "still_blocked").shouldBeEmpty()
                b.table(run).let {
                    it.text("outcome") shouldBe "no_answer"
                    it.getValue("lost").jsonArray.size shouldBe 1
                }
            }
        }

        "a decision's own failure is told before the table's" {
            val parts = PartsDoor(LINES to listOf(listOf(1L, 5L, 1L)), LIMITS to emptyList())
            served(parts) { b, door ->
                door.answers += Answer.REFUSED
                val run = b.ask("decide_lines", """{"order": 3}""")
                val result = b.ended(run)
                result.text("status") shouldBe "failed"
                result.getValue("failure").jsonObject.text("message").let {
                    it shouldContain "refused every candidate"
                    it shouldNotContain "access_denied"
                }
                door.answers.shouldBeEmpty()
                b.table(run).text("outcome") shouldBe "not_written"
                b.decisions(run) shouldContainExactly
                    listOf("""verdicts | {"line_id": 1} | 0 | - | - | missing_input""")
            }
        }

        "a dry run decides, and leaves no row in the table; the ledger has its decision" {
            served(PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active")))) { b, door ->
                val run = b.ask("decide_state", """{"block": 1}""", dry = true)
                val result = b.ended(run)
                result.getValue("decisions").jsonArray.size shouldBe 1
                door.requests.shouldBeEmpty()
                rows(run, "still_blocked").shouldBeEmpty()
                b.decisions(run) shouldContainExactly
                    listOf("""verdict | {"block_id": 1} | 0 | active | the block is active | -""")
                b.withValues() shouldBe 0
            }
        }

        "without a write route the step fails, and nothing is asked of the table" {
            served(PartsDoor(BLOCKS to listOf(listOf(1L, 10L, "active"))), routes = emptySet()) { b, door ->
                val run = b.ask("decide_state", """{"block": 1}""")
                b
                    .ended(run)
                    .getValue("failure")
                    .jsonObject
                    .text("message") shouldContain "not-writable"
                door.requests.shouldBeEmpty()
            }
        }

        "a recipe of an older compiler gets no table" {
            // Its build has no place for the step.
            dir.resolve(WorkflowBundles.manifest("still_blocked")).let {
                it.writeText(it.readText().replace("\"name\": \"step\"", "\"name\": \"gone\""))
            }
            Ddl(ds, { listOf(VerdictRuns.SCHEMA) }).refresh(WorkflowBundles.load(dir))
            val made =
                ds.readCommitted { c ->
                    c.query("SELECT tablename FROM pg_tables WHERE schemaname = ?", VerdictRuns.SCHEMA) {
                        it.getString(1)
                    }
                }
            made shouldContain "release_stock_block_verdict"
            made shouldNotContain "still_blocked_verdict"
        }

        "a table with another key refuses the commit" {
            sql("CREATE SCHEMA ${VerdictRuns.SCHEMA}")
            sql(
                "CREATE TABLE ${VerdictRuns.SCHEMA}.still_blocked_verdict (run text, block_id integer, route text, " +
                    "PRIMARY KEY (run, block_id, route))",
            )
            shouldThrow<AutomationException> {
                Ddl(ds, { listOf(VerdictRuns.SCHEMA) }).refresh(WorkflowBundles.load(dir))
            }.message!! shouldContain "destructive primary key change ${VerdictRuns.SCHEMA}.still_blocked_verdict"
        }

        "a key that a newer compiler made a bigint: the table of before takes it, its rows stay, and it is read back" {
            val name = "release_payment_block"
            Ddl(ds, { listOf(VerdictRuns.SCHEMA) }).refresh(WorkflowBundles.load(dir))
            sql(
                "INSERT INTO ${VerdictRuns.SCHEMA}.${name}_verdict (run, step, block_id, ordinal, as_of, " +
                    "parameters_fp, run_as, written_at) VALUES ('before', 'verdict', 7, 0, now(), 'fp', 'caller', now())",
            )
            val catalog = dir.resolve("automation/$name/$name.bundle/catalog/${name}_verdict.ttrm")
            val before = catalog.readText()
            val after = before.replace("block_id { type: int,", "block_id { type: bigint,")
            catalog.writeText(after)
            dir.resolve(WorkflowBundles.manifest(name)).let {
                val column = Regex("(\"columns\": \\[[^\\]]*?\"name\": \"block_id\",\\s*\"type\": )\"int\"")
                // The manifest has the sum of the file too.
                val text = it.readText().replace(Fingerprints.sha256(before), Fingerprints.sha256(after))
                val from = text.indexOf("\"verdictSchema\"")
                it.writeText(text.take(from) + text.drop(from).replaceFirst(column, "$1\"bigint\""))
            }
            val block = 3_000_000_000
            val parts =
                PartsDoor(
                    PAYMENT_BLOCKS to listOf(listOf(block, 10L, "active", 7L)),
                    INVOICES to listOf(listOf(block, 7L, 100L, "90.10".toBigDecimal())),
                )
            losingTheEnd {
                served(parts) { b, door ->
                    val run = b.ask("decide_payment", """{"block": $block}""")
                    val result = b.ended(run)
                    withClue("$result") { result.text("status") shouldBe "done" }
                    rows(run, name) shouldContainExactly listOf("verdict $block 0 keep -")
                    // The second one read the row of the first by its key, and took it away.
                    door.requests.size shouldBe 2
                    ds.readCommitted { c ->
                        c.query("SELECT block_id FROM ${VerdictRuns.SCHEMA}.${name}_verdict WHERE run = 'before'") {
                            it.getLong(1)
                        }
                    } shouldBe listOf(7L)
                }
            }
        }

        "a thousand candidates, and the same entered again" {
            val blocks = (1L..1000L).map { listOf(it, 10L, "active", true) }
            losingTheEnd {
                served(PartsDoor(STOCK_BLOCKS to blocks, MISSING to emptyList())) { b, door ->
                    val started = System.nanoTime()

                    fun since() = (System.nanoTime() - started) / 1_000_000
                    door.onWrite = {
                        println("a thousand candidates: ${it.rows.rowsCount} rows sent at ${since()} ms")
                    }
                    door.onWritten = { println("a thousand candidates: answered at ${since()} ms") }
                    val run = b.ask("decide_blocks", """{"order": 10}""")
                    b.ended(run, Duration.ofSeconds(90)).text("status") shouldBe "done"
                    println("a thousand candidates: the run ended at ${since()} ms")
                    door.requests.size shouldBe 2
                    rows(run, "release_stock_block").size shouldBe 1000
                }
            }
        }
    })

private const val CEILING = 5_000

private val BLOCKS = listOf("block_id", "order_number", "state")
private val PAYMENT_BLOCKS = listOf("block_id", "order_number", "state", "customer")
private val INVOICES = listOf("block_id", "customer", "invoice_id", "open_amount")
private val LINES = listOf("line_id", "quantity", "item")
private val LIMITS = listOf("line_id", "low", "high")
private val STOCK_BLOCKS = listOf("block_id", "order_number", "state", "substitute_agreed")
private val MISSING = listOf("block_id", "line_id", "short_quantity")
