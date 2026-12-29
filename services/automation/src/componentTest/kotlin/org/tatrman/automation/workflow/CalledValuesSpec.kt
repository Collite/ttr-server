// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.BundleSource
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.delivery.Sealing
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.llm.StandInGateway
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
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Compiled workflows that run other workflows, and read one value of a set, with the service's own performers. */
class CalledValuesSpec :
    StringSpec({
        lateinit var dir: Path
        lateinit var gateway: StandInGateway
        lateinit var typist: Typist
        beforeEach {
            gateway = StandInGateway().apply { answering = { """{"remark_type": "hold"}""" } }
            typist = Typist(gateway.client, 4, 500, 3)
            WorkflowRig.reset()
            dir = WorkflowBundles.compiledNow()
        }
        afterEach {
            gateway.close()
            dir.toFile().deleteRecursively()
        }

        fun ledger(sql: String) = LedgerTestDb.ready().getDataSource().readCommitted { it.exec(sql) }

        fun manifest(
            name: String,
            vararg changes: Pair<String, String>,
        ) = dir.resolve(WorkflowBundles.manifest(name)).let { file ->
            var text = file.readText()
            for ((from, to) in changes) {
                check(from in text) { "$name has no $from" }
                text = text.replace(from, to)
            }
            file.writeText(text)
        }

        /** Every run is, as admission leaves it, one of a deployment that runs as its caller. */
        fun performers(
            door: Door,
            storeOf: (StagingStore) -> StagingStore = { it },
            typist: Typist? = null,
        ): Performers {
            val staging = storeOf(LocalStagingStore(Files.createTempDirectory("called-values")))
            val routes = mapOf("hero/hartland_erp" to ProcedureRoute("erp-write", "erp-main"))
            return ServicePerformers(
                QueryCall(door, setOf("hero/erp"), staging, 100),
                CallDefaults(),
                DecideStep(
                    Decisions(door, 1_000, 1_000_000, Long.MAX_VALUE, typist = typist),
                    staging,
                    Duration.ofSeconds(60),
                ),
                ProcedureCall(door, routes),
            )
        }

        fun served(
            door: Door,
            wrap: (Performers) -> Performers = { it },
            storeOf: (StagingStore) -> StagingStore = { it },
            typist: Typist? = null,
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
            try {
                BundleReplica("r0", { WorkflowBundles.checkout(dir) }, wrap(performers(door, storeOf, typist))).use {
                    it.refresh()
                    it.rig.engine.start()
                    block(it)
                }
            } finally {
                ledger("DROP FUNCTION automation.as_caller() CASCADE")
            }
        }

        fun BundleReplica.ask(
            workflow: String,
            key: String,
            more: String = "",
        ): UUID =
            rig.runs
                .request(WorkflowRig.CALLER, """{"workflow": "$workflow", "requestId": "one", "key": $key$more}""")
                .id

        /** What the caller gets, and that nothing of what is behind the door is in it. */
        fun BundleReplica.result(run: UUID): JsonObject = rig.sealed(run).also { "$it" shouldNotContain HOST }

        fun BundleReplica.output(
            run: UUID,
            path: String,
        ): JsonObject =
            rig
                .rows("SELECT output::text FROM automation.effects WHERE run_id = ? AND step_path = ?", run, path) {
                    json(it.getString(1))
                }.single()

        fun BundleReplica.paths(run: UUID) = steps(run).map { it.substringBefore(' ') }

        fun BundleReplica.record(
            run: UUID,
            path: String,
        ) = rig.protocol(run).single { it.text("step") == path }

        fun JsonObject.failure() =
            getValue("failure").jsonObject.let { Triple(it.text("step"), it.text("kind"), it.text("message")) }

        /** [then] is done in the transaction in which the journal gets the end of the step at [path]. */
        fun BundleReplica.atTheEndOf(
            path: String,
            then: String,
            block: () -> Unit,
        ) {
            rig.execute(
                "CREATE FUNCTION automation.at_end() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN $then; RETURN NEW; END'",
            )
            rig.execute(
                "CREATE TRIGGER at_end AFTER UPDATE ON automation.effects FOR EACH ROW " +
                    "WHEN (NEW.step_path = '$path' AND NEW.state = 'finished') EXECUTE FUNCTION automation.at_end()",
            )
            try {
                block()
            } finally {
                rig.execute("DROP FUNCTION automation.at_end() CASCADE")
            }
        }

        val expired =
            "UPDATE automation.runs SET deadline = clock_timestamp() - interval ''1 second'' WHERE id = NEW.run_id"

        "a block of each type runs from its request to the words of the workflow they share" {
            val cases =
                mapOf(
                    "comment" to ("not resolved" to "the customer asks to wait"),
                    "payment" to ("not resolved" to "1 overdue invoices, 90.00 owed"),
                    "stock" to ("resolved" to "every line is in stock"),
                    // No case, so no verdict and no write: what each would have given is read as null.
                    "credit" to ("to be finished by a worker" to "no rule covers this block"),
                )
            for ((type, words) in cases) {
                WorkflowRig.reset()
                val door =
                    WholeDoor(
                        PartsDoor(
                            PAYMENT_BLOCKS to listOf(listOf(7L, 10L, "active", 3L)),
                            INVOICES to listOf(listOf(7L, 3L, 100L, "90.00".toBigDecimal())),
                            STOCK_BLOCKS to listOf(listOf(7L, 10L, "active", null)),
                            MISSING to emptyList(),
                            COMMENT_BLOCKS to listOf(listOf(7L, 10L, "active")),
                            REMARKS to listOf(listOf(7L, "please wait for my call")),
                        ),
                    ) { listOf(listOf(type, null)) }
                served(door, typist = typist) { b ->
                    val run = b.ask("release_blocked_order", """{"order": 10, "block": 7}""")
                    val result = b.result(run)
                    withClue("$type: $result") {
                        result.text("status") shouldBe "done"
                        result.getValue("returned") shouldBe
                            json("""{"outcome": "${words.first}", "message": "${words.second}"}""")
                        val written = if (type == "stock") listOf("release" to "done_confirmed") else emptyList()
                        result.getValue("effects").jsonArray.map {
                            it.jsonObject.text("step") to it.jsonObject.text("effect")
                        } shouldBe written
                        b.paths(run).takeLast(3) shouldContainExactly
                            listOf("answer", "answer/outcome", "answer/message")
                    }
                }
            }
        }

        "a request that is admitted as any other, and whose step asks an LLM, gets the words of the called workflow" {
            dir.resolve("model/worlds/hero.ttrm").let {
                val chat = """keycloak_client: "chat", delivery: poll, may_impersonate: true"""
                val desk = "def client chat { $chat, user_roles: [role.order_desk] }"
                it.writeText(it.readText().trimEnd().removeSuffix("}") + "$desk\n}\n")
            }
            val door =
                WholeDoor(
                    PartsDoor(
                        COMMENT_BLOCKS to listOf(listOf(7L, 10L, "active")),
                        REMARKS to listOf(listOf(7L, "come quickly")),
                    ),
                ) { listOf(listOf("comment", null)) }
            gateway.answering = { """{"remark_type": "release_now"}""" }
            val performers = performers(door, typist = typist)
            TestRealm().use { realm ->
                val verifier =
                    CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER))
                val source = BundleSource { WorkflowBundles.checkout(dir) }
                BundleReplica("r0", source, performers, callers = verifier) { bundles ->
                    ServedAdmission({ bundles.served }, performers, { _, _, _ -> true }, verifier, bundles::previewAt)
                }.use { b ->
                    b.refresh()
                    b.rig.engine.start()
                    val chat = checkNotNull(Caller.of(realm.service("chat", listOf(DESK))))
                    val body =
                        """{"workflow": "release_blocked_order", "requestId": "one", "key": {"order": 10, "block": 7}}"""
                    val run =
                        b.rig.runs
                            .request(chat, body, realm.person("maya", listOf(DESK)))
                            .id
                    val result =
                        await("the run is sealed") {
                            b.rig.runs
                                .read(chat, RunRef.ByRun("$run"))
                                .result
                        }
                    withClue("$result") {
                        result.getValue("returned") shouldBe
                            json("""{"outcome": "resolved", "message": "1 remarks, none asks for a change"}""")
                    }
                    gateway.asked.single().prompt shouldContain "come quickly"
                }
            }
        }

        "a workflow that another one runs reads that a dry run has skipped the write" {
            val parts =
                PartsDoor(STOCK_BLOCKS to listOf(listOf(7L, 10L, "active", null)), MISSING to emptyList())
            served(WholeDoor(parts) { listOf(listOf("stock", null)) }) { b ->
                val run = b.ask("release_blocked_order", """{"order": 10, "block": 7}""", """, "dryRun": true""")
                b
                    .result(run)
                    .getValue("returned")
                    .jsonObject
                    .text("outcome") shouldBe "dry run, nothing written"
            }
        }

        "each run of one workflow reads its own request and its own rows, two levels down" {
            val types = mapOf(1L to "payment", 2L to "stock")
            val door =
                WholeDoor { listOf(listOf(types.getValue(it.bindings.getValue("block_id").value as Long), null)) }
            served(door) { b ->
                val run = b.ask("two_blocks", """{"first": 1, "second": 2, "note": "n"}""")
                val result = b.result(run)
                withClue("$result") {
                    result.text("status") shouldBe "done"
                    result.getValue("returned") shouldBe
                        json("""{"first": "payment", "second": "stock", "note": "n"}""")
                }
                b.rig.journal(run) shouldContainExactly
                    listOf("one", "one/if_1", "one/said", "one/said/block").map { "$it finished ok - 1" } +
                    listOf("other", "other/if_1", "other/said", "other/said/block").map { "$it finished ok - 1" }
                // Not given to the workflow that asks for it: it is null there, and no failure.
                b.output(run, "one/said") shouldBe json("""{"kind": "payment", "note": null}""")
                val blocks = listOf("one/said/block", "other/said/block")
                blocks.map { b.output(run, it).text("ref") } shouldContainExactly
                    blocks.map { "runs/$run/steps/$it.1.arrow" }
                door.queries.map { it.label } shouldContainExactly blocks
                b.record(run, "one").getValue("inputs") shouldBe json("""{"block": 1, "note": "n"}""")
                b.record(run, "other/said").getValue("inputs") shouldBe json("""{"block": 2}""")
            }
        }

        "a workflow without a step takes one value of a set, and the run ends right after it" {
            served(WholeDoor { listOf(listOf("payment", "at noon")) }) { b ->
                val run = b.ask("words_passed", """{"block": 7}""")
                b.result(run).getValue("returned") shouldBe json("""{"kind": "payment", "note": "at noon"}""")
                b.rig.journal(run) shouldContainExactly listOf("block finished ok - 1", "said finished ok - 1")
                b.record(run, "said").getValue("inputs") shouldBe json("""{"kind": "payment", "note": "at noon"}""")
            }
        }

        "no row is null as an argument, in an expression, in a branch and in what is returned" {
            val door = WholeDoor { emptyList() }
            served(door) { b ->
                val result = b.result(b.ask("one_of_a_set", """{"order": 3}"""))
                result.getValue("returned") shouldBe json("""{"block": null, "kind": "none", "route": null}""")
                door.queries
                    .last()
                    .bindings
                    .getValue("block_id")
                    .value shouldBe null
            }
        }

        "one row is its value as an argument, as a key, in an expression, in a branch and in what is returned" {
            val door =
                WholeDoor(PartsDoor(BLOCKS to listOf(listOf(5L, 3L, "active"), listOf(6L, 3L, "removed")))) {
                    if (it.label == "blocks") listOf(listOf(5L, 2L)) else listOf(listOf("stock", null))
                }
            served(door) { b ->
                val result = b.result(b.ask("one_of_a_set", """{"order": 3}"""))
                withClue("$result") {
                    result.getValue("returned") shouldBe json("""{"block": 5, "kind": "stock", "route": "active"}""")
                    door.queries.map { q ->
                        q.bindings.values
                            .single()
                            .value
                    } shouldContainExactly listOf(3L, 5L)
                }
            }
        }

        "two rows fail the step that reads one value of them, and the message has the reference and the number" {
            val blocks = "blocks.block_id is to be one value, and the step blocks answered 2 rows"
            val argument = "\"ref\": \"blocks.block_id\"" to "\"ref\": \"request.order\""
            val key = "\"block_id\": \"blocks.block_id\"" to "\"block_id\": \"request.order\""
            val cases =
                listOf(
                    Triple("block", blocks, emptyList()),
                    Triple("verdict", blocks, listOf(argument)),
                    Triple("ttr_return_1", blocks, listOf(argument, key)),
                )
            for ((step, message, changes) in cases) {
                WorkflowRig.reset()
                dir.toFile().deleteRecursively()
                dir = WorkflowBundles.compiledNow()
                manifest("one_of_a_set", *changes.toTypedArray())
                val door =
                    WholeDoor(PartsDoor(BLOCKS to listOf(listOf(3L, 3L, "active")))) {
                        if (it.label ==
                            "blocks"
                        ) {
                            listOf(listOf(5L, 2L), listOf(6L, 2L))
                        } else {
                            listOf(listOf("stock", null))
                        }
                    }
                served(door) { b ->
                    b.result(b.ask("one_of_a_set", """{"order": 3}""")).failure() shouldBe Triple(step, "step", message)
                }
            }
            WorkflowRig.reset()
            val door =
                WholeDoor {
                    if (it.label ==
                        "blocks"
                    ) {
                        listOf(listOf(5L, 2L))
                    } else {
                        listOf(listOf("stock", null), listOf("a", null))
                    }
                }
            served(door) { b ->
                b.result(b.ask("one_of_a_set", """{"order": 3}""")).failure() shouldBe
                    Triple("kind", "step", "block.block_type is to be one value, and the step block answered 2 rows")
            }
        }

        "two rows behind what a workflow is given fail the step inside, by the caller's reference" {
            served(WholeDoor { listOf(listOf("payment", null), listOf("stock", null)) }) { b ->
                val run = b.ask("words_passed", """{"block": 7}""")
                b.result(run).failure() shouldBe
                    Triple(
                        "said/ttr_return_1",
                        "step",
                        "request.kind, which the step said gives as block.block_type, is to be one value, " +
                            "and the step block answered 2 rows",
                    )
                b.rig.journal(run).last() shouldBe "said failed failed - 1"
                val record = b.record(run, "said")
                record.getValue("inputs") shouldBe json("{}")
                record.getValue("unread").jsonObject.keys shouldBe setOf("kind", "note")
                record.text("failedAt") shouldBe "said/ttr_return_1"
            }
        }

        "a fail of the text ends the run where it stands, also after the deadline" {
            for (late in listOf(false, true)) {
                WorkflowRig.reset()
                served(WholeDoor { listOf(listOf("payment", null)) }) { b ->
                    lateinit var run: UUID
                    b.atTheEndOf("other/if_1", if (late) expired else "NULL") {
                        run = b.ask("two_blocks", """{"first": 1, "second": -1}""")
                        val result = b.result(run)
                        result.failure() shouldBe
                            Triple("other/ttr_fail_1", "fail", "no block has a number below zero")
                        ("returned" in result) shouldBe false
                    }
                    b.rig.journal(run).takeLast(2) shouldContainExactly
                        listOf("other failed failed - 1", "other/if_1 finished ok - 1")
                }
            }
        }

        "a fail inside that the journal has stands, also when the process died before the run ended with it" {
            served(WholeDoor { listOf(listOf("payment", null)) }) { b ->
                val run = b.ask("two_blocks", """{"first": 1, "second": -1}""")
                val said = Triple("other/ttr_fail_1", "fail", "no block has a number below zero")
                b.result(run).failure() shouldBe said
                // The journal is as such a process leaves it. After the deadline the run's timer may come first, or the end.
                for ((kind, step) in listOf("deadline" to null, "step" to "other")) {
                    b.rig.execute(
                        "UPDATE automation.runs SET sealed_at = NULL, ended_at = NULL, result = NULL, " +
                            "status = 'open', deadline = clock_timestamp() - interval '1 second' WHERE id = ?",
                        run,
                    )
                    Sealing(b.rig.db).seal(run, kind, step)
                    withClue(kind) { b.result(run).failure() shouldBe said }
                }
            }
        }

        "an error of the database while the values of a return are read is told as it is" {
            served(WholeDoor { listOf(listOf("payment", null)) }) { b ->
                val run = b.ask("words_passed", """{"block": 7}""")
                b.result(run)
                b.rig.execute("UPDATE automation.runs SET sealed_at = NULL, result = NULL WHERE id = ?", run)
                val e =
                    shouldThrow<SQLException> {
                        Sealing(b.rig.db).seal(run, null, null) { c ->
                            c.exec("SELECT * FROM automation.not_there")
                            JsonObject(emptyMap())
                        }
                    }
                e.message.orEmpty() shouldContain "not_there"
            }
        }

        "a value that is missing where the called workflow's result requires one fails at its return" {
            served(WholeDoor { emptyList() }) { b ->
                val run = b.ask("words_passed", """{"block": 7}""")
                b.result(run).failure() shouldBe
                    Triple("said/ttr_return_1", "step", "the result requires kind, and there is no value for it")
                b.record(run, "said").getValue("inputs") shouldBe json("""{"kind": null, "note": null}""")
            }
        }

        "the same after the deadline is the deadline's" {
            served(WholeDoor { emptyList() }) { b ->
                b.atTheEndOf("block", expired) {
                    val run = b.ask("words_passed", """{"block": 7}""")
                    b
                        .result(run)
                        .getValue("failure")
                        .jsonObject
                        .text("kind") shouldBe "deadline"
                }
            }
        }

        "a step that fails, one level down and two, ends the run by its own path and words" {
            for ((workflow, key, path) in listOf(
                Triple("checked_block", """{"block": 1}""", "said/block"),
                Triple("two_blocks", """{"first": 1, "second": 2}""", "one/said/block"),
            )) {
                WorkflowRig.reset()
                val door = WholeDoor { refuse("PERMISSION_DENIED", "$HOST said no") }
                served(door) { b ->
                    val run = b.ask(workflow, key)
                    b.result(run).failure() shouldBe
                        Triple(path, "step", "PERMISSION_DENIED: the policy does not allow it")
                    // Every step that runs another has failed with it, and nothing after it was performed.
                    b.rig
                        .journal(run)
                        .filterNot { "if_1" in it }
                        .map { it.substringBefore(" -") } shouldContainExactly
                        generateSequence(path) { it.substringBeforeLast('/', "").ifEmpty { null } }
                            .toList()
                            .reversed()
                            .map { "$it failed failed" }
                    door.queries.size shouldBe 1
                }
            }
        }

        "a candidate that is refused inside makes the run partial, and when all are, it fails by the decision's path" {
            val lines = LINES to listOf(listOf(1L, 5L, 1L), listOf(2L, 5L, 2L))
            for ((limits, status) in listOf(
                listOf(listOf(1L, 6L, 9L)) to "partial",
                emptyList<List<Any?>>() to "failed",
            )) {
                WorkflowRig.reset()
                served(WholeDoor(PartsDoor(lines, LIMITS to limits)) { error("nothing is queried") }) { b ->
                    val run = b.ask("lines_inside", """{"order": 3}""")
                    val result = b.result(run)
                    withClue("$result") {
                        result.text("status") shouldBe status
                        result
                            .getValue("refused")
                            .jsonArray
                            .map { it.jsonObject.text("step") }
                            .distinct() shouldBe
                            listOf("seen/verdicts")
                        if (status == "partial") {
                            result.getValue("returned") shouldBe json("""{"order": 3}""")
                        } else {
                            result.failure().let { it.first to it.second } shouldBe
                                ("seen/verdicts" to "refused_candidate")
                        }
                    }
                }
            }
        }

        "a write inside has the key of its own path, and what became of it is returned through the caller" {
            val door = WholeDoor { error("nothing is queried") }
            served(door) { b ->
                val run = b.ask("write_inside", """{"block": 7}""")
                val result = b.result(run)
                withClue("$result") {
                    result.getValue("returned") shouldBe json("""{"effect": "done_confirmed", "reason": null}""")
                    result.getValue("effects").jsonArray.map { it.jsonObject.text("step") } shouldContainExactly
                        listOf("wrote/release")
                }
                door.calls.sends.map { it.key } shouldContainExactly listOf("$run/wrote/release")
            }
        }

        "what became of a write is read as the caller gets it, also when the write is one that answers a set" {
            val said = "the block is already released"
            manifest(
                "write_release",
                "\"set\": false\n        },\n        \"timeout\"" to
                    "\"set\": true\n        },\n        \"timeout\"",
            )
            for (field in listOf("reason", "refusedBy")) {
                if (field != "reason") manifest("write_release", "release.reason" to "release.$field")
                val refused = if (field == "reason") said else "target"
                for ((code, dry, became) in listOf(
                    Triple(0, false, "done_confirmed" to null),
                    Triple(1, false, "refused" to refused),
                    Triple(0, true, "skipped" to null),
                )) {
                    WorkflowRig.reset()
                    served(WholeDoor(code = code) { error("nothing is queried") }) { b ->
                        val run = b.ask("write_release", """{"block": 7}""", """, "dryRun": $dry""")
                        val result = b.result(run)
                        withClue("$field, $became: $result") {
                            result.getValue("returned") shouldBe
                                buildJsonObject {
                                    put("effect", became.first)
                                    put("reason", became.second)
                                }
                        }
                    }
                }
            }
        }

        "the pause and a cancel inside keep their kind, with the path of the step they held" {
            val stops =
                mapOf<String, (BundleReplica, UUID) -> Unit>(
                    "paused" to { b, _ -> b.rig.pause.set(true, null, "maya") },
                    "cancelled" to { b, run -> b.rig.cancel(run) },
                )
            for ((kind, stop) in stops) {
                WorkflowRig.reset()
                val door = WholeDoor { error("nothing is queried") }
                lateinit var replica: BundleReplica

                /** Before the first entry into the write, which is the first step that is performed. */
                fun Performers.stopped(): Performers =
                    object : Performers by this {
                        override fun within(bundle: Bundle) = this@stopped.within(bundle).stopped()

                        override fun of(kind: String): Performer {
                            val own = this@stopped.of(kind)
                            return Performer { piece, step, call ->
                                stop(replica, call.run)
                                own.perform(piece, step, call)
                            }
                        }
                    }
                served(door, { it.stopped() }) { b ->
                    replica = b
                    val run = b.ask("write_inside", """{"block": 7}""")
                    b.result(run).failure().let { it.first to it.second } shouldBe ("wrote/release" to kind)
                    door.calls.sends.size shouldBe 0
                }
            }
        }

        "a set that is no longer kept fails the step that reads it, at once" {
            val door = WholeDoor { if (it.label == "blocks") listOf(listOf(5L, 2L)) else error("no value was read") }
            served(door) { b ->
                b.atTheEndOf(
                    "blocks",
                    "UPDATE automation.runs SET staging_released_at = clock_timestamp() WHERE id = NEW.run_id",
                ) {
                    val run = b.ask("one_of_a_set", """{"order": 3}""")
                    b.result(run).failure() shouldBe
                        Triple(
                            "block",
                            "step",
                            "blocks.block_id cannot be read: the rows of the step blocks are no longer kept",
                        )
                    door.queries.size shouldBe 1
                }
            }
        }

        "a set that the store says it does not have fails the step that reads it, at once" {
            val door = WholeDoor { if (it.label == "blocks") listOf(listOf(5L, 2L)) else error("no value was read") }
            val gone = { own: StagingStore ->
                object : StagingStore by own {
                    override fun get(path: String): ByteArray {
                        own.delete(path)
                        return own.get(path)
                    }
                }
            }
            served(door, storeOf = gone) { b ->
                val run = b.ask("one_of_a_set", """{"order": 3}""")
                b.result(run).failure() shouldBe
                    Triple(
                        "block",
                        "step",
                        "blocks.block_id cannot be read: the rows of the step blocks are no longer kept",
                    )
                door.queries.size shouldBe 1
            }
        }

        "a return for which the memory runs out fails once, inside and at the run's own end" {
            /** From the [first] read on. */
            fun lacking(
                first: Int,
                reads: AtomicInteger,
            ) = { own: StagingStore ->
                object : StagingStore by own {
                    override fun get(path: String): ByteArray {
                        if (reads.incrementAndGet() < first) return own.get(path)
                        throw OutOfMemoryError("Java heap space")
                    }
                }
            }
            val said = "the service ran out of memory while it performed the step"
            val inside = AtomicInteger()
            served(WholeDoor { listOf(listOf("payment", null)) }, storeOf = lacking(1, inside)) { b ->
                val run = b.ask("words_passed", """{"block": 7}""")
                b.result(run).failure() shouldBe Triple("said/ttr_return_1", "step", said)
                val silent = "the service ran out of memory"
                b.record(run, "said").getValue("unread") shouldBe json("""{"kind": "$silent", "note": "$silent"}""")
                // The return's first value, and then each of the two for the record.
                inside.get() shouldBe 3
            }
            WorkflowRig.reset()
            // An argument, an expression and a branch read a value before the return does.
            val atTheEnd = AtomicInteger()
            val door =
                WholeDoor { if (it.label == "blocks") listOf(listOf(5L, 2L)) else listOf(listOf("payment", null)) }
            served(door, storeOf = lacking(4, atTheEnd)) { b ->
                b.result(b.ask("one_of_a_set", """{"order": 3}""")).failure() shouldBe
                    Triple("ttr_return_1", "step", said)
                atTheEnd.get() shouldBe 4
            }
        }

        "a store that is away for a moment sends the step that reads a set back, and the run ends as without it" {
            val reads = AtomicInteger()
            val away = { own: StagingStore ->
                object : StagingStore by own {
                    override fun get(path: String) =
                        if (reads.incrementAndGet() == 1) error("$HOST is away") else own.get(path)
                }
            }
            val door =
                WholeDoor { if (it.label == "blocks") listOf(listOf(5L, 2L)) else listOf(listOf("payment", null)) }
            served(door, storeOf = away) { b ->
                val run = b.ask("one_of_a_set", """{"order": 3}""")
                // The engine comes back to the step when its lock has run out, after half a minute.
                b.rig.sealed(run, Duration.ofSeconds(90)).text("status") shouldBe "done"
                // The read of the set was entered twice, and what it asks for with the value left once.
                door.queries.map { it.label } shouldContainExactly listOf("blocks", "block")
            }
        }

        "a store that does not answer when only a step's record reads it: the record says so, and the run goes on" {
            // The two values for the return, and then the same for the record.
            val reads = AtomicInteger()
            val away = { own: StagingStore ->
                object : StagingStore by own {
                    override fun get(path: String) =
                        if (reads.incrementAndGet() > 2) error("$HOST is away") else own.get(path)
                }
            }
            served(WholeDoor { listOf(listOf("payment", null)) }, storeOf = away) { b ->
                val run = b.ask("words_passed", """{"block": 7}""")
                b.result(run).getValue("returned") shouldBe json("""{"kind": "payment", "note": null}""")
                val silent = "the staging store did not answer"
                b.record(run, "said").getValue("unread") shouldBe json("""{"kind": "$silent", "note": "$silent"}""")
            }
        }

        "a run that was inside a called workflow before such a step had a row goes on and ends" {
            val reading = CountDownLatch(1)
            val go = CountDownLatch(1)
            val door =
                WholeDoor {
                    reading.countDown()
                    go.await(1, TimeUnit.MINUTES)
                    listOf(listOf("payment", null))
                }
            served(door) { b ->
                try {
                    val run = b.ask("two_blocks", """{"first": 1, "second": 2}""")
                    withClue("the called workflow reads") { reading.await(20, TimeUnit.SECONDS) shouldBe true }
                    b.rig.execute("DELETE FROM automation.effects WHERE run_id = ? AND kind = 'do'", run)
                    go.countDown()
                    b.result(run).getValue("returned") shouldBe
                        json("""{"first": "payment", "second": "payment", "note": null}""")
                    b.rig.journal(run) shouldContain "one/said finished ok - 1"
                } finally {
                    go.countDown()
                }
            }
        }
    })

