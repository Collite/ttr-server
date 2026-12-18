// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.obs

import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context
import io.opentelemetry.context.Scope
import io.opentelemetry.extension.kotlin.asContextElement
import kotlinx.coroutines.CancellationException
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import java.util.UUID
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

/** Observes a claimed recipe evaluation inside the coroutine that owns its execution. */
class RecipeEvaluationTelemetry(
    private val tracer: Tracer,
    private val logger: Logger = LoggerFactory.getLogger(RecipeEvaluationTelemetry::class.java),
) {
    internal suspend fun <T> observe(
        runId: UUID,
        block: suspend () -> T,
    ): T {
        val parent = Context.current()
        // Started before the body, under the current context: an evaluation whose owner is already cancelled
        // still runs and is observed.
        val span = runCatching { tracer.spanBuilder(AutomationTelemetry.SPAN_RUN).startSpan() }.getOrNull()
        val child = runCatching { span?.let(parent::with) }.getOrNull()
        val completed = runCatching { if (child == null) block() else evaluateInContext(parent, child, block) }
        val outcome =
            when (completed.exceptionOrNull()) {
                null -> "succeeded"
                is CancellationException -> "cancelled"
                else -> "failed"
            }
        finish(span, runId, outcome)
        // The body's own result or exception instance, whatever the owner's Job state.
        return completed.getOrThrow()
    }

    /**
     * Start the body inline with the owner's Job and dispatcher, as the write and ad hoc observers do.
     * The observer adds no cancellation point: the body meets cancellation only at its own suspension points.
     * The continuation carries the evaluation span across those suspensions and restores the parent on completion.
     */
    private suspend fun <T> evaluateInContext(
        parent: Context,
        child: Context,
        block: suspend () -> T,
    ): T =
        suspendCoroutine { owner ->
            val traceContext =
                object : Context by child {
                    override fun makeCurrent(): Scope = scope(child)
                }
            val completion =
                object : Continuation<T> {
                    override val context = owner.context + traceContext.asContextElement()

                    override fun resumeWith(result: Result<T>) {
                        scope(parent).use { owner.resumeWith(result) }
                    }
                }
            runCatching { traceContext.makeCurrent().use { block.startCoroutineUninterceptedOrReturn(completion) } }
                .onSuccess { result ->
                    @Suppress("UNCHECKED_CAST")
                    if (result !== COROUTINE_SUSPENDED) owner.resume(result as T)
                }.onFailure { owner.resumeWithException(it) }
        }

    private fun scope(context: Context): Scope {
        val scope = runCatching { context.makeCurrent() }.getOrElse { Scope.noop() }
        return Scope { runCatching { scope.close() } }
    }

    private fun finish(
        span: Span?,
        runId: UUID,
        outcome: String,
    ) {
        runCatching { span?.setAttribute("run.phase", "evaluate") }
        runCatching { span?.setAttribute("run.outcome", outcome) }
        runCatching {
            val previous = MDC.getCopyOfContextMap()
            try {
                MDC.clear()
                logger
                    .atInfo()
                    .addKeyValue("runId", runId.toString())
                    .addKeyValue("run.phase", "evaluate")
                    .addKeyValue("run.outcome", outcome)
                    .log("automation.run runId={} run.phase=evaluate run.outcome={}", runId, outcome)
            } finally {
                if (previous == null) MDC.clear() else MDC.setContextMap(previous)
            }
        }
        runCatching { span?.end() }
    }
}
