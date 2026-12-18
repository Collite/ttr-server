// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.obs

import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context
import io.opentelemetry.context.Scope
import io.opentelemetry.extension.kotlin.asContextElement
import kotlinx.coroutines.CancellationException
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.tatrman.automation.runner.DoorWriteFailure
import org.tatrman.automation.runner.WriteResult
import java.util.UUID
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

internal enum class WriteKind(
    val label: String,
) {
    GROUP("group"),
    HISTORY("history"),
}

class WriteTelemetry(
    private val tracer: Tracer,
    private val logger: Logger = LoggerFactory.getLogger(WriteTelemetry::class.java),
) {
    internal suspend fun observe(
        runId: UUID,
        kind: WriteKind,
        write: suspend () -> WriteResult,
    ): WriteResult {
        val parent = Context.current()
        val span =
            runCatching {
                tracer
                    .spanBuilder(AutomationTelemetry.SPAN_WRITE)
                    .setParent(parent)
                    .setAttribute("write.kind", kind.label)
                    .startSpan()
            }.getOrNull()
        val child = runCatching { span?.let(parent::with) }.getOrNull()
        var failure: Throwable? = null
        try {
            return if (child == null) write() else writeInContext(parent, child, write)
        } catch (cause: Throwable) {
            failure = cause
            throw cause
        } finally {
            finish(span, runId, kind, WriteOutcome.of(failure))
        }
    }

    /**
     * Start inline with the caller's Job and dispatcher. Door can synchronously refuse even after
     * cancellation. Its existing suspension points still cooperate with the original Job.
     * The continuation carries the span across those suspensions.
     */
    private suspend fun writeInContext(
        parent: Context,
        child: Context,
        write: suspend () -> WriteResult,
    ): WriteResult =
        suspendCoroutine { caller ->
            val traceContext =
                object : Context by child {
                    override fun makeCurrent(): Scope = scope(child)
                }
            val completion =
                object : Continuation<WriteResult> {
                    override val context = caller.context + traceContext.asContextElement()

                    override fun resumeWith(result: Result<WriteResult>) {
                        // This callback can run inside the write span on the caller's dispatcher.
                        scope(parent).use { caller.resumeWith(result) }
                    }
                }
            runCatching { traceContext.makeCurrent().use { write.startCoroutineUninterceptedOrReturn(completion) } }
                .onSuccess { result ->
                    if (result !== COROUTINE_SUSPENDED) caller.resume(result as WriteResult)
                }.onFailure { caller.resumeWithException(it) }
        }

    private fun scope(context: Context): Scope {
        val scope = runCatching { context.makeCurrent() }.getOrElse { Scope.noop() }
        return Scope { runCatching { scope.close() } }
    }

    private fun finish(
        span: Span?,
        runId: UUID,
        kind: WriteKind,
        outcome: WriteOutcome,
    ) {
        runCatching {
            span?.setAttribute("write.outcome", outcome.label)
            if (outcome.error) span?.setStatus(StatusCode.ERROR)
        }
        try {
            runCatching {
                val previous = MDC.getCopyOfContextMap()
                val scope = runCatching { span?.makeCurrent() }.getOrNull()
                try {
                    MDC.clear()
                    logger
                        .atInfo()
                        .addKeyValue("runId", runId.toString())
                        .addKeyValue("write.kind", kind.label)
                        .addKeyValue("write.outcome", outcome.label)
                        .log(
                            "${AutomationTelemetry.SPAN_WRITE} runId=$runId write.kind=${kind.label} write.outcome=${outcome.label}",
                        )
                } finally {
                    try {
                        if (previous == null) MDC.clear() else MDC.setContextMap(previous)
                    } finally {
                        scope?.close()
                    }
                }
            }
        } finally {
            runCatching { span?.end() }
        }
    }

    private enum class WriteOutcome(
        val label: String,
        val error: Boolean = true,
    ) {
        ACKNOWLEDGED("acknowledged", false),
        REFUSED("refused"),
        ROLLED_BACK("rolled_back"),
        UNKNOWN("unknown"),
        CANCELLED("cancelled", false),
        FAILED("failed"),
        ;

        companion object {
            fun of(cause: Throwable?): WriteOutcome =
                when (cause) {
                    null -> ACKNOWLEDGED
                    is DoorWriteFailure.Refused -> REFUSED
                    is DoorWriteFailure.RowFailed -> ROLLED_BACK
                    is DoorWriteFailure.Unknown -> UNKNOWN
                    is CancellationException -> CANCELLED
                    else -> FAILED
                }
        }
    }
}
