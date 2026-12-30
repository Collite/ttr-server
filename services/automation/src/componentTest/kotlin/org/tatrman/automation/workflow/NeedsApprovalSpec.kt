// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.runner.CallOutcome
import org.tatrman.automation.runner.ProcedureRoute
import org.tatrman.automation.runner.StandInDoor
import org.tatrman.automation.runner.StandInDoor.Meets
import org.tatrman.automation.staging.LocalStagingStore
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Compiled workflows whose write a person has to approve: nothing is sent, and the run ends there with the values. */
class NeedsApprovalSpec :
    StringSpec({
        lateinit var dir: Path
        lateinit var door: StandInDoor
        beforeEach {
            door = StandInDoor("action_id").apply { script(Meets.Answer(CallOutcome.Returned(0, emptyMap()))) }
            WorkflowRig.reset()
            dir = WorkflowBundles.compiledNow()
        }
        afterEach { dir.toFile().deleteRecursively() }

        fun ledger(sql: String) = LedgerTestDb.ready().getDataSource().readCommitted { it.exec(sql) }

        /** The write of [workflow] as the compiler marks one that follows a template. */
        fun approvalFor(workflow: String) =
            dir.resolve(WorkflowBundles.manifest(workflow)).let {
                val before = it.readText()
                val after = before.replace("\"approval\": \"none\"", "\"approval\": \"required\"")
                check(after != before) { "$workflow has no such step" }
                it.writeText(after)
            }

        fun served(
            start: Boolean = true,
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
            val staging = LocalStagingStore(Files.createTempDirectory("needs-approval"))
            val routes = mapOf("hero/hartland_erp" to ProcedureRoute("erp-write", "erp-main"))
            val performers =
                ServicePerformers(
                    QueryCall(door, emptySet(), staging, 100),
                    CallDefaults(),
                    procedures = ProcedureCall(door, routes),
                )
            try {
                BundleReplica("r0", { WorkflowBundles.checkout(dir) }, performers, compared = false).use {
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
            workflow: String = "write_release",
            key: String = """{"block": 7}""",
            more: String = "",
        ): UUID =
            rig.runs
                .request(WorkflowRig.CALLER, """{"workflow": "$workflow", "requestId": "one", "key": $key$more}""")
                .id

        /** The operation and its values, and no word of the key that the service would have given. */
        fun proposed(step: String) =
            Json.parseToJsonElement(
                """[{"step": "$step", "operation": "release_order_block", "effect": "needs_approval",
                     "values": {"block_id": 7}}]""",
            )

        fun ends(
            result: JsonObject,
            step: String = "release",
        ) = withClue("$result") {
            result.text("status") shouldBe "done"
            result.getValue("effects") shouldBe proposed(step)
            result.containsKey("returned") shouldBe false
            "${result["failure"]}" shouldBe "null"
            door.sends.shouldBeEmpty()
        }

        "the write is not sent, and the run ends there with its operation and its values" {
            approvalFor("write_release")
            served { b ->
                val run = b.ask()
                ends(b.rig.sealed(run))
                b.rig.journal(run) shouldContainExactly
                    listOf("release needs_approval end needs_approval 0")
                b.rig
                    .protocol(run)
                    .single()
                    .getValue("inputs") shouldBe json("""{"block_id": 7}""")
                b.rig.engineIsEmpty()
            }
        }

        "a dry run shows what a person would be given, and ends there too" {
            approvalFor("write_release")
            served { b ->
                val result = b.rig.sealed(b.ask(more = """, "dryRun": true"""))
                ends(result)
                result.text("dryRun") shouldBe "true"
            }
        }

        "a pause does not hold it, for nothing leaves; a cancel and the deadline do" {
            approvalFor("write_release")
            served { b ->
                b.rig.pause.set(true, "the target is away", "olga")
                try {
                    ends(b.rig.sealed(b.ask()))
                } finally {
                    b.rig.pause.set(false, null, "olga")
                }
            }
            for ((kind, stop) in listOf<Pair<String, (BundleReplica, UUID) -> Unit>>(
                "cancelled" to { b, run -> b.rig.cancel(run) },
                "deadline" to { b, run -> b.rig.expire(run) },
            )) {
                WorkflowRig.reset()
                served(start = false) { b ->
                    val run = b.ask()
                    stop(b, run)
                    b.rig.engine.start()
                    val result = b.rig.sealed(run)
                    withClue("$result") {
                        result.getValue("failure").jsonObject.text("kind") shouldBe kind
                        result.getValue("effects") shouldBe JsonArray(emptyList())
                    }
                }
            }
        }

        "in a workflow that another one runs, it ends that one too" {
            approvalFor("write_release")
            served { b ->
                val run = b.ask("write_inside")
                ends(b.rig.sealed(run), "wrote/release")
                b.rig.journal(run).toSet() shouldBe
                    setOf("wrote finished end - 1", "wrote/release needs_approval end needs_approval 0")
                b.rig.engineIsEmpty()
            }
        }

        "values that do not fit the operation fail the step, for nobody could approve them" {
            approvalFor("write_settle")
            served { b ->
                val key =
                    """{"invoice": 7, "amount": 12.50, "paid_on": "2026-12-30", "paid_at": "2026-12-30T08:00:00Z",
                        "rate": 0.5, "partial": false}"""
                b.rig
                    .sealed(b.ask("write_settle", key))
                    .getValue("effects") shouldBe
                    Json.parseToJsonElement(
                        """[{"step": "paid", "operation": "settle_invoice", "effect": "needs_approval",
                             "values": {"invoice": 7, "amount": 12.50, "paid_on": "2026-12-30",
                                        "paid_at": "2026-12-30T08:00:00Z", "rate": 0.5, "partial": false,
                                        "note": null, "clerk": null}}]""",
                    )
            }
            // As a model that takes fewer digits than the workflow was compiled with.
            dir.resolve("automation/write_schemas.ttrm").let {
                val before = it.readText()
                val column = "def column amount { type: { type: decimal, length: 12, precision: 2 } }"
                val settle = before.substringAfter("def schema settle_in")
                it.writeText(
                    before.replace(settle, settle.replaceFirst(column, column.replace("length: 12", "length: 3"))),
                )
            }
            WorkflowRig.reset()
            served { b ->
                val key =
                    """{"invoice": 7, "amount": 12.50, "paid_on": "2026-12-30", "paid_at": "2026-12-30T08:00:00Z",
                        "rate": 0.5, "partial": false}"""
                val run = b.ask("write_settle", key)
                val result = b.rig.sealed(run)
                result
                    .getValue("failure")
                    .jsonObject
                    .text("message") shouldBe
                    "the values do not fit the operation, and nobody can approve them so: " +
                    "amount must have at most 1 digits before the point"
                result.getValue("effects") shouldBe JsonArray(emptyList())
                b.rig.journal(run) shouldContainExactly listOf("paid not_sent failed - 0")
            }
            door.sends.shouldBeEmpty()
        }
    })

private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
