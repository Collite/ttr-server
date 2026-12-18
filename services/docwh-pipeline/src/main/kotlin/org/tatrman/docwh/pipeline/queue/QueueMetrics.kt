// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.queue

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.state.ProcessingState
import org.tatrman.pgmq.QueueMetrics
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The processing loop's meters: `pipeline_queue_depth{queue}` and
 * `pipeline_oldest_msg_age_sec{queue}` from `pgmq.metrics` every [periodMs] (`queue_length` counts in-flight messages,
 * what a pool's size should follow), `pipeline_steps_total{state}` as steps reach QUEUED, DONE, SKIPPED, FAILED or
 * are retried, `pipeline_dispatch_blocked` — READY steps held back until the warehouse has the pack's types — and
 * `pipeline_run_cost_usd{family}`, the cost the completions report (`Usage.cost_usd`; a counter, `_total` in
 * the Prometheus exposition).
 */
class PipelineMetrics(
    private val registry: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(PipelineMetrics::class.java)
    private val depth = ConcurrentHashMap<String, QueueMetrics>()
    private val blocked = AtomicInteger(0)

    init {
        Gauge.builder("pipeline_dispatch_blocked", blocked) { it.get().toDouble() }.register(registry)
    }

    fun stepQueued() = steps("queued")

    fun steps(state: String) {
        registry.counter("pipeline_steps_total", "state", state).increment()
    }

    fun runCost(
        family: String,
        usd: Double,
    ) {
        if (usd > 0) registry.counter("pipeline_run_cost_usd", "family", family).increment(usd)
    }

    fun dispatchBlocked(n: Int) {
        blocked.set(n)
    }

    /** Samples [queues] now; registers a queue's two gauges the first time it is seen. */
    fun sample(
        state: ProcessingState,
        queues: List<String>,
    ) {
        for (q in queues) {
            val m =
                try {
                    state.metrics(q)
                } catch (e: Exception) {
                    log.warn("pgmq.metrics({}) failed: {}", q, e.message)
                    continue
                }
            if (depth.put(q, m) == null) {
                Gauge
                    .builder("pipeline_queue_depth", depth) {
                        it[q]?.queueLength?.toDouble() ?: 0.0
                    }.tag("queue", q)
                    .register(registry)
                Gauge
                    .builder("pipeline_oldest_msg_age_sec", depth) { it[q]?.oldestMessageAgeSeconds?.toDouble() ?: 0.0 }
                    .tag("queue", q)
                    .register(registry)
            }
        }
    }

    fun start(
        scope: CoroutineScope,
        state: ProcessingState,
        queues: List<String>,
        periodMs: Long = 15_000,
    ): Job =
        scope.launch {
            while (isActive) {
                sample(state, queues)
                delay(periodMs)
            }
        }
}
