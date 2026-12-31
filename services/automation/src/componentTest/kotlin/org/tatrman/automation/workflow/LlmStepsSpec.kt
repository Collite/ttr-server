// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import ch.qos.logback.classic.Level
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.Logged
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.llm.StandInGateway
import org.tatrman.automation.runner.CallOutcome
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorQuery
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.runner.ProcedureRoute
import org.tatrman.automation.runner.QueryAnswer
import org.tatrman.automation.runner.StandInDoor
import org.tatrman.automation.runner.StandInDoor.Meets
import org.tatrman.automation.runner.Table
import org.tatrman.automation.staging.LocalStagingStore
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/** Compiled workflows whose own steps ask an LLM, with a stand-in for the gateway, on the engine. */
class LlmStepsSpec :
    StringSpec({
        lateinit var dir: Path
        lateinit var gateway: StandInGateway
        lateinit var door: StandInDoor
        lateinit var staging: LocalStagingStore
        val parts =
            PartsDoor(
                listOf("block_id", "order_number", "state") to listOf(TypingStepsSpec.BLOCK),
                listOf("block_id", "remark") to TypingStepsSpec.REMARKS,
                listOf("line_id", "quantity", "item") to listOf(listOf(1L, 5L, 1L), listOf(2L, 5L, 2L)),
                listOf("line_id", "low", "high") to listOf(listOf(1L, 6L, 9L)),
            )
        beforeEach {
            staging = LocalStagingStore(Files.createTempDirectory("llm-steps"))
            gateway = StandInGateway()
            door = StandInDoor("action_id").apply { script(Meets.Answer(CallOutcome.Returned(0, emptyMap()))) }
            WorkflowRig.reset()
            dir = WorkflowBundles.compiledNow()
        }
        afterEach {
            gateway.close()
            dir.toFile().deleteRecursively()
        }

        fun ledger(sql: String) = LedgerTestDb.ready().getDataSource().readCommitted { it.exec(sql) }

        fun served(
            performers: Performers? = null,
            start: Boolean = true,
            by: Door = door,
            block: (BundleReplica) -> Unit,
        ) {
            ledger(
                "CREATE OR REPLACE FUNCTION automation.as_caller() RETURNS trigger LANGUAGE plpgsql AS " +
                    "'BEGIN NEW.deployment := ''release_blocked_order''; NEW.mode := ''caller''; RETURN NEW; END'",
            )
            ledger(
                "CREATE OR REPLACE TRIGGER as_caller BEFORE INSERT ON automation.runs " +
                    "FOR EACH ROW EXECUTE FUNCTION automation.as_caller()",
            )
            val typist = Typist(gateway.client, 4, 500, 3)
            val decisions = Decisions(parts, 1_000, 1_000_000, Long.MAX_VALUE, typist = typist)
            val routes = mapOf("hero/hartland_erp" to ProcedureRoute("erp-write", "erp-main"))
            val own =
                ServicePerformers(
                    QueryCall(by, setOf("hero/erp"), staging, 100),
                    CallDefaults(),
                    DecideStep(decisions, staging, Duration.ofSeconds(60)),
                    procedures = ProcedureCall(by, routes),
                    typist = typist,
                )
            try {
                BundleReplica("r0", { WorkflowBundles.checkout(dir) }, performers ?: own).use {
                    it.refresh()
                    if (start) {
                        it.rig.engine.start()
                    } else {
                        it.rig.workflows
                            .all()
                            .forEach(it.rig.engine::deploy)
                    }
                    block(it)
                }
            } finally {
                ledger("DROP FUNCTION automation.as_caller() CASCADE")
            }
        }

        fun BundleReplica.ask(
            workflow: String,
            note: String? = "please wait",
            more: String = "",
            key: String = """{"block": 7, "note": ${note?.let(::JsonPrimitive) ?: "null"}}""",
        ): UUID =
            rig.runs
                .request(WorkflowRig.CALLER, """{"workflow": "$workflow", "requestId": "one", "key": $key$more}""")
                .id

        fun BundleReplica.record(
            run: UUID,
            path: String,
        ) = rig.protocol(run).single { it.text("step") == path }

        /** The form in which the step at [path] asked; null when its record names none. */
        fun BundleReplica.form(
            run: UUID,
            path: String,
        ): String? =
            record(run, path)
                .getValue("llmCalls")
                .jsonArray
                .single()
                .jsonObject["form"]
                ?.jsonPrimitive
                ?.content

        fun JsonObject.failure() =
            getValue("failure").jsonObject.let { Triple(it.text("step"), it.text("kind"), it.text("message")) }

        /** The answers of the run's golden case, by the step. */
        fun BundleReplica.answers(run: UUID): JsonObject {
            val case = checkNotNull(RunCases(rig.db, staging, 1_000_000, KeptRows { null }).of(run))
            gateway.asked.map { it.prompt }.forEach { case shouldNotContain JsonPrimitive(it).toString().trim('"') }
            return json(case).getValue("responses").jsonObject
        }

        "a step gets the item that the LLM picks, and the workflow goes on by it" {
            gateway.answering = { """{"remark_type": "hold"}""" }
            served { b ->
                val run = b.ask("ask_kind")
                val result = b.rig.sealed(run)
                withClue("$result") {
                    result.text("status") shouldBe "done"
                    result.getValue("returned") shouldBe json("""{"kind": "hold"}""")
                }
                door.sends
                    .single()
                    .call.args
                    .single { it.name == "block_id" }
                    .value shouldBe 7L
                val asked = gateway.asked.single()
                asked.prompt shouldContain "A customer wrote this remark on an order: please wait"
                asked.headers["x-turn-ref"] shouldBe "$run"
                val record = b.record(run, "typed")
                record.getValue("inputs") shouldBe json("""{"remark": "please wait"}""")
                val call =
                    record
                        .getValue("llmCalls")
                        .jsonArray
                        .single()
                        .jsonObject
                call.text("call") shouldBe "order_remark_type"
                call.text("model") shouldBe "typing-small"
                call.text("form") shouldBe asked.form
                call
                    .getValue("asked")
                    .jsonArray
                    .single()
                    .jsonObject
                    .getValue("records") shouldBe
                    Json.parseToJsonElement("""[{"remark_type": "hold"}]""")
            }
        }

        "a call that answers rows gives a set: one row of it is read as a value, and more than one fails the reader" {
            val one = """{"part": "wait", "remark_type": "hold"}"""
            gateway.says("""{"rows": [$one]}""")
            gateway.says("""{"rows": [$one, {"part": "thanks", "remark_type": "no_request"}]}""")
            served { b ->
                b.rig.sealed(b.ask("ask_parts")).getValue("returned") shouldBe
                    json("""{"part": "wait", "kind": "hold"}""")
            }
            WorkflowRig.reset()
            served { b ->
                val run = b.ask("ask_parts", "wait, thanks")
                b.rig
                    .sealed(run)
                    .failure()
                    .third shouldContain "the step found answered 2 rows"
                b.rig.journal(run).first() shouldBe "found finished ok - 1"
            }
        }

        "an item that is not of the list is unknown, and nobody is asked about a blank text" {
            gateway.answering = { """{"remark_type": "something else"}""" }
            served { b ->
                b.rig.sealed(b.ask("ask_kind")).getValue("returned") shouldBe json("""{"kind": "unknown"}""")
            }
            gateway.asked.clear()
            for (blank in listOf(null, "", "  \n")) {
                WorkflowRig.reset()
                served { b ->
                    val run = b.ask("ask_kind", blank)
                    b.rig.sealed(run).getValue("returned") shouldBe json("""{"kind": "unknown"}""")
                    b.form(run, "typed") shouldBe null
                }
            }
            gateway.asked.shouldBeEmpty()
        }

        "an answer that does not fit is asked for again; one that never does fails the step, without a word of it" {
            gateway.says("""{"wrong": "$SECRET"}""")
            gateway.says("""{"remark_type": "hold"}""")
            Logged(Level.TRACE).use { log ->
                served { b ->
                    b.rig.sealed(b.ask("ask_kind")).text("status") shouldBe "done"
                    gateway.asked shouldHaveSize 2
                }
                gateway.answering = { """{"wrong": "$SECRET"}""" }
                WorkflowRig.reset()
                served { b ->
                    val run = b.ask("ask_kind", "$SECRET is what I write")
                    val result = b.rig.sealed(run)
                    result.failure() shouldBe
                        Triple(
                            "typed",
                            "step",
                            "llm-answer-unfit: the answer of the LLM does not have the form that the call asks for",
                        )
                    "${JsonObject(result - "key")}" shouldNotContain SECRET
                    b.rig
                        .rows("SELECT error FROM automation.effects WHERE run_id = ?", run) { it.getString(1) }
                        .forEach { it shouldNotContain SECRET }
                }
                log.texts().filter { SECRET in it }.shouldBeEmpty()
            }
        }

        "a dry run asks the LLM too, and its write is skipped" {
            gateway.answering = { """{"remark_type": "hold"}""" }
            served { b ->
                val run = b.ask("ask_kind", more = DRY)
                b.rig.sealed(run).getValue("returned") shouldBe json("""{"kind": "hold"}""")
                gateway.asked shouldHaveSize 1
                door.sends.shouldBeEmpty()
                b.rig.journal(run)[2] shouldBe "release skipped ok skipped 0"
            }
        }

        "a write that follows a filled template ends the run, and a person reads what would be changed to what" {
            gateway.says("""{"change": {"params": {"quantity": 5}, "template": "change_quantity"}}""")
            served { b ->
                val run = b.ask("change_order", "make it five", more = DRY)
                val result = b.rig.sealed(run)
                val change = """{"template":"change_quantity","params":{"quantity":5}}"""
                withClue("$result") {
                    result.text("status") shouldBe "done"
                    result.containsKey("returned") shouldBe false
                    result.getValue("effects") shouldBe
                        Json.parseToJsonElement(
                            """[{"step": "changed", "operation": "change_order", "effect": "needs_approval",
                                 "values": {"block_id": 7, "change": ${JsonPrimitive(change)}, "clerk": null}}]""",
                        )
                }
                door.sends.shouldBeEmpty()
                val sent = "${gateway.asked.single().schema()}"
                sent shouldContain """"enum":["unknown"]"""
                sent shouldNotContain "oneOf"
                // The write has no answer that a case could give.
                b.answers(run) shouldBe json("""{"typed": {"rows": [{"change": ${JsonPrimitive(change)}}]}}""")
            }
        }

        "in each round of a loop the LLM is asked about its own row, and each has a write that waits" {
            gateway.says("""{"change": {"template": "change_quantity", "params": {"quantity": 5}}}""")
            gateway.says("""{"change": {"template": "cancel", "params": {}}}""")
            val rounds =
                object : Door by door {
                    override suspend fun query(query: DoorQuery): QueryAnswer {
                        val (columns, rows) =
                            if (query.label == "blocks") {
                                listOf("block_id" to "int", "short_quantity" to "int") to
                                    listOf(listOf(1L, 3L), listOf(2L, 4L))
                            } else {
                                val block =
                                    query.bindings.values
                                        .single()
                                        .value
                                listOf("block_type" to "text", "remark" to "text") to
                                    listOf(listOf("stock", "remark of $block"))
                            }
                        val table = Table(columns.map { (name, type) -> ManifestColumn(name, type) }, rows)
                        return QueryAnswer(table, false, emptySet(), "hero_world")
                    }
                }
            served(by = rounds) { b ->
                val run = b.ask("change_each", key = """{"order": 3}""", more = DRY)
                val result = b.rig.sealed(run)
                withClue("$result") {
                    result.text("status") shouldBe "done"
                    result.getValue("returned") shouldBe json("""{"order": 3}""")
                    result.getValue("effects").jsonArray.map {
                        val effect = it.jsonObject
                        val values = effect.getValue("values").jsonObject
                        listOf(effect.text("step"), effect.text("effect")) +
                            listOf("block_id", "change").map { name -> values.text(name) }
                    } shouldBe
                        listOf(
                            """{"template":"change_quantity","params":{"quantity":5}}""",
                            """{"template":"cancel","params":{}}""",
                        ).mapIndexed { n, change ->
                            listOf("for_each_1[$n]/changed", "needs_approval", "${n + 1}", change)
                        }
                }
                gateway.asked shouldHaveSize 2
                gateway.asked.forEachIndexed { n, asked -> asked.prompt shouldContain "remark of ${n + 1}" }
                b.answers(run).keys shouldBe
                    setOf("blocks") + (0..1).flatMap { listOf("for_each_1[$it]/block", "for_each_1[$it]/typed") }
            }
        }

        "after a decision that refused a candidate, a write that waits for a person ends the run as partial" {
            gateway.says("""{"change": {"template": "cancel", "params": {}}}""")
            served { b ->
                val result = b.rig.sealed(b.ask("change_after", "no more, please"))
                val change = JsonPrimitive("""{"template":"cancel","params":{}}""")
                withClue("$result") {
                    result.text("status") shouldBe "partial"
                    result.getValue("refused") shouldBe
                        Json.parseToJsonElement(
                            """[{"step": "seen", "candidate": {"line_id": 2}, "reason": "missing_input",
                                 "names": ["low", "high"]}]""",
                        )
                    result.getValue("effects") shouldBe
                        Json.parseToJsonElement(
                            """[{"step": "changed", "operation": "change_order", "effect": "needs_approval",
                                 "values": {"block_id": 7, "change": $change, "clerk": null}}]""",
                        )
                    result.containsKey("returned") shouldBe false
                }
                door.sends.shouldBeEmpty()
            }
        }

        "a blank text, and one that asks for no template, give unknown" {
            gateway.answering = { """{"change": {"template": "unknown", "params": {}}}""" }
            for ((note, asked) in listOf("thanks" to 1, " " to 1)) {
                WorkflowRig.reset()
                served { b ->
                    b.rig
                        .sealed(b.ask("change_order", note))
                        .getValue("effects")
                        .jsonArray
                        .single()
                        .jsonObject
                        .getValue("values") shouldBe json("""{"block_id": 7, "change": "unknown", "clerk": null}""")
                }
                gateway.asked shouldHaveSize asked
            }
        }

        "a template that is not filled as it should be is asked for again, and then fails the step" {
            gateway.answering = { """{"change": {"template": "change_quantity", "params": {"quantity": "$SECRET"}}}""" }
            served { b ->
                val run = b.ask("change_order")
                val result = b.rig.sealed(run)
                val step = result.failure()
                step.third shouldContain "llm-answer-unfit"
                "$result" shouldNotContain SECRET
                gateway.asked shouldHaveSize 2
                gateway.asked.map { it.form }.toSet() shouldBe setOf(b.form(run, step.first))
            }
        }

        "the write in a workflow that another one runs ends that one too" {
            gateway.answering = { """{"change": {"template": "cancel", "params": {}}}""" }
            served { b ->
                val run = b.ask("change_inside")
                val result = b.rig.sealed(run)
                withClue("$result") {
                    result
                        .getValue("effects")
                        .jsonArray
                        .single()
                        .jsonObject
                        .text("step") shouldBe "wanted/changed"
                    result.containsKey("returned") shouldBe false
                }
                door.sends.shouldBeEmpty()
                b.rig.engineIsEmpty()
            }
        }

        "a rule reads which template it is, and the record has its parameters" {
            val quantity = """{"template": "change_quantity", "params": {"quantity": 5}}"""
            gateway.answering = { prompt ->
                val wish = if ("quickly" in prompt) quantity else """{"template": "cancel", "params": {}}"""
                """{"rows": [{"wish": $wish, "remark_type": "change_order"}]}"""
            }
            served { b ->
                val run = b.ask("decide_wish", more = DRY, key = """{"block": 1}""")
                val result = b.rig.sealed(run)
                withClue("$result") {
                    result.getValue("returned") shouldBe
                        json("""{"route": "keep", "because": "the customer cancels"}""")
                }
                val call =
                    b
                        .record(run, "verdict")
                        .getValue("llmCalls")
                        .jsonArray
                        .single()
                        .jsonObject
                "$call" shouldContain """\"params\":{\"quantity\":5}"""
                val verdict = b.answers(run).getValue("verdict").jsonObject
                val typed = call.text("relation")
                verdict
                    .getValue("reads")
                    .jsonObject.keys
                    .contains(typed) shouldBe false
                verdict.getValue("answers") shouldBe
                    json(
                        """{"$typed": {"rows": [
                            {"block_id": 1, "wish": "change_quantity", "remark_type": "change_order"},
                            {"block_id": 1, "wish": "cancel", "remark_type": "change_order"}]}}""",
                    )
            }
        }

        "a case has what a step was answered: a record, or a set" {
            gateway.answering = { """{"remark_type": "hold"}""" }
            served { b ->
                b.answers(b.ask("ask_kind", more = DRY).also { b.rig.sealed(it) }) shouldBe
                    json("""{"typed": {"rows": [{"remark_type": "hold"}]}, "release": {"outcome": null}}""")
            }
            gateway.answering = { """{"rows": [{"part": "wait", "remark_type": "hold"}]}""" }
            WorkflowRig.reset()
            served { b ->
                b.answers(b.ask("ask_parts", more = DRY).also { b.rig.sealed(it) }) shouldBe
                    json("""{"found": {"rows": [{"part": "wait", "remark_type": "hold"}]}}""")
            }
        }

        "a case has a record whose column has the name that a set's reference has" {
            gateway.answering = { """{"remark_type": "hold"}""" }
            served { b ->
                val run = b.ask("ask_kind", more = DRY).also { b.rig.sealed(it) }
                ledger("UPDATE automation.effects SET output = '{\"ref\": \"A-17\"}' WHERE step_path = 'typed'")
                b.answers(run).getValue("typed") shouldBe json("""{"rows": [{"ref": "A-17"}]}""")
            }
        }

        "a process is killed during the call: the next one asks again, and the result is the normal one" {
            val held = Files.createTempDirectory("killed-llm-step")
            gateway.stays(Duration.ofMinutes(2))
            gateway.answering = { """{"rows": [{"part": "wait", "remark_type": "hold"}]}""" }
            served(KilledTyping.performers(gateway.client, held), start = false) { b ->
                val run = b.ask("ask_parts")
                HeldProcess(held, gateway.url, KilledTyping::class.java).use { process ->
                    process.awaiting("the call has left") { gateway.asked.firstOrNull() }
                    process.kill()
                }
                b.rig.engine.start()
                b.rig.sealed(run).getValue("returned") shouldBe json("""{"part": "wait", "kind": "hold"}""")
                b.rig.journal(run).first() shouldBe "found finished ok - 2"
                gateway.asked shouldHaveSize 2
            }
        }
    }) {
    internal companion object {
        const val DRY = """, "dryRun": true"""

        /** Stands for what a customer wrote and a model answered. */
        const val SECRET = "zq-marked-text"

        fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
    }
}
