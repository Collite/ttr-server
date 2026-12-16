// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.obs

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import org.slf4j.MDC
import java.util.concurrent.ConcurrentLinkedQueue

internal class NativeStepProbe : AutoCloseable {
    private val exporter = InMemorySpanExporter.create()
    private val provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()
    private val context = LoggerContext().apply { mdcAdapter = MDC.getMDCAdapter() }
    private val events = ConcurrentLinkedQueue<ILoggingEvent>()
    private val appender =
        object : AppenderBase<ILoggingEvent>() {
            override fun append(event: ILoggingEvent) {
                event.prepareForDeferredProcessing()
                events.add(event)
            }
        }.apply { start() }

    val tracer = provider.get("native-step-spec")
    val telemetry = NativeStepTelemetry(tracer, context.getLogger("test-native-steps").apply { addAppender(appender) })
    val spans: List<SpanData> get() = exporter.finishedSpanItems.filter { it.name == AutomationTelemetry.SPAN_ISLAND }
    val logs: List<ILoggingEvent> get() = events.toList()

    override fun close() {
        context.stop()
        provider.close()
    }
}

internal fun SpanData.step(label: String): String? = attributes.get(AttributeKey.stringKey("step.$label"))
