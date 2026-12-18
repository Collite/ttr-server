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
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context
import io.opentelemetry.extension.kotlin.asContextElement
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.slf4j.Logger
import org.slf4j.MDC
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import java.util.UUID

class NativeStepTelemetrySpec :
    StringSpec({
        val runId = UUID.fromString("6b917994-caee-41c5-9421-737b5fd2e09a")
        val secret = "private SQL, bindings, author and token"

        "one bounded span and log describe each success, guard refusal and unexpected failure" {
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
                    val logger = context.getLogger("test-native-steps").apply { addAppender(logs) }
                    val telemetry = NativeStepTelemetry(provider.get("test"), logger)
                    val refused = AutomationException(ErrorCode.OUT_OF_SCOPE_READ, secret)
                    val failed = IllegalStateException(secret)
                    val previousMdc = MDC.getCopyOfContextMap()
                    try {
                        MDC.put("callerText", secret)
                        telemetry.observe(runId, NativeStepKind.PART, NativeStepEngine.QUERY) { 42 } shouldBe 42
                        val thrown =
                            shouldThrow<AutomationException> {
                                telemetry.observe(runId, NativeStepKind.PORT, NativeStepEngine.QUERY) { throw refused }
                            }
                        (thrown === refused) shouldBe true
                        val journalError =
                            shouldThrow<IllegalStateException> {
                                telemetry.observe(runId, NativeStepKind.PORT, NativeStepEngine.DUCKDB) { throw failed }
                            }
                        (journalError === failed) shouldBe true
                        MDC.get("callerText") shouldBe secret
                    } finally {
                        if (previousMdc == null) MDC.clear() else MDC.setContextMap(previousMdc)
                    }

                    val fields =
                        listOf(
                            mapOf("step.kind" to "part", "step.engine" to "query", "step.outcome" to "succeeded"),
                            mapOf("step.kind" to "port", "step.engine" to "query", "step.outcome" to "refused"),
                            mapOf("step.kind" to "port", "step.engine" to "duckdb", "step.outcome" to "failed"),
                        )
                    val spans = exporter.finishedSpanItems
                    spans.map { it.name } shouldBe List(3) { "automation.island" }
                    spans.map { it.attributes.asMap().mapKeys { (key, _) -> key.key } } shouldBe fields
                    spans.map { it.status.statusCode } shouldBe
                        listOf(StatusCode.UNSET, StatusCode.ERROR, StatusCode.ERROR)
                    spans.forEach {
                        it.status.description shouldBe ""
                        it.events.size shouldBe 0
                    }
                    logs.list.size shouldBe 3
                    logs.list.zip(fields).forEach { (log, expected) ->
                        log.keyValuePairs.associate { it.key to it.value } shouldBe
                            expected + ("runId" to runId.toString())
                        log.formattedMessage shouldBe
                            "automation.island runId=$runId step.kind=${expected["step.kind"]} " +
                            "step.engine=${expected["step.engine"]} step.outcome=${expected["step.outcome"]}"
                        log.throwableProxy shouldBe null
                        log.mdcPropertyMap.containsKey("callerText") shouldBe false
                    }
                }
            } finally {
                context.stop()
            }
        }

        "broken span start preserves work and a broken logger cannot suppress the span or original cause" {
            val logger = mockk<Logger>()
            every { logger.atInfo() } throws IllegalStateException("logger unavailable")
            val brokenTracer = mockk<Tracer>()
            every { brokenTracer.spanBuilder("automation.island") } throws IllegalStateException("tracer unavailable")
            NativeStepTelemetry(brokenTracer, logger)
                .observe(runId, NativeStepKind.PART, NativeStepEngine.QUERY) { "answer" } shouldBe "answer"

            val exporter = InMemorySpanExporter.create()
            SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build().use { provider ->
                val failed = IllegalStateException("original")
                val thrown =
                    shouldThrow<IllegalStateException> {
                        NativeStepTelemetry(provider.get("test"), logger)
                            .observe(runId, NativeStepKind.PORT, NativeStepEngine.DUCKDB) { throw failed }
                    }
                (thrown === failed) shouldBe true
                exporter.finishedSpanItems.single().name shouldBe "automation.island"
            }
        }

        "a step entered by an already cancelled caller is observed once with its own result" {
            RecipeObservationFixture().use { f ->
                val telemetry = NativeStepTelemetry(f.tracer, f.logger)
                val parent = f.tracer.spanBuilder("parent").startSpan()
                val reply = Any()
                val inside = mutableListOf<SpanContext>()
                var returned: Any? = null
                var escaped: Throwable? = null
                val original = CompletableDeferred<CancellationException>()
                val reason = CancellationException("cancelled before entry")
                try {
                    coroutineScope {
                        val step =
                            async(Context.root().with(parent).asContextElement()) {
                                currentCoroutineContext().job.cancel(reason)
                                // A body that ends without reaching a cancellation point keeps its own result.
                                returned =
                                    telemetry.observe(runId, NativeStepKind.PART, NativeStepEngine.QUERY) {
                                        inside += Span.current().spanContext
                                        reply
                                    }
                                Span.current().spanContext shouldBe parent.spanContext
                                // A body that reaches one ends with the cancellation it observed there.
                                try {
                                    telemetry.observe(runId, NativeStepKind.PORT, NativeStepEngine.DUCKDB) {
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
                        step.join()
                        step.isCancelled shouldBe true
                    }
                } finally {
                    parent.end()
                }
                (returned === reply) shouldBe true
                (escaped === original.await()) shouldBe true
                val spans = f.spans.filter { it.name == "automation.island" }
                spans.map { it.spanContext } shouldBe inside
                spans.map { it.parentSpanId } shouldBe List(2) { parent.spanContext.spanId }
                f.logs.map { log -> log.keyValuePairs.associate { it.key to it.value }["step.outcome"] } shouldBe
                    listOf("succeeded", "cancelled")
            }
        }

        "a step of a traced recipe evaluation is one island span under the evaluation span" {
            RecipeObservationFixture().use { f ->
                val native = NativeStepTelemetry(f.tracer, f.logger)
                val runScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    // The runner's shape: the evaluation hops to IO, starts the step's promise with the native parent
                    // context, and the step hops to IO again inside its observation.
                    f.telemetry.observe(runId) {
                        withContext(Dispatchers.IO) { Span.current().spanContext.isValid shouldBe true }
                        runScope
                            .async(native.parentContext()) {
                                native.observe(runId, NativeStepKind.PART, NativeStepEngine.QUERY) {
                                    withContext(Dispatchers.IO) { 42 }
                                }
                            }.await()
                    } shouldBe 42
                } finally {
                    runScope.cancel()
                }
                val spans = f.spans
                spans.map { it.name }.sorted() shouldBe listOf("automation.island", "automation.run")
                val run = spans.single { it.name == "automation.run" }
                val island = spans.single { it.name == "automation.island" }
                island.parentSpanId shouldBe run.spanId
                island.traceId shouldBe run.traceId
                island.attributes.get(AttributeKey.stringKey("step.outcome")) shouldBe "succeeded"
            }
        }
    })
