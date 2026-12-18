// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.obs

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.matchers.shouldBe
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import org.slf4j.MDC
import java.util.UUID

/** Real SDK and structured outcome logs for the existing disposable database fixtures. */
internal class WriteObservations : AutoCloseable {
    private val exporter = InMemorySpanExporter.create()
    private val provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()
    private val context = LoggerContext().apply { mdcAdapter = MDC.getMDCAdapter() }
    private val log = ListAppender<ILoggingEvent>().apply { start() }
    val telemetry =
        WriteTelemetry(provider.get("write-component"), context.getLogger("write-component").apply { addAppender(log) })
    val spans get() = exporter.finishedSpanItems

    fun outcomes(run: UUID? = null): List<String> {
        val fields = log.list.map { event -> event.keyValuePairs.associate { it.key to it.value } }
        val spans =
            exporter.finishedSpanItems.map {
                it.name shouldBe "automation.write"
                listOf(
                    it.attributes[AttributeKey.stringKey("write.kind")],
                    it.attributes[AttributeKey.stringKey("write.outcome")],
                )
            }
        spans shouldBe fields.map { listOf(it["write.kind"], it["write.outcome"]) }
        return fields
            .filter {
                run == null || it["runId"] == run.toString()
            }.map { "${it["write.kind"]}/${it["write.outcome"]}" }
    }

    fun reset() {
        exporter.reset()
        log.list.clear()
    }

    override fun close() {
        context.stop()
        provider.close()
    }
}
