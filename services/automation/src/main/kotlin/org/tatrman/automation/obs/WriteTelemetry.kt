// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.obs

import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context
import io.opentelemetry.context.Scope
import io.opentelemetry.extension.kotlin.asContextElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.tatrman.automation.runner.DoorWriteFailure
import org.tatrman.automation.runner.WriteResult
import java.util.UUID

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
            lazy {
                runCatching {
                    tracer
                        .spanBuilder(AutomationTelemetry.SPAN_WRITE)
                        .setParent(parent)
                        .setAttribute("write.kind", kind.label)
                        .startSpan()
                }.getOrNull()
            }
        // withContext checks cancellation before installing the context element. Start the span
        // on installation so callers already cancelled before Door entry produce no observation.
        val context =
            object : Context by parent {
                override fun makeCurrent(): Scope {
                    val scope =
                        runCatching { (span.value?.let { parent.with(it) } ?: parent).makeCurrent() }
                            .getOrElse { Scope.noop() }
                    return Scope { runCatching { scope.close() } }
                }
            }
        var entered = false
        var failure: Throwable? = null
        try {
            return withContext(context.asContextElement()) {
                entered = true
                try {
                    write()
                } catch (cause: Throwable) {
                    failure = cause
                    throw cause
                }
            }
        } catch (cause: Throwable) {
            // Preserve the actual Door exception if the coroutine boundary recovered its stack.
            throw failure ?: cause
        } finally {
            if (entered) finish(span.value, runId, kind, WriteOutcome.of(failure))
        }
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
