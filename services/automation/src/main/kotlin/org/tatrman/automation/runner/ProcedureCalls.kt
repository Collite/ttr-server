// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import org.tatrman.automation.EndOfMemory
import org.tatrman.automation.toldAsLackOfMemory
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeoutOrNull
import org.tatrman.automation.runner.CallOutcome.NoAnswer
import org.tatrman.automation.runner.CallOutcome.NotSent
import org.tatrman.automation.runner.CallOutcome.Refused
import org.tatrman.automation.runner.CallOutcome.Returned
import org.tatrman.automation.runner.CallOutcome.TargetError
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProcedureArg
import org.tatrman.plan.v1.ProcedureCall
import org.tatrman.plan.v1.ProcedureOut
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.query.v1.RunRequest
import org.tatrman.translate.v1.Language
import org.tatrman.worker.v1.ExecutionOptions
import org.tatrman.worker.v1.ResultBatch
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * One procedure call as `query` takes it, and what each answer of `query` says of it. In a message, `query` and what is
 * behind it say that nothing of the call stayed; a status after the call was issued says nothing at all.
 */
internal class ProcedureCalls(
    private val query: QueryRun,
) {
    suspend fun check(
        request: RunRequest,
        rest: Duration,
    ): CallOutcome {
        val answer =
            try {
                withTimeoutOrNull(rest.toMillis()) { query.compile(request) }
            } catch (e: Exception) {
                // Told first: the caller may be gone.
                val memory = e.toldAsLackOfMemory()
                currentCoroutineContext().ensureActive()
                if (memory) return NotSent(NO_MEMORY_FOR_ANSWER, true, OUT_OF_MEMORY)
                val status = e.status() ?: return NotSent("the answer could not be read", true, UNREADABLE)
                return denied(status) ?: NotSent(status.text(), true, status.code.name)
            } ?: return late()
        answer.messagesList.firstOrNull { it.severity == Severity.ERROR }?.let { return notSent(it) }
        if (!answer.hasPlan()) return NotSent("neither a plan nor an error came back", false, "procedure_not_decided")
        return Returned(null, emptyMap())
    }

    suspend fun run(
        request: RunRequest,
        outs: List<NamedType>,
        rest: Duration,
    ): CallOutcome {
        var said: ResponseMessage? = null
        val batches =
            try {
                withTimeoutOrNull(rest.toMillis()) {
                    query
                        .run(request)
                        .takeWhile { batch ->
                            said = batch.messagesList.firstOrNull { it.severity == Severity.ERROR }
                            said == null
                        }.toList()
                }
            } catch (e: Exception) {
                // Told first: the caller may be gone.
                val memory = e.toldAsLackOfMemory()
                currentCoroutineContext().ensureActive()
                if (memory) return NoAnswer(NO_MEMORY_FOR_ANSWER)
                val status = e.status() ?: return NoAnswer("the answer could not be read")
                return denied(status) ?: NoAnswer(status.text())
            }
        said?.let { return if (it.code == RAISED) raised(it) else notSent(it) }
        return batches?.let { returned(it, outs) } ?: NoAnswer("no answer came in time")
    }

    private fun raised(message: ResponseMessage) =
        TargetError(message.targetCode.ifEmpty { null }, message.humanMessage)

    private fun notSent(message: ResponseMessage): CallOutcome {
        val text = "${message.code}: ${message.humanMessage}"
        return if (message.code in UNKNOWN) NoAnswer(text) else NotSent(text, message.code in PASSING, message.code)
    }

    private fun denied(status: Status): Refused? =
        status
            .takeIf { it.code == Status.Code.PERMISSION_DENIED }
            ?.let { Refused("policy", it.description ?: "the policy said no", it.code.name) }

    /** The code is the first column, whatever its name; the outputs follow in the order they were asked for in. */
    private fun returned(
        batches: List<ResultBatch>,
        outs: List<NamedType>,
    ): CallOutcome {
        val streams = batches.filterNot { it.arrowIpc.isEmpty }.map { it.arrowIpc.toByteArray() }
        val table =
            try {
                ArrowTables.decode(streams)
            } catch (e: Exception) {
                EndOfMemory.tell(e)
                return NoAnswer("the answer could not be read")
            }
        val row = table.rows.singleOrNull() ?: return NoAnswer("the answer has ${table.rows.size} rows")
        if (table.columns.drop(1).map { it.name } != outs.map { it.name }) {
            return NoAnswer("the answer has other columns than the call asked for")
        }
        val code = (row.first() as? Long)?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }
        if (code == null) return NoAnswer("the answer has no code")
        return Returned(code.toInt(), outs.map { it.name }.zip(row.drop(1)).toMap())
    }

    private fun Throwable.status(): Status? =
        when (this) {
            is StatusException -> status
            is StatusRuntimeException -> status
            else -> null
        }

    private fun Status.text() = "$code: ${description ?: "no reason was given"}"

    companion object {
        private const val RAISED = "procedure_failed"
        private const val UNREADABLE = "invalid-result"

        /** What may be gone by the next try. Every other message says no to the call as it is. */
        private val PASSING =
            setOf(
                "no_procedure_worker",
                "procedure_not_started",
                "validator_unavailable",
                "translator_unavailable",
                "role_source_unavailable",
                "query_unavailable",
            )

        /** What a `query` or a `dispatch` that does not know procedure calls says when it lost the worker's answer. */
        private val UNKNOWN = setOf("query_failed", "worker_stream_failed")

        /** Nothing was issued, or only a check: there was no time left for it. */
        fun late() = NotSent("no time was left for it", true, "deadline-exceeded")

        fun request(
            call: DoorCall,
            route: ProcedureRoute,
            roles: List<String>,
            rest: Duration,
        ): RunRequest {
            val node =
                ProcedureCall
                    .newBuilder()
                    .setConnection(route.connection)
                    .setProcedure(call.procedure)
                    .addAllArgs(
                        call.args.map {
                            ProcedureArg
                                .newBuilder()
                                .setName(it.name)
                                .setValue(literal(it))
                                .build()
                        },
                    ).addAllOuts(
                        call.outs.map {
                            ProcedureOut
                                .newBuilder()
                                .setName(it.name)
                                .setType(it.type)
                                .build()
                        },
                    ).setCodeOut(call.codeOut.orEmpty())
            return RunRequest
                .newBuilder()
                .setSource(
                    PlanNode
                        .newBuilder()
                        .setProcedureCall(node)
                        .build()
                        .toByteArray()
                        .toString(Charsets.ISO_8859_1),
                ).setSourceLanguage(Language.REL_NODE)
                .setSourceSchema(SchemaCode.DB)
                .setContext(
                    PipelineContext
                        .newBuilder()
                        .setCorrelationId(call.correlationId)
                        .setUserId(call.identity.principal)
                        .addAllAuthRoles(roles),
                ).setWorld(route.world)
                // The database gives up before the caller does, so that its own answer still arrives.
                .setExecutionOptions(ExecutionOptions.newBuilder().setTimeoutSeconds(maxOf(1, rest.toSeconds() - 1)))
                .build()
        }

        private fun literal(arg: NamedValue): Literal {
            val tag =
                when (arg.type.lowercase()) {
                    "int", "integer", "bigint" -> "int"
                    "float", "double" -> "float"
                    "bool", "boolean" -> "bool"
                    "date", "datetime", "timestamp", "timestamptz" -> "datetime"
                    // A decimal too: a float would round it.
                    else -> "text"
                }
            val literal = Literal.newBuilder().setType(tag)
            val value = arg.value ?: return literal.setIsNull(true).build()
            return when (tag) {
                "int" -> literal.setIntValue((value as Number).toLong())
                "float" -> literal.setFloatValue((value as Number).toDouble())
                "bool" -> literal.setBoolValue(value as Boolean)
                "datetime" -> literal.setDatetimeValue(moment(value))
                else -> literal.setStringValue((value as? BigDecimal)?.toPlainString() ?: value.toString())
            }.build()
        }

        /** A time without a zone is in UTC, and says so: the database's own zone must not move it. */
        private fun moment(value: Any): String =
            when (value) {
                is LocalDateTime -> moment(value.atOffset(ZoneOffset.UTC))
                is OffsetDateTime -> DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(value)
                else -> value.toString()
            }
    }
}
