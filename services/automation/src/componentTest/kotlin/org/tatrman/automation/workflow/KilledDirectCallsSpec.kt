// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.Flow
import org.tatrman.automation.bundle.Bundles
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.config.PreviewsConfig
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.journal.Pause
import org.tatrman.automation.ledger.LedgerBundles
import org.tatrman.automation.runner.ProcedureRoute
import org.tatrman.automation.runner.QueryDoor
import org.tatrman.automation.runner.QueryRun
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.automation.workflow.ProcedureStandIn.Asked
import org.tatrman.automation.workflow.ProcedureStandIn.Companion.row
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.RunRequest
import org.tatrman.worker.v1.ResultBatch
import shared.libs.db.common.DatabaseConnection
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID

/** A process is killed after the one step of a direct call has sent its write; another takes the run over. */
class KilledDirectCallsSpec :
    StringSpec({
        fun killed(
            ask: (DirectCalls, Caller) -> RunView,
            then: (BundleReplica, UUID, before: List<String>, after: List<Asked>) -> Unit,
        ) {
            WorkflowRig.reset()
            ProcedureRuns().use { runs ->
                runs.query.answers(row(0))
                runs.served(start = false) { r ->
                    r.rig.workflows
                        .all()
                        .forEach(r.rig.engine::deploy)
                    val run = ask(runs.direct(r), checkNotNull(Caller.of(runs.token()))).id
                    val dir = Files.createTempDirectory("killed-direct")
                    HeldProcess(dir, main = KilledDirectCalls::class.java).use { process ->
                        process.awaiting("the call has left") { HeldProcess.writes(dir).firstOrNull() }
                        process.kill()
                    }
                    r.rig.engine.start()
                    r.sealed(run)
                    then(r, run, HeldProcess.writes(dir), runs.query.asked)
                }
            }
        }

        "a raw call without a key is not sent again, and is not confirmed" {
            killed({ calls, caller -> calls.raw(caller, RAW) }) { r, run, before, after ->
                before shouldContainExactly listOf("-")
                after shouldBe emptyList()
                r.sealed(run).effects() shouldContainExactly
                    listOf(mapOf("effect" to "done_not_confirmed", "why" to "restart"))
            }
        }

        "a call of an operation with a key is sent again with the same key, and is confirmed" {
            killed({ calls, caller ->
                calls.call(caller, "release_order_block", """{"args": {"block_id": 7}, "requestId": "r-1"}""")
            }) { r, run, before, after ->
                before shouldContainExactly listOf("$run/call")
                after.map { it.args["action_id"] } shouldContainExactly listOf("$run/call")
                r
                    .sealed(run)
                    .effects()
                    .single()["effect"] shouldBe "done_confirmed"
                r.rig.journal(run) shouldContainExactly listOf("call finished ok done_confirmed 2")
            }
        }
    }) {
    private companion object {
        const val RAW =
            """{"world": "hero", "connection": "hartland_erp", "procedure": "erp.note_block", "args": {"block_id": 7},
                "code": "result_code", "returns": {"0": "done"}, "requestId": "r-1"}"""
    }
}

/** The process that is killed: a replica that has the served bundle from the ledger, and whose `query` never answers. */
object KilledDirectCalls {
    @JvmStatic
    fun main(args: Array<String>) {
        val (host, port, dir) = args
        val db = HeldProcess.database(host, port)
        val service = DatabaseConnection(db).also { it.init() }.getDataSource()
        val routes = mapOf("hero/hartland_erp" to ProcedureRoute("erp-write", "erp-main"))
        val door =
            QueryDoor(
                Silent(Path.of(dir)),
                emptyMap(),
                ServiceTokens(emptyMap(), { error("no token is needed") }),
                procedureRoutes = routes,
            )
        val performers =
            ServicePerformers(
                QueryCall(door, emptySet(), LocalStagingStore(Files.createTempDirectory("killed-direct")), 100),
                CallDefaults(),
                procedures = ProcedureCall(door, routes),
            )
        val bundles =
            Bundles(
                "master",
                PreviewsConfig(emptyList(), 24),
                { error("this process reads no git") },
                WorkflowBundles.loader(),
                LedgerBundles(),
                deploy = {},
            )
        val workflows = ServedWorkflows(bundles, performers)
        WorkflowEngine(db, service, workflows, WorkflowConfig("r0"), Pause(service)).start()
        Thread.sleep(Long.MAX_VALUE)
    }

    /** Notes the key of each call that reaches it, and keeps the call. */
    private class Silent(
        private val dir: Path,
    ) : QueryRun {
        override fun run(request: RunRequest): Flow<ResultBatch> {
            Files.writeString(
                dir.resolve("writes"),
                "${Asked(false, request).args["action_id"] ?: "-"}\n",
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND,
            )
            Thread.sleep(Long.MAX_VALUE)
            error("it never answers")
        }

        override suspend fun compile(request: RunRequest): CompileResponse = error("nothing is checked")
    }
}
