// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.obs

import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Tracer
import org.tatrman.automation.delivery.OpenCallbacks
import org.tatrman.automation.ledger.RUN_KIND_PERFORM
import org.tatrman.automation.ledger.RUN_KIND_QUERY
import org.tatrman.automation.ledger.RUN_KIND_RECIPE
import org.tatrman.automation.ledger.TerminalRun
import java.time.Duration

/**
 * The service's OTel names (AU contracts §10), registered in one place. The spans are named here and opened
 * by the stages that run them; the metrics are instruments. D-142 (S3.2) removed the two ledger gauges
 * (`automation_tasks_open`, `automation_queue_depth`) with the task API and the queues.
 */
class AutomationTelemetry(
    openTelemetry: OpenTelemetry,
) {
    val tracer: Tracer = openTelemetry.getTracer(SCOPE)
    private val meter = openTelemetry.getMeter(SCOPE)

    private val runsTotal =
        meter
            .counterBuilder(
                RUNS_TOTAL,
            ).setDescription("Runs ended, by recipe, status and kind")
            .build()
    private val runDuration =
        meter
            .histogramBuilder(RUN_DURATION)
            .setUnit("s")
            .setDescription("Run wall time, open to terminal status")
            .build()
    private val refreshTotal = meter.counterBuilder(REFRESH_TOTAL).setDescription("/refresh calls, by outcome").build()
    private val abandonedTotal =
        meter.counterBuilder(ABANDONED_TOTAL).setDescription("Runs the clock abandoned (D-46)").build()

    fun runEnded(run: TerminalRun) {
        val kind =
            when (run.kind) {
                RUN_KIND_RECIPE -> "run"
                RUN_KIND_QUERY, RUN_KIND_PERFORM -> run.kind
                else -> return
            }
        val attributes = Attributes.of(RECIPE, run.recipeLabel, STATUS, run.status.wire, KIND, kind)
        val duration = Duration.between(run.startedAt, run.endedAt)
        runsTotal.add(1, attributes)
        runDuration.record(duration.toMillis().coerceAtLeast(0L) / 1000.0, attributes)
    }

    fun refreshed(outcome: String) = refreshTotal.add(1, Attributes.of(OUTCOME, outcome))

    fun abandoned(run: TerminalRun) = abandonedTotal.add(1, Attributes.of(RECIPE, run.recipeLabel))

    /** The results not delivered yet and those given up, as [read] finds them; nothing is told when it cannot. */
    fun callbacks(read: () -> OpenCallbacks): AutoCloseable {
        val pending = gauge(CALLBACKS_PENDING, "Results that still wait to be delivered")
        val undelivered = gauge(CALLBACKS_UNDELIVERED, "Results that were given up")
        return meter.batchCallback(
            {
                try {
                    val open = read()
                    pending.record(open.pending)
                    undelivered.record(open.undelivered)
                } catch (_: Exception) {
                    // The database is away; the next reading comes.
                }
            },
            pending,
            undelivered,
        )
    }

    /** The protocols whose time is over and that are still there, as [read] counts them; silent when it cannot. */
    fun protocolsDue(read: () -> Long): AutoCloseable {
        val due = gauge(PROTOCOLS_DUE, "Protocols of runs whose time is over and that are not deleted yet")
        return meter.batchCallback(
            {
                try {
                    due.record(read())
                } catch (_: Exception) {
                    // As above.
                }
            },
            due,
        )
    }

    private fun gauge(
        name: String,
        description: String,
    ) = meter
        .gaugeBuilder(name)
        .ofLongs()
        .setDescription(description)
        .buildObserver()

    companion object {
        const val SCOPE = "automation"

        const val SPAN_RUN = "automation.run"
        const val SPAN_WRITE = "automation.write"
        const val SPAN_TASK = "automation.task"

        fun connectorSpan(face: String): String = "automation.connector.$face"

        const val RUNS_TOTAL = "automation_runs_total"
        const val RUN_DURATION = "automation_run_duration_seconds"
        const val REFRESH_TOTAL = "automation_refresh_total"
        const val ABANDONED_TOTAL = "automation_abandoned_total"
        const val CALLBACKS_PENDING = "automation_callbacks_pending"
        const val CALLBACKS_UNDELIVERED = "automation_callbacks_undelivered"
        const val PROTOCOLS_DUE = "automation_protocols_due"

        /** The span attributes of `automation.run` (§10) and the metrics' labels. */
        val RECIPE: AttributeKey<String> = AttributeKey.stringKey("recipe")
        val PROGRAM: AttributeKey<String> = AttributeKey.stringKey("program")
        val DEPLOYMENT: AttributeKey<String> = AttributeKey.stringKey("deployment")
        val RUN_AS: AttributeKey<String> = AttributeKey.stringKey("run_as")
        val STATUS: AttributeKey<String> = AttributeKey.stringKey("status")
        val KIND: AttributeKey<String> = AttributeKey.stringKey("kind")
        val OUTCOME: AttributeKey<String> = AttributeKey.stringKey("outcome")
    }
}
