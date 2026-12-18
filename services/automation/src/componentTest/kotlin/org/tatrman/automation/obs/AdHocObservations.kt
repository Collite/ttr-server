// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.obs

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.matchers.shouldBe
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import org.slf4j.MDC
import java.util.UUID

/** Captures ended attempt spans and structured logs in the local component fixtures. */
internal class AdHocObservations : AutoCloseable {
    private val exporter = InMemorySpanExporter.create()
    private val provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()
    private val logging = LoggerContext().apply { mdcAdapter = MDC.getMDCAdapter() }
    private val logs = ListAppender<ILoggingEvent>().apply { start() }

    val tracer = provider.get("ad-hoc-component")
    val telemetry = AdHocTelemetry(tracer, logging.getLogger("attempts").apply { addAppender(logs) })
    val spans get() = exporter.finishedSpanItems.filter { it.name == "automation.run" }

    fun outcomes(run: UUID? = null): List<String> {
        val fields =
            synchronized(logs) {
                logs.list.map { event ->
                    event.keyValuePairs.associate { it.key to it.value }
                }
            }
        val spanFields = spans.map { span -> span.attributes.asMap().mapKeys { it.key.key } }
        spanFields.groupingBy { it }.eachCount() shouldBe fields.map { it - "runId" }.groupingBy { it }.eachCount()
        return fields
            .filter { run == null || it["runId"] == run.toString() }
            .map { "${it["step.kind"]}/${it["step.lane"]}/${it["step.attempt"]}/${it["step.outcome"]}" }
    }

    fun reset() {
        exporter.reset()
        synchronized(logs) { logs.list.clear() }
    }

    override fun close() {
        logging.stop()
        provider.close()
    }
}
