// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.query.ModelQueries
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorQuery
import org.tatrman.automation.runner.IDENTITY_UNAVAILABLE
import org.tatrman.automation.runner.MESSAGE_TOO_LARGE
import org.tatrman.automation.runner.QueryAnswer
import org.tatrman.automation.staging.StagingRefused
import org.tatrman.automation.staging.StagingStore
import org.tatrman.ttr.metadata.model.AutomationOperation
import org.tatrman.ttr.metadata.model.AutomationSchema
import org.tatrman.ttr.metadata.model.Model
import java.time.Duration
import java.util.UUID

private val AutomationOperation.fullName: String
    get() = listOf(qname.`package`, qname.name).filter { it.isNotEmpty() }.joinToString(".")

/** Every `def operation` that answers to [name]: with its package one, else all of the simple name. */
internal fun Model.operations(name: String?): List<AutomationOperation> {
    val all = schemas.values.filterIsInstance<AutomationSchema>().flatMap { it.operations }
    return all.filter { it.fullName == name }.ifEmpty { all.filter { it.qname.name == name } }
}

/** Why it is not clear which operation [name] is; null when it is clear, or there is none. */
internal fun Model.ambiguous(name: String?): String? =
    operations(name).takeIf { it.size > 1 }?.let { found ->
        "operation $name is ambiguous: ${found.map { it.fullName }.sorted()}"
    }

/** The `def operation` that a call names; null when the model has none, or more than one. */
internal fun Bundle.operation(name: String?): AutomationOperation? = model.operations(name).singleOrNull()

/** The staging store did not take a set, and may the next time: the engine enters the step again. */
internal class StagingFailed(
    cause: Exception,
) : Exception(cause.message ?: cause.javaClass.simpleName, cause)

/** Where a call reads, and as whom. */
class CallScope(
    val run: UUID,
    val world: String,
    val identity: RunIdentity,
    /** The user whose policy is asked before each write; null when nobody else's than [identity]'s is. */
    val gate: RunIdentity? = null,
    /** True when [identity] is the user on whose behalf the run is. */
    val forUser: Boolean = false,
)

/** Sends a call whose operation is a `def query`: a read, through the door, of a set that is staged whole or not at all. */
class QueryCall(
    private val door: Door,
    /** `<world>/<storage>` of every route the door has. */
    private val routes: Set<String>,
    internal val staging: StagingStore,
    private val maxRows: Int,
) {
    /** [inputs] have the names of the operation's request. */
    fun send(
        bundle: Bundle,
        operation: AutomationOperation,
        step: WorkflowStep,
        /** Where the step stands in the run. */
        path: String,
        scope: CallScope,
        inputs: Map<String, BoundValue>,
        attempt: Int,
        rest: Duration,
    ): Sent {
        return try {
            inputs.forEach { (name, value) -> exactAtDoor(name, value) }
            val query = ModelQueries.named(bundle, checkNotNull(operation.query) { "it names no query" })
            val answer =
                runBlocking {
                    door.query(
                        DoorQuery(
                            scope.run,
                            path,
                            scope.world,
                            storage(scope.world),
                            query.sourceText,
                            inputs,
                            scope.identity,
                            bundle.modelFp,
                            maxRows,
                            rest,
                        ),
                    )
                }
            Sent.Final(staged(step, path, scope.run, attempt, answer))
        } catch (e: ValueException) {
            failed("the step $path: ${e.message}", e.code)
        } catch (e: StagingRefused) {
            val code = if (e.tooLarge) FailureCode.OWN else FailureCode.of(FailureTexts.STAGING_FAILED)
            failed("the answer of the step $path cannot be staged: ${e.whole}", code)
        } catch (e: AutomationException) {
            val code = ((e.detail as? JsonObject)?.get("code") as? JsonPrimitive)?.contentOrNull
            if (code == MESSAGE_TOO_LARGE) {
                // This text names the size, and is the service's own.
                return failed("the step $path was not answered: ${e.message}", FailureCode.OWN)
            }
            val reason = listOfNotNull(code, e.message).joinToString(": ")
            val answer = StepAnswer.Failed("the step $path was not answered: $reason", FailureCode.of(code))
            if (passing(code)) Sent.Again(answer) else Sent.Final(answer)
        }
    }

    private fun failed(
        message: String,
        code: FailureCode,
    ) = Sent.Final(StepAnswer.Failed(message, code))

    /** The one route of the world that is not the service's own. Never a guess between two. */
    private fun storage(world: String): String {
        val routed = routes.filter { it.startsWith("$world/") }.map { it.substringAfter('/') }
        return routed.filterNot { it.startsWith("automation") }.singleOrNull()
            ?: throw ValueException(
                "which storage to read is not clear: the world $world routes ${routed.sorted()}",
                FailureCode.of(FailureTexts.STORAGE_UNMAPPED),
            )
    }

    private fun staged(
        step: WorkflowStep,
        path: String,
        run: UUID,
        attempt: Int,
        answer: QueryAnswer,
    ): StepAnswer {
        if (answer.truncated) {
            throw ValueException(
                "its answer was cut: a set of more than $maxRows rows (query.maxLimit) cannot be read",
                FailureCode.OWN,
            )
        }
        val set = StagedSets.stage(staging, step, run, path, attempt, answer.table)
        return StepAnswer.Done(set, JsonObject(mapOf("rows" to set.getValue("rows"))))
    }

    internal companion object {
        /**
         * What may be gone by the next send: `query` was not reached (a status), the worker was lost or none is there yet
         * (what `dispatch` answers), a service behind `query` or the identity provider was not reached. `query_failed` is
         * what `query` says of every other fault: `dispatch` not reached, but also a statement that fails each time.
         */
        private val PASSING =
            setOf(
                "UNAVAILABLE",
                "ABORTED",
                "DEADLINE_EXCEEDED",
                "deadline-exceeded",
                "query_failed",
                "worker_stream_failed",
                "no_worker_for_connection",
                "no_stateful_worker_available",
                IDENTITY_UNAVAILABLE,
            )

        fun passing(code: String?) = code != null && (code in PASSING || code.endsWith("_unavailable"))
    }
}
