// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.obs

import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context
import io.opentelemetry.extension.kotlin.asContextElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import java.util.UUID
import kotlin.coroutines.EmptyCoroutineContext

internal enum class NativeStepKind(
    val label: String,
) {
    PART("part"),
    PORT("port"),
}

internal enum class NativeStepEngine(
    val label: String,
) {
    QUERY("query"),
    DUCKDB("duckdb"),
}

/** Records the shared native execution's outcome without exporting thrown exception content. */
class NativeStepTelemetry(
    private val tracer: Tracer,
    private val logger: Logger = LoggerFactory.getLogger(NativeStepTelemetry::class.java),
) {
    internal fun parentContext() =
        runCatching {
            val current = Context.current()
            if (Span.fromContext(current).spanContext.isValid) current.asContextElement() else EmptyCoroutineContext
        }.getOrDefault(EmptyCoroutineContext)

    internal suspend fun <T> observe(
        runId: UUID,
        kind: NativeStepKind,
        engine: NativeStepEngine,
        work: suspend () -> T,
    ): T {
        val span =
            runCatching {
                tracer
                    .spanBuilder(AutomationTelemetry.SPAN_ISLAND)
                    .setAttribute(STEP_KIND, kind.label)
                    .setAttribute(STEP_ENGINE, engine.label)
                    .startSpan()
            }.getOrNull()
        val context = runCatching { span?.asContextElement() }.getOrNull()
        var outcome = Outcome.SUCCEEDED
        var workFailure: Throwable? = null
        try {
            return if (context == null) {
                work()
            } else {
                withContext(context) {
                    try {
                        work()
                    } catch (cause: Throwable) {
                        workFailure = cause
                        throw cause
                    }
                }
            }
        } catch (escaped: Throwable) {
            // Coroutine stack-trace recovery at the added boundary can return a copy of the exception.
            val cause = workFailure ?: escaped
            outcome =
                when {
                    cause is CancellationException -> Outcome.CANCELLED
                    cause is AutomationException && cause.code in REFUSALS -> Outcome.REFUSED
                    else -> Outcome.FAILED
                }
            throw cause
        } finally {
            runCatching {
                span?.setAttribute(STEP_OUTCOME, outcome.label)
                if (outcome == Outcome.REFUSED || outcome == Outcome.FAILED) span?.setStatus(StatusCode.ERROR)
            }
            runCatching { logOutcome(span, runId, kind.label, engine.label, outcome.label) }
            runCatching { span?.end() }
        }
    }

    private fun logOutcome(
        span: Span?,
        runId: UUID,
        kind: String,
        engine: String,
        outcome: String,
    ) {
        val scope = runCatching { span?.makeCurrent() }.getOrNull()
        try {
            // The service appender captures MDC. This event carries only the explicit step fields.
            val mdc = MDC.getCopyOfContextMap()
            try {
                MDC.clear()
                val id = runId.toString()
                logger
                    .atInfo()
                    .addKeyValue("runId", id)
                    .addKeyValue(STEP_KIND, kind)
                    .addKeyValue(STEP_ENGINE, engine)
                    .addKeyValue(STEP_OUTCOME, outcome)
                    .log(
                        "automation.island runId={} step.kind={} step.engine={} step.outcome={}",
                        id,
                        kind,
                        engine,
                        outcome,
                    )
            } finally {
                if (mdc == null) MDC.clear() else MDC.setContextMap(mdc)
            }
        } finally {
            scope?.close()
        }
    }

    private enum class Outcome(
        val label: String,
    ) {
        SUCCEEDED("succeeded"),
        REFUSED("refused"),
        FAILED("failed"),
        CANCELLED("cancelled"),
    }

    private companion object {
        const val STEP_KIND = "step.kind"
        const val STEP_ENGINE = "step.engine"
        const val STEP_OUTCOME = "step.outcome"
        val REFUSALS =
            setOf(
                ErrorCode.DOOR_REFUSED,
                ErrorCode.OUT_OF_SCOPE_READ,
                ErrorCode.RESTRICTED_VIEW,
                ErrorCode.CANDIDATES_TRUNCATED,
                ErrorCode.OUT_OF_SCOPE,
                ErrorCode.DUPLICATE_KEY,
            )
    }
}