/** The service's door with everything behind it: rows for the queries, a recipe's parts, and a procedure that says 0. */
private class WholeDoor(
    private val parts: PartsDoor = PartsDoor(),
    /** What the procedure returns. */
    code: Int = 0,
    private val rows: (DoorQuery) -> List<List<Any?>>,
) : Door {
    val queries = CopyOnWriteArrayList<DoorQuery>()
    val calls = StandInDoor("action_id").apply { script(Meets.Answer(CallOutcome.Returned(code, emptyMap()))) }

    override suspend fun read(read: DoorRead) = parts.read(read)

    override suspend fun call(call: DoorCall) = calls.call(call)

    override suspend fun query(query: DoorQuery): QueryAnswer {
        queries += query
        val columns =
            if ("order_number" in query.bindings) {
                listOf(ManifestColumn("block_id", "int"), ManifestColumn("short_quantity", "int"))
            } else {
                listOf(ManifestColumn("block_type", "text"), ManifestColumn("remark", "text"))
            }
        return QueryAnswer(Table(columns, rows(query)), false, emptySet(), "hero_world")
    }
}

/** Stands for what the installation has set up, and no caller may read. */
private const val HOST = "db1.internal"

private const val DESK = "hartland-order-desk"

private val BLOCKS = listOf("block_id", "order_number", "state")
private val PAYMENT_BLOCKS = listOf("block_id", "order_number", "state", "customer")
private val COMMENT_BLOCKS = listOf("block_id", "order_number", "state")
private val REMARKS = listOf("block_id", "remark")
private val INVOICES = listOf("block_id", "customer", "invoice_id", "open_amount")
private val STOCK_BLOCKS = listOf("block_id", "order_number", "state", "substitute_agreed")
private val MISSING = listOf("block_id", "line_id", "short_quantity")
private val LINES = listOf("line_id", "quantity", "item")
private val LIMITS = listOf("line_id", "low", "high")

private fun refuse(
    code: String,
    text: String,
): Nothing = throw AutomationException(ErrorCode.DOOR_REFUSED, text, buildJsonObject { put("code", code) })

private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
