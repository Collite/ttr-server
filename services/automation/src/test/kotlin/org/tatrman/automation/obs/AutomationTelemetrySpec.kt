// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.obs

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader
import org.tatrman.automation.delivery.OpenCallbacks
import org.tatrman.automation.ledger.RunStatus
import org.tatrman.automation.ledger.TerminalRun
import java.time.Instant

/** AU contracts §10: the metric names are registered, carry their labels, and a failing ledger read never throws. */
class AutomationTelemetrySpec :
    StringSpec({
        fun sdk(reader: InMemoryMetricReader) =
            OpenTelemetrySdk
                .builder()
                .setMeterProvider(
                    SdkMeterProvider.builder().registerMetricReader(reader).build(),
                ).build()

        val start = Instant.parse("2026-12-16T17:00:00Z")

        "the four metrics of §10 are emitted under their contract names, with their labels" {
            val reader = InMemoryMetricReader.create()
            val telemetry = AutomationTelemetry(sdk(reader))
            telemetry.runEnded(TerminalRun("release_order", "recipe", RunStatus.CLOSED, start, start.plusMillis(1250)))
            telemetry.refreshed("ok")
            telemetry.abandoned(TerminalRun("release_order", "recipe", RunStatus.ABANDONED, start, start.plusMillis(1)))

            val metrics = reader.collectAllMetrics().associateBy { it.name }
            metrics.keys shouldContainAll
                listOf(
                    AutomationTelemetry.RUNS_TOTAL,
                    AutomationTelemetry.RUN_DURATION,
                    AutomationTelemetry.REFRESH_TOTAL,
                    AutomationTelemetry.ABANDONED_TOTAL,
                )
            val run =
                metrics
                    .getValue(AutomationTelemetry.RUNS_TOTAL)
                    .longSumData.points
                    .single()
            run.value shouldBe 1L
            run.attributes.asMap().mapKeys { it.key.key } shouldBe
                mapOf(
                    "recipe" to "release_order",
                    "status" to "closed",
                    "kind" to "run",
                )
            val duration =
                metrics
                    .getValue(AutomationTelemetry.RUN_DURATION)
                    .histogramData.points
                    .single()
            duration.attributes shouldBe run.attributes
            duration.count shouldBe 1L
            duration.sum shouldBe 1.25
            metrics
                .getValue(AutomationTelemetry.REFRESH_TOTAL)
                .longSumData.points
                .single()
                .attributes shouldBe
                Attributes.of(AutomationTelemetry.OUTCOME, "ok")
            metrics
                .getValue(AutomationTelemetry.ABANDONED_TOTAL)
                .longSumData.points
                .single()
                .attributes shouldBe
                Attributes.of(AutomationTelemetry.RECIPE, "release_order")
        }

        "query and perform use ledger labels and backward clocks record zero" {
            val reader = InMemoryMetricReader.create()
            val telemetry = AutomationTelemetry(sdk(reader))
            telemetry.runEnded(
                TerminalRun("golem:caller-supplied", "query", RunStatus.FAILED, start, start.minusMillis(1)),
            )
            telemetry.runEnded(TerminalRun("statement", "query", RunStatus.CLOSED, start, start.plusMillis(50)))
            telemetry.runEnded(
                TerminalRun("model.order_lookup", "query", RunStatus.CLOSED, start, start.plusMillis(250)),
            )
            telemetry.runEnded(TerminalRun("hold", "perform", RunStatus.ABANDONED, start, start.plusMillis(300)))
            telemetry.runEnded(TerminalRun("outside-scope", "answer", RunStatus.CLOSED, start, start.plusMillis(100)))

            val metrics = reader.collectAllMetrics().associateBy { it.name }
            val counters =
                metrics.getValue(AutomationTelemetry.RUNS_TOTAL).longSumData.points.associate {
                    it.attributes to
                        it.value
                }
            val durations =
                metrics.getValue(AutomationTelemetry.RUN_DURATION).histogramData.points.associate {
                    it.attributes to (it.count to it.sum)
                }

            fun labels(
                recipe: String,
                kind: String,
                status: String,
            ) = Attributes.of(
                AutomationTelemetry.RECIPE,
                recipe,
                AutomationTelemetry.KIND,
                kind,
                AutomationTelemetry.STATUS,
                status,
            )

            durations shouldBe
                mapOf(
                    labels("golem", "query", "failed") to (1L to 0.0),
                    labels("statement", "query", "closed") to (1L to 0.05),
                    labels("model.order_lookup", "query", "closed") to (1L to 0.25),
                    labels("hold", "perform", "abandoned") to (1L to 0.3),
                )
            counters shouldBe durations.mapValues { (_, duration) -> duration.first }
        }

        "the callbacks that wait and those given up are two gauges, silent while the ledger cannot be read" {
            val reader = InMemoryMetricReader.create()
            var read = { OpenCallbacks(3, 1) }
            val open = AutomationTelemetry(sdk(reader)).callbacks { read() }
            val names = listOf(AutomationTelemetry.CALLBACKS_PENDING, AutomationTelemetry.CALLBACKS_UNDELIVERED)

            fun values() =
                reader.collectAllMetrics().associate { it.name to it.longGaugeData.points.map { p -> p.value } }

            values() shouldBe names.zip(listOf(listOf(3L), listOf(1L))).toMap()
            read = { error("the database is away") }
            values() shouldBe emptyMap()
            open.close()
        }

        "the protocols over their time are a gauge, 0 when none is, silent while the ledger cannot be read" {
            val reader = InMemoryMetricReader.create()
            var read = { 7L }
            val due = AutomationTelemetry(sdk(reader)).protocolsDue { read() }

            fun values() =
                reader.collectAllMetrics().associate { it.name to it.longGaugeData.points.map { p -> p.value } }

            values() shouldBe mapOf(AutomationTelemetry.PROTOCOLS_DUE to listOf(7L))
            read = { 0 }
            values() shouldBe mapOf(AutomationTelemetry.PROTOCOLS_DUE to listOf(0L))
            read = { error("the database is away") }
            values() shouldBe emptyMap()
            due.close()
        }

        "D-142: the task and queue gauges are gone" {
            val reader = InMemoryMetricReader.create()
            AutomationTelemetry(sdk(reader)).refreshed("ok")
            reader.collectAllMetrics().map { it.name } shouldNotContain "automation_queue_depth"
            reader.collectAllMetrics().map { it.name } shouldNotContain "automation_tasks_open"
        }

        "the span names are the contract's" {
            AutomationTelemetry.SPAN_RUN shouldBe "automation.run"
            AutomationTelemetry.SPAN_WRITE shouldBe "automation.write"
            AutomationTelemetry.SPAN_TASK shouldBe "automation.task"
            AutomationTelemetry.connectorSpan("ask") shouldBe "automation.connector.ask"
        }
    })
