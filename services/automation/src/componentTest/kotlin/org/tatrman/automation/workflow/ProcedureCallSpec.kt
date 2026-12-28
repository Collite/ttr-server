// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.grpc.Status.Code.PERMISSION_DENIED
import io.grpc.Status.Code.UNAVAILABLE
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.journal.Entry
import org.tatrman.automation.journal.Journal
import org.tatrman.automation.workflow.ProcedureStandIn.Asked
import org.tatrman.automation.workflow.ProcedureStandIn.Companion.message
import org.tatrman.automation.workflow.ProcedureStandIn.Companion.row
import org.tatrman.automation.workflow.ProcedureStandIn.Companion.status
import org.tatrman.worker.v1.ResultBatch
import java.time.OffsetDateTime
import java.util.UUID

/** A compiled workflow with a write, from admission to the run's result, on the product's own door. */
class ProcedureCallSpec :
    StringSpec({
        lateinit var runs: ProcedureRuns
        beforeEach {
            WorkflowRig.reset()
            runs = ProcedureRuns()
        }
        afterEach { runs.close() }

        val confirmed = mapOf("effect" to "done_confirmed", "code" to "0")

        fun unconfirmed(why: String) = mapOf("effect" to "done_not_confirmed", "why" to why)

        /** What a write came to, by the answers to its sends. */
        class Row(
            val what: String,
            val answers: List<(Asked) -> Flow<ResultBatch>>,
            val effect: Map<String, String>?,
            val sends: Int = 1,
            /** Null where the step goes on. */
            val failure: String? = null,
            val workflow: String = "write_release",
        )

        val refused = mapOf("effect" to "refused", "refusedBy" to "target")
        val away = "no_procedure_worker: no worker that can do this is ready"
        for (row in listOf(
            Row("a code that means done", listOf(row(0)), confirmed),
            Row(
                "a code that means refused",
                listOf(row(1)),
                refused + mapOf("reason" to "the block is already released", "code" to "1"),
            ),
            Row("a code nobody declared", listOf(row(9)), unconfirmed("undeclared_code") + ("code" to "9")),
            Row(
                "the policy's no",
                listOf(status(PERMISSION_DENIED, HOST)),
                mapOf(
                    "effect" to "refused",
                    "refusedBy" to "policy",
                    "whose" to "identity",
                    "reason" to "PERMISSION_DENIED: the policy does not allow it",
                ),
                failure = "PERMISSION_DENIED: the policy does not allow it",
            ),
            Row(
                "an error of the database",
                listOf(message("procedure_failed", HOST, "57014")),
                unconfirmed("target_error") + ("code" to "57014"),
            ),
            Row(
                "an answer that is lost and comes at the second send",
                listOf(status(UNAVAILABLE, HOST), row(0)),
                confirmed,
                sends = 2,
            ),
            Row(
                "an answer that is always lost",
                listOf(status(UNAVAILABLE, HOST)),
                unconfirmed("no_answer"),
                sends = 3,
            ),
            Row(
                "an answer that is lost without a key",
                listOf(status(UNAVAILABLE, HOST), row(0)),
                unconfirmed("no_answer"),
                workflow = "write_note",
            ),
            Row(
                "an answer that is lost where retry is none",
                listOf(status(UNAVAILABLE, HOST), row(0)),
                unconfirmed("no_answer"),
                workflow = "write_once",
            ),
            Row(
                "a worker that comes in time",
                listOf(message("no_procedure_worker"), row(0)),
                confirmed,
                sends = 2,
            ),
            Row("a worker that never comes", listOf(message("no_procedure_worker")), null, 3, away),
            Row(
                "a worker that is away for a write without a key",
                listOf(message("no_procedure_worker"), row(0)),
                null,
                failure = away,
                workflow = "write_note",
            ),
            Row(
                "a call that does not fit",
                listOf(message("procedure_shape", HOST)),
                null,
                failure = "procedure_shape: the call or its answer does not fit the procedure",
            ),
            Row(
                "a refusal after a lost answer",
                listOf(status(UNAVAILABLE), status(PERMISSION_DENIED)),
                unconfirmed("no_answer"),
                sends = 2,
            ),
        )) {
            row.what {
                runs.query.answers(*row.answers.toTypedArray())
                runs.served { r ->
                    val run = runs.ask(r, row.workflow)
                    val result = r.sealed(run)
                    withClue("$result") {
                        result.effects() shouldBe listOfNotNull(row.effect)
                        result.text("status") shouldBe if (row.failure == null) "done" else "failed"
                        (result["failure"] as? kotlinx.serialization.json.JsonObject)?.text("message") shouldBe
                            row.failure
                        "$result" shouldNotContain HOST
                    }
                    runs.query.sent.size shouldBe row.sends
                }
            }
        }

        "the key stands in its parameter, the same at every send, and the ledger had it before" {
            runs.query.answers(status(UNAVAILABLE), message("no_procedure_worker"), row(0))
            runs.served { r ->
                val before = mutableListOf<String>()
                runs.query.onAsked = {
                    before +=
                        r.rig.rows("SELECT concat_ws(' ', attempt, idempotency_key) FROM automation.effects") { rs ->
                            rs.getString(1)
                        }
                }
                val run = runs.ask(r)
                r.sealed(run).effects() shouldBe listOf(confirmed)
                runs.query.sent.map { it.args } shouldBe
                    List(3) { mapOf("block_id" to 7L, "action_id" to "$run/release") }
                before shouldContainExactly (1..3).map { "$it $run/release" }
            }
        }

        "a write without a key sends none" {
            runs.query.answers(row(0))
            runs.served { r ->
                val run = runs.ask(r, "write_note")
                r.sealed(run).effects() shouldBe listOf(confirmed)
                runs.query.sent
                    .single()
                    .args shouldBe mapOf("block_id" to 7L)
                r.rig.rows("SELECT idempotency_key FROM automation.effects") { it.getString(1) } shouldBe listOf(null)
            }
        }

        "a value of every type goes there and comes back; a column that the step does not give is sent as NULL" {
            runs.query.answers(
                row(
                    0,
                    "balance" to "12.50",
                    "due" to "2027-01-31",
                    "booked_at" to OffsetDateTime.parse("2026-12-28T10:00:00.5Z"),
                    "share" to 0.25,
                    "closed" to true,
                    "entries" to 3L,
                    "said" to "thanks",
                ),
            )
            runs.served { r ->
                val run = runs.ask(r, "write_settle", INVOICE)
                val result = r.sealed(run)
                val sent = runs.query.sent.single()
                sent.args shouldBe
                    mapOf(
                        "invoice" to 11L,
                        "amount" to "1200.10",
                        "paid_on" to "2026-12-24",
                        "paid_at" to "2026-12-24T08:30:00Z",
                        "rate" to 0.1,
                        "partial" to false,
                        "note" to null,
                        "clerk" to null,
                        "action_id" to "$run/paid",
                    )
                sent.node.procedure shouldBe "erp.settle_invoice"
                sent.node.codeOut shouldBe "result_code"
                sent.node.outsList.map { it.name to it.type } shouldBe
                    listOf(
                        "balance" to "text",
                        "due" to "text",
                        "booked_at" to "datetime",
                        "share" to "float",
                        "closed" to "bool",
                        "entries" to "int",
                        "said" to "text",
                    )
                result.getValue("returned") shouldBe
                    json(
                        """{"effect": "done_confirmed", "code": 0, "balance": 12.50, "due": "2027-01-31",
                            "booked_at": "2026-12-28T10:00:00.500Z"}""",
                    )
                r.output(run) shouldBe
                    json(
                        """{"result_code": 0, "balance": 12.50, "due": "2027-01-31", "share": 0.25, "closed": true,
                            "booked_at": "2026-12-28T10:00:00.500Z", "entries": 3, "said": "thanks"}""",
                    )
            }
        }

        "an output that does not fit its type is null, the protocol says why, and the code decides the effect" {
            runs.query.answers(row(0, "balance" to "a lot", "due" to "soon", "share" to Double.NaN, "said" to "x"))
            runs.served { r ->
                val run = runs.ask(r, "write_settle", INVOICE)
                val result = r.sealed(run)
                result.effects() shouldBe listOf(confirmed)
                val output = r.output(run)
                listOf("balance", "due", "share", "booked_at").map { output[it] } shouldBe List(4) { JsonNull }
                output.text("said") shouldBe "x"
                val unread =
                    r.rig
                        .protocol(run)
                        .first()
                        .getValue("unread")
                        .jsonObject
                unread.keys shouldBe setOf("balance", "due", "share")
                unread.text("due") shouldContain "date"
            }
        }

        "a decimal is null, never rounded, when it has more decimals or more digits than its type" {
            val answers =
                mapOf("1234567890.1" to "1234567890.10", "12.505" to null, "12345678901" to null, "12.500" to "12.50")
            for ((balance, read) in answers) {
                WorkflowRig.reset()
                ProcedureRuns().use { one ->
                    one.query.answers(row(0, "balance" to balance))
                    one.served { r ->
                        val run = one.ask(r, "write_settle", INVOICE)
                        val result = r.sealed(run)
                        withClue("$balance: $result") {
                            result.effects() shouldBe listOf(confirmed)
                            "${r.output(run)["balance"]}" shouldBe "$read"
                            val unread = "${r.rig.protocol(run).first()["unread"]}"
                            if (read == null) unread shouldContain balance else unread shouldBe "null"
                        }
                    }
                }
            }
        }

        "what the target answers beside a refusal is in the protocol, and the workflow reads null" {
            runs.query.answers(row(1, "balance" to "1.00"))
            runs.served { r ->
                val run = runs.ask(r, "write_settle", INVOICE)
                val returned =
                    r
                        .sealed(run)
                        .getValue("returned")
                        .jsonObject
                returned["balance"] to returned["code"] shouldBe (JsonNull to JsonNull)
                "${r.rig.protocol(run)}" shouldContain "1.00"
            }
        }

        "a target's code is repeated when it is one, and else kept in the protocol" {
            for ((code, read) in listOf(
                "23505" to "23505",
                "SP001" to "SP001",
                "12345678901" to null,
                "no 7" to null,
            )) {
                WorkflowRig.reset()
                ProcedureRuns().use { one ->
                    one.query.answers(message("procedure_failed", "taken", code))
                    one.served { r ->
                        withClue(code) {
                            val run = one.ask(r, "write_settle", INVOICE)
                            // Its operation reads an error as a refusal.
                            r.sealed(run).effects() shouldBe
                                listOf(
                                    refused +
                                        listOfNotNull(
                                            "reason" to
                                                "procedure_failed: the database raised an error, and nothing of the " +
                                                "call stayed",
                                            read?.let { "code" to it },
                                        ),
                                )
                            if (read == null) "${r.rig.protocol(run)}" shouldContain code
                        }
                    }
                }
            }
        }

        "the step's record names the world and the connection that the call went to" {
            runs.query.answers(row(0))
            runs.served { r ->
                val run = runs.ask(r)
                r.sealed(run)
                val sent = runs.query.sent.single()
                sent.request.world to sent.node.connection shouldBe ("erp-write" to "erp-main")
                val step = r.rig.protocol(run).first()
                step["route"] shouldBe json("""{"world": "erp-write", "connection": "erp-main"}""")
                step["inputs"] shouldBe json("""{"block_id": 7}""")
            }
        }

        "a connection that the installation does not map fails the step, and nothing is asked" {
            runs.served(routes = emptyMap()) { r ->
                val run = runs.ask(r)
                val result = r.sealed(run)
                result.effects() shouldBe emptyList()
                result.getValue("failure").jsonObject.text("message") shouldBe
                    "connection-unmapped: it is not set up which database this call goes to"
                runs.query.asked shouldBe emptyList()
                r.rig.journal(run) shouldContainExactly listOf("release not_sent failed - 1")
            }
        }

        fun BundleReplica.byHand(run: UUID): Pair<Journal, Step> {
            val step = Step("call", write = true, retryable = true, "release_order_block", counted = true) { error("") }
            val journal = Journal(rig.db, "r0", rig.pause)
            journal.enter(run, "release", step, "i") shouldBe Entry.Perform(0)
            return journal to step
        }

        "a write whose every send never left, over a restart, fails without an effect" {
            runs.served(start = false) { r ->
                val run = runs.ask(r)
                val (journal, step) = r.byHand(run)
                val sends = journal.sends(run, "release", step, "$run/release")
                for (n in 1..3) {
                    sends.leave(3, SoFar(n - 1))
                    sends.met(n, StepAnswer.NotSent("no worker", FailureCode.of("no_procedure_worker"), own = n))
                }
                r.rig.engine.start()
                val result = r.sealed(run)
                result.effects() shouldBe emptyList()
                result.getValue("failure").jsonObject.text("message") shouldBe away
                runs.query.asked shouldBe emptyList()
            }
        }

        "a write that may have left before a restart is sent again with its key" {
            runs.query.answers(row(0))
            runs.served(start = false) { r ->
                val run = runs.ask(r)
                val (journal, step) = r.byHand(run)
                journal.leave(run, "release", step, "$run/release", 3, SoFar())
                r.rig.engine.start()
                r.sealed(run).effects() shouldBe listOf(confirmed)
                runs.query.sent.map { it.args["action_id"] } shouldBe listOf("$run/release")
                r.rig.journal(run) shouldContainExactly listOf("release finished ok done_confirmed 2")
            }
        }

        "a write that has no send left after a restart asks nobody, also when it ended in the user's check" {
            for (workflow in listOf("write_note", "write_once")) {
                WorkflowRig.reset()
                ProcedureRuns().use { one ->
                    one.served(start = false) { r ->
                        val run = one.ask(r, workflow, user = one.person())
                        val (journal, step) = r.byHand(run)
                        val key = "$run/release".takeIf { workflow == "write_once" }
                        journal.leave(run, "release", step, key, 1, SoFar())
                        r.rig.engine.start()
                        withClue(workflow) { r.sealed(run).effects() shouldBe listOf(unconfirmed("restart")) }
                        one.query.asked shouldBe emptyList()
                    }
                }
            }
        }

        "a value that the step cannot read is not sent, and leaves no effect" {
            for (workflow in listOf("write_release", "write_note")) {
                WorkflowRig.reset()
                ProcedureRuns().use { one ->
                    one.query.answers(row(0))
                    one.served(start = false) { r ->
                        val run = one.ask(r, workflow)
                        val key = """{"block": 1.5}"""
                        r.rig.execute("UPDATE automation.runs SET key = ?::jsonb WHERE id = ?", key, run)
                        r.rig.engine.start()
                        val result = r.sealed(run)
                        withClue("$workflow: $result") {
                            result.effects() shouldBe emptyList()
                            result.getValue("failure").jsonObject.text("message") shouldBe
                                "request.block cannot be read: it is no integer"
                            r.rig.journal(run) shouldContainExactly listOf("release not_sent failed - 1")
                        }
                        one.query.asked shouldBe emptyList()
                    }
                }
            }
        }

        "a dry run asks nothing and sends nothing" {
            runs.served { r ->
                val run = runs.ask(r, user = runs.person(), more = """, "dryRun": true""")
                r.sealed(run).effects() shouldBe listOf(mapOf("effect" to "skipped"))
                runs.query.asked shouldBe emptyList()
            }
        }

        "the pause and the cancel hold it: neither the user nor the database is asked" {
            for (cancel in listOf(false, true)) {
                WorkflowRig.reset()
                ProcedureRuns().use { one ->
                    one.served(start = false) { r ->
                        val run = one.ask(r, user = one.person())
                        if (cancel) {
                            r.rig.execute("UPDATE automation.runs SET cancel_requested_at = now() WHERE id = ?", run)
                        } else {
                            r.rig.pause.set(true, null, "maya")
                        }
                        r.rig.engine.start()
                        val result = r.sealed(run)
                        withClue("$result") { result.text("status") shouldBe "failed" }
                        result.effects() shouldBe emptyList()
                        one.query.asked shouldBe emptyList()
                    }
                }
            }
        }
    })

/** Stands for what the installation has set up, and no caller may read. */
private const val HOST = "db1.internal"

private const val INVOICE =
    """{"invoice": 11, "amount": 1200.10, "paid_on": "2026-12-24", "paid_at": "2026-12-24T09:30:00+01:00",
        "rate": 0.1, "partial": false}"""

private fun json(text: String) = Json.parseToJsonElement(text)

private fun BundleReplica.output(run: UUID) =
    rig
        .rows("SELECT output::text FROM automation.effects WHERE run_id = ?", run) {
            json(it.getString(1)).jsonObject
        }.single()
