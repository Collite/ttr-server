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
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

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
        val parent = Context.current()
        // Started before the body, under the current context: a step whose caller is already cancelled still runs
        // and is observed.
        val span =
            runCatching {
                tracer
                    .spanBuilder(AutomationTelemetry.SPAN_ISLAND)
                    .setAttribute(STEP_KIND, kind.label)
                    .setAttribute(STEP_ENGINE, engine.label)
                    .startSpan()
            }.getOrNull()
        val child = runCatching { span?.let(parent::with) }.getOrNull()
        val completed = runCatching { if (child == null) work() else workInContext(parent, child, work) }
        val cause = completed.exceptionOrNull()
        val outcome =
            when {
                cause == null -> Outcome.SUCCEEDED
                cause is CancellationException -> Outcome.CANCELLED
                cause is AutomationException && cause.code in REFUSALS -> Outcome.REFUSED
                else -> Outcome.FAILED
            }
        runCatching {
            span?.setAttribute(STEP_OUTCOME, outcome.label)
            if (outcome == Outcome.REFUSED || outcome == Outcome.FAILED) span?.setStatus(StatusCode.ERROR)
        }
        runCatching { logOutcome(span, runId, kind.label, engine.label, outcome.label) }
        runCatching { span?.end() }
        // The step's own result or exception instance, whatever the caller's Job state.
        return completed.getOrThrow()
    }

    /**
     * Start the body inline with the caller's Job and dispatcher, as the other observers do.
     * The observer adds no cancellation point: the body meets cancellation only at its own suspension points.
     * The continuation carries the island span across those suspensions and restores the parent on completion.
     */
    private suspend fun <T> workInContext(
        parent: Context,
        child: Context,
        work: suspend () -> T,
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
            runCatching { traceContext.makeCurrent().use { work.startCoroutineUninterceptedOrReturn(completion) } }
                .onSuccess { result ->
                    @Suppress("UNCHECKED_CAST")
                    if (result !== COROUTINE_SUSPENDED) caller.resume(result as T)
                }.onFailure { caller.resumeWithException(it) }
        }

    private fun scope(context: Context): Scope {
        val scope = runCatching { context.makeCurrent() }.getOrElse { Scope.noop() }
        return Scope { runCatching { scope.close() } }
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
