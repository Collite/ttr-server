// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.obs

import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context
import io.opentelemetry.context.Scope
import io.opentelemetry.extension.kotlin.asContextElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import java.util.UUID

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
        val span =
            lazy {
                runCatching { tracer.spanBuilder(AutomationTelemetry.SPAN_RUN).startSpan() }.getOrNull()
            }
        // Installation follows withContext's cancellation check. A body that never enters has no span.
        val context =
            object : Context by parent {
                override fun makeCurrent(): Scope {
                    val scope =
                        runCatching { (span.value?.let { parent.with(it) } ?: parent).makeCurrent() }
                            .getOrElse { Scope.noop() }
                    return Scope { runCatching { scope.close() } }
                }
            }
        val result =
            withContext(context.asContextElement()) {
                val completed = runCatching { block() }
                val outcome =
                    when (completed.exceptionOrNull()) {
                        null -> "succeeded"
                        is CancellationException -> "cancelled"
                        else -> "failed"
                    }
                finish(span.value, runId, outcome)
                completed
            }
        return result.getOrThrow()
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
