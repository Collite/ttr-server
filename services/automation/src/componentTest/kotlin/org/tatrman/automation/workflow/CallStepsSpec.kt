// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.journal.exec
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.runner.ArrowTables
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.CallOutcome
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorQuery
import org.tatrman.automation.runner.DoorRead
import org.tatrman.automation.runner.QueryAnswer
import org.tatrman.automation.runner.QueryDoor
import org.tatrman.automation.runner.QueryRun
import org.tatrman.automation.runner.ReadResult
import org.tatrman.automation.runner.Table
import org.tatrman.automation.staging.BoundedStagingStore
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.automation.staging.StagingStore
import org.tatrman.query.v1.RunRequest
import java.io.IOException
import java.net.ConnectException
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
            door: Door,
            routes: Set<String> = setOf("hero/erp", "hero/automation"),
            store: StagingStore = staging,
            block: (BundleReplica) -> Unit,
        ) {
            val queries = QueryCall(door, routes, store, 100)
            val performers = ServicePerformers(queries, CallDefaults())

            fun ledger(sql: String) = LedgerTestDb.ready().getDataSource().readCommitted { it.exec(sql) }
            // Every run is, as admission leaves it, one of a deployment that runs as its caller.
            ledger(
                "CREATE OR REPLACE FUNCTION automation.as_caller() RETURNS trigger LANGUAGE plpgsql AS " +
                    "'BEGIN NEW.deployment := ''release_blocked_order''; NEW.mode := ''caller''; RETURN NEW; END'",
            )
            ledger(
                "CREATE OR REPLACE TRIGGER as_caller BEFORE INSERT ON automation.runs " +
                    "FOR EACH ROW EXECUTE FUNCTION automation.as_caller()",
            )
            try {
                BundleReplica("r0", { WorkflowBundles.checkout(dir) }, performers).use {
                    it.refresh()
                    it.rig.engine.start()
                    block(it)
                }
            } finally {
                // After the engine is closed: a step in flight would wait for the table behind this, and this for the step.
                ledger("DROP FUNCTION automation.as_caller() CASCADE")
            }
        }

        fun BundleReplica.ask(): UUID {
            val body = """{"workflow": "trailing_names", "requestId": "one", "key": {"order": 44442}}"""
            return rig.runs.request(WorkflowRig.CALLER, body).id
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

        /** The caller reads [message], the operator the text with the host in it. */
        fun BundleReplica.failsWith(message: String) {
            val run = ask()
            val result = rig.sealed(run)
            result.getValue("failure").jsonObject.text("message") shouldBe message
            "$result" shouldNotContain HOST
            rig
                .rows("SELECT error FROM automation.effects WHERE run_id = ? AND step_path = 'a_'", run) {
                    it.getString(1)
                }.single() shouldContain HOST
            rig.protocol(run).last().text("error") shouldContain HOST
        }

        "a caller reads the code and the service's sentence, never the text from outside" {
            for ((code, message) in listOf(
                "PERMISSION_DENIED" to "PERMISSION_DENIED: the policy does not allow it",
                "no_such_code" to "no_such_code: the call failed with a code this service has no sentence for",
            )) {
                WorkflowRig.reset()
                served(QueryStandIn { refuse(code, "$HOST said no") }) { it.failsWith(message) }
            }
        }

        "a world with two storages fails the step without their names" {
            val routes = setOf("hero/$HOST", "hero/dwh")
            served(QueryStandIn { BLOCKS }, routes) {
                it.failsWith("storage-unmapped: it is not set up which storage this call goes to")
            }
        }

        "a staging store that refuses is told by its code, and a set that is too large by its size" {
            val full =
                object : StagingStore by staging {
                    override fun putIfAbsent(
                        path: String,
                        bytes: ByteArray,
                    ): Boolean = throw IOException("$HOST is full")
                }
            served(QueryStandIn { BLOCKS }, store = BoundedStagingStore(full, 1_000_000)) {
                it.failsWith("staging-failed: the answer could not be kept in the staging store")
            }
            WorkflowRig.reset()
            served(QueryStandIn { BLOCKS }, store = BoundedStagingStore(full, 10)) { b ->
                val failure =
                    b.rig
                        .sealed(b.ask())
                        .getValue("failure")
                        .jsonObject
                failure.text("message") shouldEndWith "bytes, and at most 10 are allowed"
            }
        }

        "a staging store that fails until the deadline is named by its code" {
            val away =
                object : StagingStore by staging {
                    override fun putIfAbsent(
                        path: String,
                        bytes: ByteArray,
                    ): Boolean = error("$HOST is away")
                }
            served(QueryStandIn { BLOCKS }, store = away) { b ->
                val run = b.ask()
                await("the store has failed") {
                    b.rig
                        .rows(
                            "SELECT failure_code FROM automation.effects WHERE error IS NOT NULL",
                        ) { it.getString(1) }
                        .firstOrNull()
                } shouldBe "staging-failed"
                b.rig.due(run)
                val result = b.rig.sealed(run)
                result.getValue("failure").jsonObject.text("message") shouldBe
                    "the run's deadline passed; step a_ kept failing: staging-failed"
                "$result" shouldNotContain HOST
            }
        }

        "an identity provider that cannot be reached is told by its code" {
            val query =
                object : QueryRun {
                    override fun run(request: RunRequest) = error("not asked")
                }
            val tokens = ServiceTokens(mapOf("DECIDER" to "id:secret"), fetch = { throw ConnectException(HOST) })
            val real = QueryDoor(query, mapOf("hero/erp" to "hero_world"), tokens)
            val named =
                object : Door by real {
                    // The run is asked for as its caller, who has no token to fetch.
                    override suspend fun query(query: DoorQuery) =
                        real.query(query.copy(identity = query.identity.copy(credential = "DECIDER")))
                }
            served(named) { b ->
                val result = b.rig.sealed(b.ask())
                result.getValue("failure").jsonObject.text("message") shouldBe
                    "identity-unavailable: the identity provider could not be reached"
                "$result" shouldNotContain HOST
            }
        }

        "a workflow reads the same reason of a refused write as the caller" {
            val said = "PERMISSION_DENIED: the policy does not allow it"
            dir.resolve(WorkflowBundles.manifest("trailing_names")).let {
                it.writeText(
                    it
                        .readText()
                        .replace("\"write\": false", "\"write\": true")
                        .replace("CAST(7 AS BIGINT)", "CASE :w WHEN '$said' THEN 1 ELSE 0 END")
                        .replace(
                            Regex("(\"expr\": .*\\s*\"in\": )\\{\\s*\\}"),
                            "$1{\"w\": {\"ref\": \"a_.reason\", \"set\": false}}",
                        ),
                )
            }
            val refusing =
                object : Performers by ValuePerformers {
                    // The write also answers a set, and without a row in it. What became of the write is no part of that.
                    override val sets = LocalStagingStore(Files.createTempDirectory("refused-write"))

                    override fun within(bundle: Bundle) = this

                    override fun of(kind: String) =
                        if (kind == "call") {
                            Performer { _, _, _ ->
                                val sent =
                                    Outcomes(
                                        emptyMap(),
                                        null,
                                    ).sent(CallOutcome.Refused("rule 7", HOST)) { it.nothing() }
                                // The step goes on here, so that a later one can read the reason.
                                ((sent as Sent.Final).answer as StepAnswer.Wrote).copy(failure = null)
                            }
                        } else {
                            ValuePerformers.of(kind)
                        }
                }
            BundleReplica("r0", { WorkflowBundles.checkout(dir) }, refusing).use { b ->
                b.refresh()
                b.rig.engine.start()
                val body = """{"workflow": "trailing_names", "requestId": "one", "key": {"order": 1}}"""
                val result =
                    b.rig.sealed(
                        b.rig.runs
                            .request(WorkflowRig.CALLER, body)
                            .id,
                    )
                result.getValue("returned").jsonObject.text("blocks") shouldBe "1"
                "$result" shouldNotContain HOST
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
                failure.text("message") shouldBe "PERMISSION_DENIED: the policy does not allow it"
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

/** Stands for what the installation has set up, and no caller may read. */
private const val HOST = "db1.internal"

private fun Map<String, Any?>.nothing() = JsonObject(mapValues { JsonNull })

private fun refuse(
    code: String,
    text: String = "no",
): Nothing = throw AutomationException(ErrorCode.DOOR_REFUSED, text, buildJsonObject { put("code", code) })
