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
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.extension.kotlin.asContextElement
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.slf4j.Logger
import org.slf4j.MDC
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import java.util.UUID

class AdHocTelemetrySpec :
    StringSpec({
        val runId = UUID.fromString("6b917994-caee-41c5-9421-737b5fd2e09a")
        val sentinel = "synthetic author, SQL bindings, question, key, answer, credential"

        "ad hoc attempts export only the fixed fields and restore the caller's context" {
            val logs =
                object : ListAppender<ILoggingEvent>() {
                    override fun append(event: ILoggingEvent) {
                        event.prepareForDeferredProcessing()
                        super.append(event)
                    }
                }.apply { start() }
            val exporter = InMemorySpanExporter.create()
            val provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()
            val logging = LoggerContext().apply { mdcAdapter = MDC.getMDCAdapter() }
            try {
                provider.use {
                    val tracer = provider.get("ad-hoc-spec")
                    val parent = tracer.spanBuilder("parent").startSpan()
                    val telemetry = AdHocTelemetry(tracer, logging.getLogger("test-ad-hoc").apply { addAppender(logs) })
                    val before = MDC.getCopyOfContextMap()
                    try {
                        MDC.put("callerText", sentinel)
                        runBlocking(parent.asContextElement()) {
                            telemetry.observe(
                                runId,
                                AdHocLane.QUERY,
                                AdHocAttempt.CLAIMED,
                                { AdHocOutcome.SUCCEEDED },
                            ) {
                                withContext(Dispatchers.IO) {
                                    Span.current().spanContext.traceId shouldBe parent.spanContext.traceId
                                    (Span.current().spanContext.spanId == parent.spanContext.spanId) shouldBe false
                                }
                                sentinel
                            } shouldBe sentinel
                            telemetry.observe(runId, AdHocLane.GOLEM, AdHocAttempt.CLAIMED, { AdHocOutcome.CLARIFY }) {
                                sentinel
                            } shouldBe sentinel
                            telemetry.observe(runId, AdHocLane.TYPED, AdHocAttempt.CLAIMED, { AdHocOutcome.UNKNOWN }) {
                                sentinel
                            } shouldBe sentinel
                            val exceptions =
                                listOf(
                                    AdHocLane.STATEMENT to AutomationException(ErrorCode.STATEMENT, sentinel),
                                    AdHocLane.QUERY to AutomationException(ErrorCode.IDENTITY, sentinel),
                                    AdHocLane.STATEMENT to AutomationException(ErrorCode.DOOR_REFUSED, sentinel),
                                    AdHocLane.QUERY to AutomationException(ErrorCode.BUDGET, sentinel),
                                    AdHocLane.VERIFIED_EXPIRY to
                                        AutomationException(ErrorCode.EXPIRY_HOLD_PENDING, sentinel),
                                    AdHocLane.GOLEM to CancellationException(sentinel),
                                    AdHocLane.TYPED to IllegalStateException(sentinel),
                                )
                            for ((lane, failure) in exceptions) {
                                val attempt =
                                    if (lane ==
                                        AdHocLane.VERIFIED_EXPIRY
                                    ) {
                                        AdHocAttempt.RESUMED
                                    } else {
                                        AdHocAttempt.CLAIMED
                                    }
                                val thrown =
                                    shouldThrow<Exception> {
                                        telemetry.observe<Unit>(
                                            runId,
                                            lane,
                                            attempt,
                                            { error("no result") },
                                        ) { throw failure }
                                    }
                                (thrown === failure) shouldBe true
                            }
                            Span.current().spanContext shouldBe parent.spanContext
                        }
                        MDC.get("callerText") shouldBe sentinel
                    } finally {
                        if (before == null) MDC.clear() else MDC.setContextMap(before)
                        parent.end()
                    }

                    val fields =
                        listOf(
                            listOf("query", "query", "claimed", "succeeded"),
                            listOf("query", "golem", "claimed", "clarify"),
                            listOf("perform", "typed", "claimed", "unknown"),
                            listOf("query", "statement", "claimed", "refused"),
                            listOf("query", "query", "claimed", "refused"),
                            listOf("query", "statement", "claimed", "failed"),
                            listOf("query", "query", "claimed", "failed"),
                            listOf("perform", "verified_expiry", "resumed", "unknown"),
                            listOf("query", "golem", "claimed", "cancelled"),
                            listOf("perform", "typed", "claimed", "failed"),
                        )
                    val keys = listOf("step.kind", "step.lane", "step.attempt", "step.outcome")
                    val spans = exporter.finishedSpanItems.filter { it.name != "parent" }
                    spans.size shouldBe fields.size
                    logs.list.size shouldBe fields.size
                    for ((i, values) in fields.withIndex()) {
                        val span = spans[i]
                        val log = logs.list[i]
                        val expected = keys.zip(values).toMap()
                        span.name shouldBe "automation.run"
                        span.parentSpanId shouldBe parent.spanContext.spanId
                        span.attributes.asMap().mapKeys { it.key.key } shouldBe expected
                        span.status.statusCode shouldBe
                            if (values.last() in
                                setOf("refused", "failed", "unknown")
                            ) {
                                StatusCode.ERROR
                            } else {
                                StatusCode.UNSET
                            }
                        span.status.description shouldBe ""
                        span.events shouldBe emptyList()
                        log.keyValuePairs.associate { it.key to it.value } shouldBe
                            expected + ("runId" to runId.toString())
                        log.formattedMessage shouldBe
                            "automation.run runId=$runId " +
                            keys.zip(values).joinToString(" ") { (key, value) -> "$key=$value" }
                        log.throwableProxy shouldBe null
                        log.mdcPropertyMap shouldBe emptyMap()
                    }
                }
            } finally {
                logging.stop()
            }
        }

        "unavailable sinks preserve the original result, failure and cancellation" {
            val brokenTracer = mockk<Tracer>()
            every { brokenTracer.spanBuilder("automation.run") } throws IllegalStateException("tracer unavailable")
            val logger = mockk<Logger>()
            every { logger.atInfo() } throws IllegalStateException("logger unavailable")
            val reply = Any()
            val active = AdHocTelemetry(brokenTracer, logger)
            val actual =
                active.observe(
                    runId,
                    AdHocLane.TYPED,
                    AdHocAttempt.CLAIMED,
                    { AdHocOutcome.SUCCEEDED },
                ) { reply }
            (actual === reply) shouldBe true

            val exporter = InMemorySpanExporter.create()
            SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build().use { provider ->
                val telemetry = AdHocTelemetry(provider.get("test"), logger)
                val cause = CancellationException(sentinel)
                val thrown =
                    shouldThrow<CancellationException> {
                        telemetry.observe<Unit>(
                            runId,
                            AdHocLane.GOLEM,
                            AdHocAttempt.CLAIMED,
                            { error("no result") },
                        ) { throw cause }
                    }
                (thrown === cause) shouldBe true
                exporter.finishedSpanItems.single().name shouldBe "automation.run"
            }
        }

        "a cancelled job returns the original exception from the executing attempt" {
            val exporter = InMemorySpanExporter.create()
            val logger = mockk<Logger>(relaxed = true)
            SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build().use { provider ->
                val telemetry = AdHocTelemetry(provider.get("test"), logger)
                val entered = CompletableDeferred<Unit>()
                val original = CompletableDeferred<CancellationException>()
                val caught = CompletableDeferred<CancellationException>()
                coroutineScope {
                    val pending =
                        async {
                            try {
                                telemetry.observe<Unit>(
                                    runId,
                                    AdHocLane.GOLEM,
                                    AdHocAttempt.CLAIMED,
                                    { error("no result") },
                                ) {
                                    entered.complete(Unit)
                                    try {
                                        awaitCancellation()
                                    } catch (failure: CancellationException) {
                                        original.complete(failure)
                                        throw failure
                                    }
                                }
                            } catch (failure: CancellationException) {
                                caught.complete(failure)
                                throw failure
                            }
                        }
                    entered.await()
                    pending.cancel(CancellationException("local caller cancelled"))
                    pending.join()
                }
                (caught.await() === original.await()) shouldBe true
                exporter.finishedSpanItems.single().name shouldBe "automation.run"
            }
        }

        "an attempt entered by an already cancelled caller is observed once with its own result" {
            val exporter = InMemorySpanExporter.create()
            val logs = ListAppender<ILoggingEvent>().apply { start() }
            val logging = LoggerContext().apply { mdcAdapter = MDC.getMDCAdapter() }
            try {
                val provider =
                    SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()
                provider.use {
                    val tracer = provider.get("test")
                    val parent = tracer.spanBuilder("parent").startSpan()
                    val logger = logging.getLogger("cancelled-entry").apply { addAppender(logs) }
                    val telemetry = AdHocTelemetry(tracer, logger)
                    val reply = Any()
                    val inside = mutableListOf<SpanContext>()
                    var returned: Any? = null
                    var escaped: Throwable? = null
                    val original = CompletableDeferred<CancellationException>()
                    val reason = CancellationException("cancelled before entry")
                    try {
                        coroutineScope {
                            val attempt =
                                async(parent.asContextElement()) {
                                    currentCoroutineContext().job.cancel(reason)
                                    // A body that ends without reaching a cancellation point keeps its own result.
                                    returned =
                                        telemetry.observe(
                                            runId,
                                            AdHocLane.TYPED,
                                            AdHocAttempt.CLAIMED,
                                            { AdHocOutcome.SUCCEEDED },
                                        ) {
                                            inside += Span.current().spanContext
                                            reply
                                        }
                                    Span.current().spanContext shouldBe parent.spanContext
                                    // A body that reaches one ends with the cancellation it observed there.
                                    try {
                                        telemetry.observe<Unit>(
                                            runId,
                                            AdHocLane.GOLEM,
                                            AdHocAttempt.CLAIMED,
                                            { error("no result") },
                                        ) {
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
                            attempt.join()
                            attempt.isCancelled shouldBe true
                        }
                    } finally {
                        parent.end()
                    }
                    (returned === reply) shouldBe true
                    (escaped === original.await()) shouldBe true
                    val spans = exporter.finishedSpanItems.filter { it.name == "automation.run" }
                    spans.map { it.spanContext } shouldBe inside
                    spans.map { it.parentSpanId } shouldBe List(2) { parent.spanContext.spanId }
                    logs.list.map { log -> log.keyValuePairs.associate { it.key to it.value }["step.outcome"] } shouldBe
                        listOf("succeeded", "cancelled")
                }
            } finally {
                logging.stop()
            }
        }
    })
