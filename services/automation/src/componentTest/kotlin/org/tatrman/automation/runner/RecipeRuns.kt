// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.util.getOrFail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.apply.ApplyPlanner
import org.tatrman.automation.bundle.ApprovalReader
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.PreviewAccess
import org.tatrman.automation.config.AutomationConfig
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.caller
import org.tatrman.automation.ledger.IllegalRunTransition
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.ledger.Watermark
import org.tatrman.automation.ledger.WetRunClose
import org.tatrman.automation.obs.NativeStepTelemetry
import org.tatrman.automation.protocol.ProtocolRecorder
import org.tatrman.automation.staging.Staging
import org.tatrman.automation.staging.StagingStore
import org.tatrman.automation.writer.RowOutcome
import java.time.Clock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Drives a recipe's run for the specs, as no caller of the service can: the service's own [Open], [PartRunner],
 * [ApplyPlanner] and [Ledger], joined in this process. It has no deadline watch, no queue and no writer; closing a run
 * that is no preview records its rows as applied and sends none.
 */
internal class RecipeRuns(
    config: AutomationConfig,
    served: () -> Bundle?,
    approvals: ApprovalReader,
    tokens: ServiceTokens,
    private val ledger: Ledger,
    scope: CoroutineScope,
    clock: Clock,
    query: QueryRun,
    store: StagingStore,
    previewBundle: ((String, Caller) -> PreviewAccess)? = null,
    foreignWorker: ForeignDryWorker? = null,
    nativeTelemetry: NativeStepTelemetry? = null,
) {
    private val runners = ConcurrentHashMap<UUID, PartRunner>()
    private val refused = ConcurrentHashMap<UUID, Exception>()
    val protocol = ProtocolRecorder(ledger)
    val status = RunStatusReader(ledger)
    val sessions = Sessions()
    val closer = Closer()

    private val door = QueryDoor(query, config.door.routes.toMap(), tokens, config.door.writeRoutes)
    private val staging = Staging(store, protocol)
    private val planner = ApplyPlanner(clock, config.worldZones)
    private val policy =
        Open(
            served,
            approvals,
            tokens,
            ledger::claimRun,
            { ledger.findRun(it)?.protocolRef },
            { config.paused },
            config.budgets.syncDefault,
            config.budgets.batchDefault,
            clock,
            config.budgets.detailLimit,
            config.door.routes.keys
                .toSet(),
            Watermark::lastTo,
            config.engine.clientId,
            previewBundle,
            foreignWorkerAvailable = foreignWorker != null,
        )
    private val runner = { context: RunContext ->
        PartRunner(
            context,
            door,
            staging,
            scope,
            ledger::completeEvaluation,
            recordRead = protocol::part,
            preview = { planner.plan(planner.preview(it)) },
            recordPreview = ledger::completeEvaluation,
            foreignWorker = foreignWorker,
            clock = clock,
            nativeTelemetry = nativeTelemetry,
        )
    }

    inner class Sessions {
        suspend fun open(
            recipe: String,
            request: OpenRequest,
            caller: Caller,
        ): OpenResult =
            withContext(Dispatchers.IO) {
                policy.open(recipe, request, caller).also { opened ->
                    opened.context?.let { runners[it.id] = runner(it) }
                }
            }

        suspend fun evaluate(
            id: UUID,
            caller: Caller,
        ): EvaluationResult =
            running(id, caller) {
                withContext(Dispatchers.IO) { ledger.startEvaluation(id) }
                it.evaluate()
            }

        suspend fun <S, T> read(
            id: UUID,
            caller: Caller,
            select: (RunContext) -> S,
            block: suspend (PartRunner, S) -> T,
        ): T = running(id, caller) { block(it, select(it.context)) }

        /** A refusal ends the run, as it is recorded in the ledger. */
        private suspend fun <T> running(
            id: UUID,
            caller: Caller,
            block: suspend (PartRunner) -> T,
        ): T {
            withContext(Dispatchers.IO) { ledger.checkRunExecution(id, caller.sub) }
            refused[id]?.let { throw it }
            val runner = checkNotNull(runners[id]) { "run $id was opened by another driver" }
            return try {
                block(runner)
            } catch (e: Exception) {
                refused[id] = e
                withContext(Dispatchers.IO) { ledger.failExecution(id, e) }
                throw e
            }
        }
    }

    inner class Closer {
        suspend fun close(
            id: UUID,
            caller: Caller,
        ): CloseResult =
            withContext(Dispatchers.IO) {
                try {
                    ledger.closePreview(id, caller.sub)
                } catch (_: WetRunClose) {
                    closeApplied(id, caller)
                } catch (_: IllegalRunTransition) {
                    throw AutomationException(ErrorCode.CLOSE_NOT_READY, "the run is not evaluated")
                }.also { runners.remove(id)?.close() }
            }

        /** What a writer whose every row was applied leaves in the ledger; the rows of a held group wait. */
        private fun closeApplied(
            id: UUID,
            caller: Caller,
        ): CloseResult {
            val state = ledger.applyState(id, caller.sub)
            val sent = state.plan.rows.filter { it.group == null }
            ledger.recordApply(state.batch, sent.map { RowOutcome(it.seq, "applied") })
            return ledger.closeCommitted(id, caller.sub)
        }
    }

    fun shutdown() {
        runners.values.forEach { it.close() }
        runners.clear()
    }
}

/** The calls that drive a run, for the specs that speak HTTP; the service has none of them. */
internal fun Route.drivenRuns(runs: RecipeRuns) {
    post("/automation/recipes/{r}/runs") {
        val opened = runs.sessions.open(call.parameters.getOrFail("r"), call.receive(), call.caller())
        call.respond(HttpStatusCode.fromValue(opened.httpStatus), opened.response)
    }
    post("/automation/runs/{id}/evaluate") {
        call.respond(runs.sessions.evaluate(UUID.fromString(call.parameters.getOrFail("id")), call.caller()))
    }
    post("/automation/runs/{id}/close") {
        call.respond(runs.closer.close(UUID.fromString(call.parameters.getOrFail("id")), call.caller()))
    }
}
