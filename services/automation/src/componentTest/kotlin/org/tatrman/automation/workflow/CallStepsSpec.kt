// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.runner.ArrowTables
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorQuery
import org.tatrman.automation.runner.DoorRead
import org.tatrman.automation.runner.QueryAnswer
import org.tatrman.automation.runner.ReadResult
import org.tatrman.automation.runner.Table
import org.tatrman.automation.staging.LocalStagingStore
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** A compiled workflow whose step is a query, from the request's key to the staged set and the run's result. */
class CallStepsSpec :
    StringSpec({
        lateinit var dir: Path
        lateinit var staging: LocalStagingStore
        beforeEach {
            WorkflowRig.reset()
            dir = WorkflowBundles.compiled()
            staging = LocalStagingStore(Files.createTempDirectory("call-steps"))
            // The step after the call counts the set, which no step can read yet: here it is a constant.
            dir.resolve(WorkflowBundles.manifest("trailing_names")).let {
                val before = it.readText()
                val after =
                    before
                        .replace(Regex("\"expr\": \"CAST\\(\\(SELECT.*\""), "\"expr\": \"CAST(7 AS BIGINT)\"")
                        .replace(Regex("\"a_\": \\{\\s*\"ref\": \"a_\",\\s*\"set\": true\\s*\\}"), "")
                check(before != after && "SELECT" !in after) { "the compiled text changed" }
                it.writeText(after)
            }
        }
        afterEach { dir.toFile().deleteRecursively() }

        fun served(
            door: QueryStandIn,
            block: (BundleReplica) -> Unit,
        ) {
            val queries = QueryCall(door, setOf("hero/erp", "hero/automation"), staging, 100)
            val performers = ServicePerformers(queries, CallDefaults())
            BundleReplica("r0", { WorkflowBundles.checkout(dir) }, performers).use {
                it.refresh()
                it.rig.engine.start()
                block(it)
            }
        }

        /** The run as admission leaves it for a deployment that runs as its caller. */
        fun BundleReplica.ask(): UUID {
            rig.execute(
                "CREATE OR REPLACE FUNCTION automation.as_caller() RETURNS trigger LANGUAGE plpgsql AS " +
                    "'BEGIN NEW.deployment := ''release_blocked_order''; NEW.mode := ''caller''; RETURN NEW; END'",
            )
            rig.execute(
                "CREATE OR REPLACE TRIGGER as_caller BEFORE INSERT ON automation.runs " +
                    "FOR EACH ROW EXECUTE FUNCTION automation.as_caller()",
            )
            try {
                val body = """{"workflow": "trailing_names", "requestId": "one", "key": {"order": 44442}}"""
                return rig.runs.request(WorkflowRig.CALLER, body).id
            } finally {
                rig.execute("DROP TRIGGER as_caller ON automation.runs")
                rig.execute("DROP FUNCTION automation.as_caller()")
            }
        }

        fun BundleReplica.output(run: UUID): JsonObject =
            rig
                .rows("SELECT output::text FROM automation.effects WHERE run_id = ? AND step_path = 'a_'", run) {
                    Json.parseToJsonElement(it.getString(1)).jsonObject
                }.single()

        "the set is staged, the journal has its reference and its count, and the run goes on" {
            val door = QueryStandIn { BLOCKS }
            served(door) { b ->
                val run = b.ask()
                val result = b.rig.sealed(run)
                result.text("status") shouldBe "done"
                val asked = door.asked.single()
                asked.bindings shouldBe mapOf("order_number" to BoundValue("int", 44442L))
                val caller = WorkflowRig.CALLER
                asked.identity.principal shouldBe caller.principal
                asked.identity.runAs shouldBe RunAsRef.Caller
                asked.identity.caller.roles shouldBe caller.roles
                asked.identity.caller.token shouldBe ""
                val output = b.output(run)
                output.text("rows") shouldBe "2"
                ArrowTables.decode(listOf(staging.get(output.text("ref")))).rows shouldBe
                    listOf(listOf(1L, "payment"), listOf(2L, "stock"))
                b.rig.journal(run).first() shouldBe "a_ finished ok - 1"
            }
        }

        "a read that was not answered is sent again, and the set is that of the last send" {
            var left = 2
            val door = QueryStandIn { if (left-- > 0) refuse("UNAVAILABLE") else BLOCKS }
            served(door) { b ->
                val run = b.ask()
                b.rig.sealed(run).text("status") shouldBe "done"
                door.asked.size shouldBe 3
                b.output(run).text("ref") shouldBe "runs/$run/steps/a_.3.arrow"
                b.rig.journal(run).first() shouldBe "a_ finished ok - 3"
            }
        }

        "a later step reads what became of a write, also when a dry run skipped it" {
            val effect = """{"ref": "a_.effect", "set": false}"""
            dir.resolve(WorkflowBundles.manifest("trailing_names")).let {
                it.writeText(
                    it
                        .readText()
                        .replace("\"write\": false", "\"write\": true")
                        .replace("CAST(7 AS BIGINT)", "CASE :w WHEN 'refused' THEN 1 WHEN 'skipped' THEN 2 END")
                        .replace(Regex("(\"expr\": .*\\s*\"in\": )\\{\\s*\\}"), "$1{\"w\": $effect}"),
                )
            }
            val refusing =
                object : Performers by ValuePerformers {
                    override fun within(bundle: Bundle) = this

                    override fun of(kind: String) =
                        if (kind == "call") {
                            Performer { _, _, _ -> StepAnswer.Wrote("refused", JsonObject(emptyMap())) }
                        } else {
                            ValuePerformers.of(kind)
                        }
                }
            BundleReplica("r0", { WorkflowBundles.checkout(dir) }, refusing).use { b ->
                b.refresh()
                b.rig.engine.start()
                for ((dry, read) in listOf(false to "1", true to "2")) {
                    val body =
                        """{"workflow": "trailing_names", "requestId": "$dry", "key": {"order": 1}, "dryRun": $dry}"""
                    val run = b.rig.runs.request(WorkflowRig.CALLER, body)
                    val result = b.rig.sealed(run.id)
                    val returned = result.getValue("returned").jsonObject
                    returned.text("blocks") shouldBe read
                }
            }
        }

        "a read that is refused fails the run, and leaves no effect" {
            val door = QueryStandIn { refuse("PERMISSION_DENIED") }
            served(door) { b ->
                val run = b.ask()
                val result = b.rig.sealed(run)
                result.text("status") shouldBe "failed"
                val failure = result.getValue("failure").jsonObject
                failure.text("step") shouldBe "a_"
                failure.text("message") shouldBe "the step a_ was not answered: PERMISSION_DENIED: no"
                door.asked.size shouldBe 1
                b.rig.journal(run) shouldContainExactly listOf("a_ failed failed - 1")
            }
        }
    })

private val BLOCKS =
    Table(
        listOf(ManifestColumn("block_id", "int"), ManifestColumn("block_type", "text")),
        listOf(listOf(1L, "payment"), listOf(2L, "stock")),
    )

private class QueryStandIn(
    private val answer: () -> Table,
) : Door {
    val asked = mutableListOf<DoorQuery>()

    override suspend fun read(read: DoorRead): ReadResult = error("not asked")

    override suspend fun query(query: DoorQuery): QueryAnswer {
        asked += query
        return QueryAnswer(answer(), false, emptySet(), "hero_world")
    }
}

private fun refuse(code: String): Nothing =
    throw AutomationException(ErrorCode.DOOR_REFUSED, "no", buildJsonObject { put("code", code) })
