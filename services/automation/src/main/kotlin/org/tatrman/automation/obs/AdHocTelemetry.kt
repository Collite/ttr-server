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
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import java.util.UUID

internal enum class AdHocLane(
    val kind: String,
    val label: String,
) {
    QUERY("query", "query"),
    STATEMENT("query", "statement"),
    GOLEM("query", "golem"),
    TYPED("perform", "typed"),
    VERIFIED_EXPIRY("perform", "verified_expiry"),
}

internal enum class AdHocAttempt(
    val label: String,
) {
    CLAIMED("claimed"),
    RESUMED("resumed"),
}

internal enum class AdHocOutcome(
    val label: String,
    val error: Boolean = true,
) {
    SUCCEEDED("succeeded", false),
    CLARIFY("clarify", false),
    REFUSED("refused"),
    FAILED("failed"),
    UNKNOWN("unknown"),
    CANCELLED("cancelled", false),
}

class AdHocTelemetry(
    private val tracer: Tracer,
    private val logger: Logger = LoggerFactory.getLogger(AdHocTelemetry::class.java),
) {
    internal suspend fun <T> observe(
        runId: UUID,
        lane: AdHocLane,
        attempt: AdHocAttempt,
        classify: (T) -> AdHocOutcome,
        execute: suspend () -> T,
    ): T {
        val fields = mapOf("step.kind" to lane.kind, "step.lane" to lane.label, "step.attempt" to attempt.label)
        val parent = Context.current()
        val span =
            lazy {
                runCatching {
                    val builder = tracer.spanBuilder(AutomationTelemetry.SPAN_RUN).setParent(parent)
                    fields.forEach { (key, value) -> builder.setAttribute(key, value) }
                    builder.startSpan()
                }.getOrNull()
            }
        // The context element is only installed if withContext enters the body.
        val context =
            object : Context by parent {
                override fun makeCurrent(): Scope {
                    val scope =
                        runCatching { (span.value?.let { parent.with(it) } ?: parent).makeCurrent() }
                            .getOrElse { Scope.noop() }
                    return Scope { runCatching { scope.close() } }
                }
            }
        var completed: Result<T>? = null
        val result =
            try {
                withContext(context.asContextElement()) {
                    val result = runCatching { execute() }
                    completed = result
                    val outcome =
                        result.fold(
                            onSuccess = { runCatching { classify(it) }.getOrDefault(AdHocOutcome.FAILED) },
                            onFailure = { classifyFailure(lane, it) },
                        )
                    finish(span.value, runId, fields, outcome)
                    result
                }
            } catch (cancelled: CancellationException) {
                // A cancelled coroutine can discard the return from withContext. Preserve the result
                // the attempt actually returned or threw before the added telemetry boundary.
                completed?.let { return it.getOrThrow() }
                // A cancellation before context installation must not bypass the attempt's existing
                // cancellation handling. Let the original path run under its still-cancelled caller.
                if (!span.isInitialized()) return execute()
                throw cancelled
            }
        // Rethrow outside the coroutine context boundary to preserve the original exception instance.
        return result.getOrThrow()
    }

    private fun classifyFailure(
        lane: AdHocLane,
        cause: Throwable,
    ): AdHocOutcome =
        when {
            cause is CancellationException -> AdHocOutcome.CANCELLED
            cause !is AutomationException -> AdHocOutcome.FAILED
            cause.code == ErrorCode.IDENTITY || cause.code == ErrorCode.STATEMENT -> AdHocOutcome.REFUSED
            lane == AdHocLane.VERIFIED_EXPIRY && cause.code == ErrorCode.EXPIRY_HOLD_PENDING -> AdHocOutcome.UNKNOWN
            else -> AdHocOutcome.FAILED
        }

    private fun finish(
        span: Span?,
        runId: UUID,
        fields: Map<String, String>,
        outcome: AdHocOutcome,
    ) {
        runCatching {
            span?.setAttribute("step.outcome", outcome.label)
            if (outcome.error) span?.setStatus(StatusCode.ERROR)
        }
        runCatching {
            val previous = MDC.getCopyOfContextMap()
            try {
                // The Automation appender captures MDC. Suppress it only for this log.
                MDC.clear()
                val event = logger.atInfo().addKeyValue("runId", runId.toString())
                val attributes = fields + ("step.outcome" to outcome.label)
                attributes.forEach { (key, value) -> event.addKeyValue(key, value) }
                val labels = attributes.entries.joinToString(" ") { (key, value) -> "$key=$value" }
                event.log("${AutomationTelemetry.SPAN_RUN} runId=$runId $labels")
            } finally {
                if (previous == null) MDC.clear() else MDC.setContextMap(previous)
            }
        }
        runCatching { span?.end() }
    }
}
