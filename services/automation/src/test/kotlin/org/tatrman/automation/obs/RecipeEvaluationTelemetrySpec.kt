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
import io.mockk.verify
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanBuilder
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context
import io.opentelemetry.extension.kotlin.asContextElement
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.slf4j.Logger
import org.slf4j.MDC
import java.util.UUID

class RecipeEvaluationTelemetrySpec :
    StringSpec({
        val runId = UUID.fromString("6b917994-caee-41c5-9421-737b5fd2e09a")

        "only the evaluation fields and log-only run ID survive success, failure and cancellation" {
            RecipeObservationFixture().use { f ->
                val failed = IllegalStateException("private exception text")
                val cancelled = CancellationException("private cancellation text")
                val mdcs =
                    mapOf(
                        "recipe" to "private-authored-name",
                        "subject" to "private-identity",
                        "bindings" to "private-payload",
                        "authorization" to "private-bearer",
                    )
                val previous = MDC.getCopyOfContextMap()
                try {
                    MDC.setContextMap(mdcs)
                    f.telemetry.observe(runId) { 42 } shouldBe 42
                    (
                        shouldThrow<IllegalStateException> {
                            f.telemetry.observe(
                                runId,
                            ) { throw failed }
                        } === failed
                    ) shouldBe
                        true
                    (
                        shouldThrow<CancellationException> {
                            f.telemetry.observe(
                                runId,
                            ) { throw cancelled }
                        } === cancelled
                    ) shouldBe
                        true
                    MDC.getCopyOfContextMap() shouldBe mdcs
                } finally {
                    if (previous == null) MDC.clear() else MDC.setContextMap(previous)
                }

                val fields =
                    listOf("succeeded", "failed", "cancelled").map {
                        mapOf(
                            "run.phase" to "evaluate",
                            "run.outcome" to it,
                        )
                    }
                f.spans.map { it.attributes.asMap().mapKeys { (key, _) -> key.key } } shouldBe fields
                f.spans.forEach {
                    it.name shouldBe "automation.run"
                    it.kind shouldBe SpanKind.INTERNAL
                    it.events shouldBe emptyList()
                    it.status.description shouldBe ""
                    it.parentSpanContext.isValid shouldBe false
                }
                f.logs.size shouldBe 3
                f.logs.zip(fields).forEach { (log, expected) ->
                    log.keyValuePairs.associate { it.key to it.value } shouldBe expected + ("runId" to runId.toString())
                    log.formattedMessage shouldBe
                        "automation.run runId=$runId run.phase=evaluate run.outcome=${expected["run.outcome"]}"
                    log.throwableProxy shouldBe null
                    log.mdcPropertyMap shouldBe emptyMap()
                }
            }
        }

        "the executing trace scopes a suspended body and the caller context is restored" {
            RecipeObservationFixture().use { f ->
                val parent = f.tracer.spanBuilder("parent").startSpan()
                try {
                    val child =
                        withContext(Context.root().with(parent).asContextElement()) {
                            val span =
                                f.telemetry.observe(runId) {
                                    val current = Span.current().spanContext
                                    withContext(Dispatchers.IO) { Span.current().spanContext shouldBe current }
                                    current
                                }
                            Span.current().spanContext shouldBe parent.spanContext
                            span
                        }
                    val evaluation = f.spans.single()
                    evaluation.spanContext shouldBe child
                    evaluation.parentSpanContext shouldBe parent.spanContext
                } finally {
                    parent.end()
                }
            }
        }

        "an evaluation entered by an already cancelled owner is observed once with its own result" {
            RecipeObservationFixture().use { f ->
                val parent = f.tracer.spanBuilder("parent").startSpan()
                val reply = Any()
                val inside = mutableListOf<io.opentelemetry.api.trace.SpanContext>()
                var returned: Any? = null
                var escaped: Throwable? = null
                val original = CompletableDeferred<CancellationException>()
                val reason = CancellationException("cancelled before entry")
                try {
                    coroutineScope {
                        val evaluation =
                            async(Context.root().with(parent).asContextElement()) {
                                currentCoroutineContext().job.cancel(reason)
                                // A body that ends without reaching a cancellation point keeps its own result.
                                returned =
                                    f.telemetry.observe(runId) {
                                        inside += Span.current().spanContext
                                        reply
                                    }
                                Span.current().spanContext shouldBe parent.spanContext
                                // A body that reaches one ends with the cancellation it observed there.
                                try {
                                    f.telemetry.observe(runId) {
                                        inside += Span.current().spanContext
                                        try {
                                            yield()
                                        } catch (failure: CancellationException) {
                                            original.complete(failure)
                                            throw failure
                                        }
                                    }
                                } catch (failure: Throwable) {
                                    escaped = failure
                                    throw failure
                                }
                            }
                        evaluation.join()
                        evaluation.isCancelled shouldBe true
                    }
                } finally {
                    parent.end()
                }
                (returned === reply) shouldBe true
                (escaped === original.await()) shouldBe true
                val spans = f.spans.filter { it.name == "automation.run" }
                spans.map { it.spanContext } shouldBe inside
                spans.map { it.parentSpanId } shouldBe List(2) { parent.spanContext.spanId }
                f.logs.map { log -> log.keyValuePairs.associate { it.key to it.value }["run.outcome"] } shouldBe
                    listOf("succeeded", "cancelled")
            }
        }

        "a broken span or log cannot suppress the other sink, replace a result or mask a cause" {
            RecipeObservationFixture().use { f ->
                val failed = IllegalStateException("original failure")
                val brokenTracer = mockk<Tracer>()
                every { brokenTracer.spanBuilder("automation.run") } throws IllegalStateException("tracer unavailable")
                RecipeEvaluationTelemetry(brokenTracer, f.logger).observe(runId) { "answer" } shouldBe "answer"
                f.logs.size shouldBe 1

                val brokenLogger = mockk<Logger>()
                every { brokenLogger.atInfo() } throws IllegalStateException("logger unavailable")
                val telemetry = RecipeEvaluationTelemetry(f.tracer, brokenLogger)
                (shouldThrow<IllegalStateException> { telemetry.observe(runId) { throw failed } } === failed) shouldBe
                    true
                f.spans
                    .single()
                    .attributes
                    .asMap()
                    .mapKeys { (key, _) -> key.key } shouldBe
                    mapOf("run.phase" to "evaluate", "run.outcome" to "failed")

                val brokenSpan = mockk<Span>()
                every { brokenSpan.setAttribute(any<String>(), any<String>()) } throws
                    IllegalStateException("span unavailable")
                every { brokenSpan.end() } throws IllegalStateException("export unavailable")
                val builder = mockk<SpanBuilder>()
                every { builder.startSpan() } returns brokenSpan
                every { brokenTracer.spanBuilder("automation.run") } returns builder
                RecipeEvaluationTelemetry(brokenTracer, f.logger).observe(runId) { 42 } shouldBe 42
                verify(exactly = 1) { brokenSpan.end() }
                f.logs.size shouldBe 2
            }
        }
    })

internal class RecipeObservationFixture : AutoCloseable {
    private val exporter = InMemorySpanExporter.create()
    private val provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()
    private val logging = LoggerContext().apply { mdcAdapter = MDC.getMDCAdapter() }
    private val appender =
        object : ListAppender<ILoggingEvent>() {
            @Synchronized
            override fun append(event: ILoggingEvent) {
                event.prepareForDeferredProcessing()
                super.append(event)
            }
        }.apply {
            list = java.util.concurrent.CopyOnWriteArrayList()
            start()
        }
    val logger = logging.getLogger("test-recipe-evaluation").apply { addAppender(appender) }
    val tracer = provider.get("test")
    val telemetry = RecipeEvaluationTelemetry(tracer, logger)
    val spans get() = exporter.finishedSpanItems
    val logs: List<ILoggingEvent> get() = appender.list.toList()

    override fun close() {
        logging.stop()
        provider.close()
    }
}
