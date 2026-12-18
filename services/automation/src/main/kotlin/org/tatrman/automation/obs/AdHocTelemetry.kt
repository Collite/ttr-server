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
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import java.util.UUID
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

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
        // Started before the body: an admitted attempt is observed even when its caller is already cancelled.
        val span =
            runCatching {
                val builder = tracer.spanBuilder(AutomationTelemetry.SPAN_RUN).setParent(parent)
                fields.forEach { (key, value) -> builder.setAttribute(key, value) }
                builder.startSpan()
            }.getOrNull()
        val child = runCatching { span?.let(parent::with) }.getOrNull()
        val result = runCatching { if (child == null) execute() else executeInContext(parent, child, execute) }
        val outcome =
            result.fold(
                onSuccess = { runCatching { classify(it) }.getOrDefault(AdHocOutcome.FAILED) },
                onFailure = { classifyFailure(lane, it) },
            )
        finish(span, runId, fields, outcome)
        // The attempt's own result or exception instance, whatever the caller's Job state.
        return result.getOrThrow()
    }

    /**
     * Start the body inline with the caller's Job and dispatcher, as `WriteTelemetry` starts a Door call.
     * The observer adds no cancellation point: the body meets cancellation only at its own suspension points.
     * The continuation carries the attempt span across those suspensions and restores the parent on completion.
     */
    private suspend fun <T> executeInContext(
        parent: Context,
        child: Context,
        execute: suspend () -> T,
    ): T =
        suspendCoroutine { caller ->
            val traceContext =
                object : Context by child {
                    override fun makeCurrent(): Scope = scope(child)
                }
            val completion =
                object : Continuation<T> {
                    override val context = caller.context + traceContext.asContextElement()

                    override fun resumeWith(result: Result<T>) {
                        scope(parent).use { caller.resumeWith(result) }
                    }
                }
            runCatching { traceContext.makeCurrent().use { execute.startCoroutineUninterceptedOrReturn(completion) } }
                .onSuccess { result ->
                    @Suppress("UNCHECKED_CAST")
                    if (result !== COROUTINE_SUSPENDED) caller.resume(result as T)
                }.onFailure { caller.resumeWithException(it) }
        }

    private fun scope(context: Context): Scope {
        val scope = runCatching { context.makeCurrent() }.getOrElse { Scope.noop() }
        return Scope { runCatching { scope.close() } }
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
