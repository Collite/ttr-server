// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.obs

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.extension.kotlin.asContextElement
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.slf4j.Logger
import org.slf4j.MDC
import org.tatrman.automation.runner.DoorWriteFailure
import org.tatrman.automation.runner.WriteResult
import java.util.UUID
import kotlin.coroutines.ContinuationInterceptor

class WriteTelemetrySpec :
    StringSpec({
        val runId = UUID.fromString("6b917994-caee-41c5-9421-737b5fd2e09a")
        val secret = "synthetic SQL, actor, identity and prior values"
        val answer = WriteResult(listOf(0L), listOf(null))

        "six outcomes have only fixed fields and no exception or inherited MDC content" {
            val logs =
                object : ListAppender<ILoggingEvent>() {
                    override fun append(event: ILoggingEvent) {
                        event.prepareForDeferredProcessing()
                        super.append(event)
                    }
                }.apply { start() }
            val exporter = InMemorySpanExporter.create()
            val provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()
            val context = LoggerContext().apply { mdcAdapter = MDC.getMDCAdapter() }
            try {
                provider.use {
                    val tracer = provider.get("write-spec")
                    val parent = tracer.spanBuilder("parent").startSpan()
                    val telemetry = WriteTelemetry(tracer, context.getLogger("test-writes").apply { addAppender(logs) })
                    val before = MDC.getCopyOfContextMap()
                    try {
                        MDC.put("callerText", secret)
                        runBlocking(parent.asContextElement()) {
                            telemetry.observe(runId, WriteKind.HISTORY) {
                                withContext(Dispatchers.IO) {
                                    Span.current().spanContext.traceId shouldBe parent.spanContext.traceId
                                    (Span.current().spanContext.spanId == parent.spanContext.spanId) shouldBe false
                                }
                                answer
                            } shouldBe answer
                            val failures =
                                listOf(
                                    DoorWriteFailure.Refused(secret, secret),
                                    DoorWriteFailure.RowFailed(3, secret, secret),
                                    DoorWriteFailure.Unknown(secret, secret),
                                    CancellationException(secret),
                                    IllegalStateException(secret),
                                )
                            for (failure in failures) {
                                val thrown =
                                    shouldThrow<Exception> {
                                        telemetry.observe(runId, WriteKind.GROUP) { throw failure }
                                    }
                                (thrown === failure) shouldBe true
                            }
                            Span.current().spanContext shouldBe parent.spanContext
                        }
                        MDC.get("callerText") shouldBe secret
                    } finally {
                        if (before == null) MDC.clear() else MDC.setContextMap(before)
                        parent.end()
                    }

                    val outcomes = listOf("acknowledged", "refused", "rolled_back", "unknown", "cancelled", "failed")
                    val spans = exporter.finishedSpanItems.filter { it.name != "parent" }
                    spans.map { it.name } shouldBe List(6) { "automation.write" }
                    spans.map { it.status.statusCode } shouldBe
                        listOf(
                            StatusCode.UNSET,
                            StatusCode.ERROR,
                            StatusCode.ERROR,
                            StatusCode.ERROR,
                            StatusCode.UNSET,
                            StatusCode.ERROR,
                        )
                    logs.list.size shouldBe 6
                    for ((i, outcome) in outcomes.withIndex()) {
                        val kind = if (i == 0) "history" else "group"
                        val fields = mapOf("write.kind" to kind, "write.outcome" to outcome)
                        val span = spans[i]
                        span.parentSpanId shouldBe parent.spanContext.spanId
                        span.attributes.asMap().mapKeys { it.key.key } shouldBe fields
                        span.events.size shouldBe 0
                        span.status.description shouldBe ""
                        val log = logs.list[i]
                        log.formattedMessage shouldBe
                            "automation.write runId=$runId write.kind=$kind write.outcome=$outcome"
                        log.keyValuePairs.associate { it.key to it.value } shouldBe
                            fields + ("runId" to runId.toString())
                        log.throwableProxy shouldBe null
                        log.mdcPropertyMap.containsKey("callerText") shouldBe false
                    }
                }
            } finally {
                context.stop()
            }
        }

        "broken sinks preserve the original result and failure" {
            val tracer = mockk<Tracer>()
            val logger = mockk<Logger>()
            every { tracer.spanBuilder("automation.write") } throws IllegalStateException("broken tracer")
            every { logger.atInfo() } throws IllegalStateException("broken logger")
            WriteTelemetry(tracer, logger).observe(runId, WriteKind.GROUP) { answer } shouldBe answer

            val exporter = InMemorySpanExporter.create()
            SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build().use { provider ->
                val failed = DoorWriteFailure.Unknown("synthetic", "original")
                val thrown =
                    shouldThrow<DoorWriteFailure.Unknown> {
                        WriteTelemetry(provider.get("test"), logger).observe(runId, WriteKind.HISTORY) { throw failed }
                    }
                (thrown === failed) shouldBe true
                exporter.finishedSpanItems.single().name shouldBe "automation.write"
            }
        }

        "a cancelled suspended write keeps the caller Job and restores the parent span" {
            val exporter = InMemorySpanExporter.create()
            SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build().use { provider ->
                val tracer = provider.get("cancelled-write-spec")
                val parent = tracer.spanBuilder("parent").startSpan()
                val telemetry = WriteTelemetry(tracer)
                try {
                    for (observe in listOf(null, telemetry)) {
                        val entered = CompletableDeferred<Unit>()
                        var caught = false
                        withContext(parent.asContextElement()) {
                            coroutineScope {
                                val attempt =
                                    async {
                                        val job = currentCoroutineContext().job
                                        val dispatcher = currentCoroutineContext()[ContinuationInterceptor]
                                        val write: suspend () -> WriteResult = {
                                            try {
                                                currentCoroutineContext().job shouldBe job
                                                currentCoroutineContext()[ContinuationInterceptor] shouldBe dispatcher
                                                entered.complete(Unit)
                                                awaitCancellation()
                                            } finally {
                                                val span = Span.current().spanContext
                                                span.traceId shouldBe parent.spanContext.traceId
                                                (span.spanId == parent.spanContext.spanId) shouldBe (observe == null)
                                            }
                                        }
                                        try {
                                            if (observe == null) {
                                                write()
                                            } else {
                                                observe.observe(runId, WriteKind.GROUP, write)
                                            }
                                        } catch (e: CancellationException) {
                                            Span.current().spanContext shouldBe parent.spanContext
                                            caught = true
                                            throw e
                                        }
                                    }
                                entered.await()
                                attempt.cancel()
                                attempt.join()
                                attempt.isCancelled shouldBe true
                            }
                        }
                        caught shouldBe true
                    }

                    val span = exporter.finishedSpanItems.single()
                    span.parentSpanId shouldBe parent.spanContext.spanId
                    span.attributes.asMap().mapKeys { it.key.key } shouldBe
                        mapOf("write.kind" to "group", "write.outcome" to "cancelled")
                } finally {
                    parent.end()
                }
            }
        }

        "cancellation before calling the observer starts no observation" {
            val exporter = InMemorySpanExporter.create()
            val logger = mockk<Logger>(relaxed = true)
            SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build().use { provider ->
                val telemetry = WriteTelemetry(provider.get("test"), logger)
                var entered = false
                coroutineScope {
                    val work =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            coroutineContext.job.cancel()
                            currentCoroutineContext().ensureActive()
                            telemetry.observe(runId, WriteKind.GROUP) {
                                entered = true
                                answer
                            }
                        }
                    work.join()
                }
                entered shouldBe false
                exporter.finishedSpanItems.size shouldBe 0
                io.mockk.verify(exactly = 0) { logger.atInfo() }
            }
        }
    })
