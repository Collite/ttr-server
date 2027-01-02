// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.any
import com.github.tomakehurst.wiremock.client.WireMock.anyUrl
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import com.google.protobuf.util.JsonFormat
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.auth.BearerAuthenticator
import org.tatrman.docwh.pipeline.catalog.AssetCatalog
import org.tatrman.docwh.pipeline.catalog.RegisterAssetService
import org.tatrman.docwh.pipeline.clients.GatewayException
import org.tatrman.docwh.pipeline.clients.HttpEmbeddingsClient
import org.tatrman.docwh.pipeline.clients.HttpStoreClient
import org.tatrman.docwh.pipeline.clients.StoreException
import org.tatrman.docwh.pipeline.dispatch.CompletionConsumer
import org.tatrman.docwh.pipeline.dispatch.DEFAULT_MAX_DELIVERIES
import org.tatrman.docwh.pipeline.grpc.PipelineServiceImpl
import org.tatrman.docwh.pipeline.http.OperatorAuth
import org.tatrman.docwh.pipeline.kinds.HostedKind
import org.tatrman.docwh.pipeline.kinds.HostedResult
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.operator.Operations
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.runs.LifecycleException
import org.tatrman.docwh.pipeline.runs.Reprocessing
import org.tatrman.docwh.pipeline.runs.RunLifecycle
import org.tatrman.docwh.pipeline.state.RunRow
import org.tatrman.docwh.pipeline.state.StateTx
import org.tatrman.docwh.pipeline.state.StepRow
import org.tatrman.docwh.pipeline.v1.GetCatalogueRequest
import org.tatrman.docwh.pipeline.v1.PipelineServiceGrpc
import org.tatrman.docwh.pipeline.v1.StepState
import org.tatrman.dx.protocol.Completion
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.dx.protocol.DxJson
import java.io.IOException
import java.sql.SQLException

/**
 * An error nobody foresaw: the caller's answer and the error a run or a step keeps are a fixed sentence with a number,
 * and one log line has the same number and the exception's own words. What comes before the sentence stays, since a
 * run's record takes its code from there.
 */
class UnexpectedErrorSpec :
    StringSpec({
        "the operator's routes answer with the sentence, and the log has the words" {
            val h = Harness()
            val lines =
                logOf {
                    testApplication {
                        app(h, Operations(PackState.Loaded(h.pack), broken(), null, null, null))
                        val answer =
                            client.get("/v1/catalogue") { header(HttpHeaders.Authorization, "Bearer svc-token") }
                        answer.status shouldBe HttpStatusCode.InternalServerError
                        answer.field("error") shouldBe "operator/internal"
                        detail = answer.field("detail")
                    }
                }
            explained(detail, "", lines)
        }

        "the registration of an asset answers the same way" {
            val h = Harness()
            val catalog = broken()
            val registration =
                RegisterAssetService(PackState.Loaded(h.pack), catalog, h.stage, h.state, h.planner, h.dispatcher)
            val document = JsonFormat.printer().print(Registrations.of("sheet-001.en"))
            val lines =
                logOf {
                    testApplication {
                        app(h, Operations(PackState.Loaded(h.pack), catalog, registration, h.state, h.lifecycle))
                        val answer =
                            client.submitFormWithBinaryData(
                                "/v1/assets",
                                formData { append("document", document) },
                            ) { header(HttpHeaders.Authorization, "Bearer svc-token") }
                        answer.status shouldBe HttpStatusCode.InternalServerError
                        answer.field("error") shouldBe "asset/internal"
                        detail = answer.field("detail")
                    }
                }
            explained(detail, "", lines)
        }

        "the gRPC service answers the same way" {
            val name = InProcessServerBuilder.generateName()
            val operations = Operations(PackState.Loaded(Harness().pack), broken(), null, null, null)
            val server =
                InProcessServerBuilder
                    .forName(name)
                    .directExecutor()
                    .addService(PipelineServiceImpl(operations))
                    .build()
                    .start()
            val channel = InProcessChannelBuilder.forName(name).directExecutor().build()
            try {
                val lines =
                    logOf {
                        val status =
                            shouldThrow<StatusRuntimeException> {
                                PipelineServiceGrpc
                                    .newBlockingStub(channel)
                                    .getCatalogue(GetCatalogueRequest.getDefaultInstance())
                            }.status
                        status.code shouldBe Status.Code.INTERNAL
                        detail = status.description.orEmpty()
                    }
                explained(detail, "", lines)
            } finally {
                channel.shutdownNow()
                server.shutdownNow()
            }
        }

        // ── the error a run or a step keeps ──────────────────────────────────────────────────────────────────────

        for ((case, thrown) in listOf(
            "a connection" to IOException(WORDS),
            "a store out of reach" to StoreException(0, "store/unreachable", "GET /sources: $WORDS"),
        )) {
            "$case that fails at every delivery leaves the sentence on the run" {
                val h = Harness(extraKinds = mapOf("split" to HostedKind { _, _ -> throw thrown }))
                val lines = logOf { detail = h.splitError(DEFAULT_MAX_DELIVERIES + 1) }
                explained(detail, "deliveries exhausted: ", lines)
            }
        }

        "a kind's own fault leaves the sentence on the run, after the exception's class" {
            val h = Harness(extraKinds = mapOf("split" to HostedKind { _, _ -> error(WORDS) }))
            val lines = logOf { detail = h.splitError(4) } // split's retries: 2, so the fourth delivery is the last
            explained(detail, "IllegalStateException: ", lines)
        }

        "an answer that cannot be posted leaves the sentence on the run" {
            val h =
                Harness(
                    extraKinds =
                        mapOf(
                            "split" to
                                HostedKind { item, _ ->
                                    HostedResult(Harness.succeeded(item), effects = { error(WORDS) })
                                },
                        ),
                )
            val lines = logOf { detail = h.splitError(DEFAULT_MAX_DELIVERIES + 1) }
            explained(detail, "post/unrecoverable: IllegalStateException: ", lines)
        }

        "a completion that cannot be applied leaves the sentence on the run and its step" {
            val h = Harness()
            h.register(Registrations.of("sheet-001.en"))
            h.drainHosted()
            val step = h.state.tx { stepsInState(StepState.STEP_QUEUED, 100) }.first { it.family == "chunk-recursive" }
            val runId = step.runId!!
            // the next attempt cannot be written, so the FAILED answer of the first one is never applied
            val faulty =
                InterceptedState(h.state) { tx ->
                    object : StateTx by tx {
                        override fun putStep(s: StepRow) {
                            if (s.stepId == step.stepId && s.attempt == 2) error(WORDS)
                            tx.putStep(s)
                        }
                    }
                }
            val consumer = CompletionConsumer(faulty, h.pack, h.planner, h.dispatcher, h.metrics)
            val failed =
                Completion(runId = runId, stepId = step.stepId, status = CompletionStatus.FAILED, error = "chunk/none")
            val lines =
                logOf {
                    h.postDone(DxJson.encodeToString(Completion.serializer(), failed))
                    repeat(DEFAULT_MAX_DELIVERIES + 1) {
                        consumer.pollOnce()
                        h.clock.advance(CompletionConsumer.VT_SECONDS + 1L)
                    }
                }
            val kept = h.state.tx { step(step.stepId)!! }
            kept.state shouldBe StepState.STEP_FAILED
            h.state.tx { run(runId)!! }.error shouldBe kept.error
            explained(kept.error.orEmpty(), "completion/unapplicable: IllegalStateException: ", lines)
        }

        "a step that cannot be dispatched leaves the sentence on the step" {
            var explode = false
            val h = Harness(registryReady = { if (explode) error(WORDS) else true })
            h.register(Registrations.of("sheet-001.en"))
            explode = true
            val lines =
                logOf {
                    h.drainHosted()
                    repeat(3 * DEFAULT_MAX_DELIVERIES) {
                        h.drain()
                        h.dispatcher.tick(h.state)
                        h.clock.advance(CompletionConsumer.VT_SECONDS + 1L)
                    }
                }
            val failed =
                h.state
                    .tx { stepsInState(StepState.STEP_FAILED, 100) }
                    .first { it.error.orEmpty().startsWith("dispatch/unrecoverable") }
            explained(failed.error.orEmpty(), "dispatch/unrecoverable: IllegalStateException: ", lines)
        }

        // ── a promotion that is interrupted ──────────────────────────────────────────────────────────────────────

        for (case in listOf("the pipeline's own database", "a store out of reach")) {
            "a promotion interrupted by $case is answered with the sentence, and says where it resumes" {
                val first = Harness()
                Reprocessing.sheets(first)
                val h = Harness(Reprocessing.chunkV2, shared = first)
                val jobId = h.lifecycle.approve(h.lifecycle.reprocess("chunk-recursive", "2", null, "").jobId).jobId
                h.runToEnd()
                val state =
                    if (case == "a store out of reach") {
                        h.store.supersedeFails = { _, _ -> StoreException(0, "store/unreachable", WORDS) }
                        h.state
                    } else {
                        InterceptedState(h.state) { tx ->
                            object : StateTx by tx {
                                override fun putRun(r: RunRow) = throw SQLException(WORDS)
                            }
                        }
                    }
                val lifecycle = RunLifecycle(h.pack, h.planner, h.dispatcher, state, h.store)
                val lines =
                    logOf {
                        val refused = shouldThrow<LifecycleException> { lifecycle.promoteJob(jobId) }
                        refused.slug shouldBe "job/promote-interrupted"
                        detail = refused.message.orEmpty()
                    }
                detail shouldContain " — 0 of 2 documents promoted; PromoteJob again resumes here"
                val before = detail.substringBefore("An unexpected error")
                before shouldStartWith "job/promote-interrupted: sheet:"
                explained(detail.substringBefore(" — 0 of 2"), before, lines)
            }
        }

        // ── an answer that came without a code ───────────────────────────────────────────────────────────────────

        "an answer without a code of docwh-store keeps the request and the status, and the log has its text" {
            answering(404, "<html>$WORDS</html>") { base, http ->
                val lines =
                    logOf {
                        val refused =
                            shouldThrow<StoreException> { HttpStoreClient(http, base, "svc-token").sourcesOf("d", "1") }
                        refused.slug shouldBe "store/http-404"
                        detail = refused.message.orEmpty()
                    }
                detail shouldBe "GET /sources → 404"
                lines.single { WORDS in it.formattedMessage }.formattedMessage shouldContain "GET /sources → 404"
            }
        }

        "docwh-store's own refusal keeps its code and its detail" {
            answering(422, """{"error":"unit/tree","detail":"no root"}""") { base, http ->
                shouldThrow<StoreException> { HttpStoreClient(http, base, "svc-token").sourcesOf("d", "1") }.let {
                    it.slug shouldBe "unit/tree"
                    it.message shouldBe "GET /sources → 422 unit/tree: no root"
                }
            }
        }

        "the LLM gateway's answer keeps the request and the status, and the log has its text" {
            answering(400, WORDS) { base, http ->
                val lines =
                    logOf {
                        detail =
                            shouldThrow<GatewayException> {
                                HttpEmbeddingsClient(http, base, "").embed("embedding", listOf("x"))
                            }.message.orEmpty()
                    }
                detail shouldBe "POST /v1/embeddings → 400"
                lines.single { WORDS in it.formattedMessage }.formattedMessage shouldContain "POST /v1/embeddings → 400"
            }
        }
    })

private const val WORDS = "the exception's own words"

private val SENTENCE = Regex("""An unexpected error\. Number for the operator: ([0-9a-f]{8})\.""")

/** The text of the last failed call, set inside a block that answers its log lines. */
private var detail = ""

/** [text] is [before] and the sentence, and exactly one of [lines] has its number with the exception and its words. */
private fun explained(
    text: String,
    before: String,
    lines: List<ILoggingEvent>,
) {
    text shouldNotContain WORDS
    val number = SENTENCE.matchEntire(text.removePrefix(before))?.groupValues?.get(1)
    text shouldBe "${before}An unexpected error. Number for the operator: $number."
    val explaining = lines.filter { number!! in it.formattedMessage && it.throwableProxy != null }
    explaining shouldHaveSize 1
    explaining.single().throwableProxy.message shouldContain WORDS
}

/** A server on 127.0.0.1 that gives each request the answer [status] with [body]. */
private inline fun answering(
    status: Int,
    body: String,
    block: (String, HttpClient) -> Unit,
) {
    val server = WireMockServer(options().bindAddress("127.0.0.1").dynamicPort())
    server.start()
    val http = HttpClient(CIO)
    try {
        server.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(status).withBody(body)))
        block("http://127.0.0.1:${server.port()}", http)
    } finally {
        http.close()
        server.stop()
    }
}

private fun broken(): AssetCatalog =
    mockk {
        every { documents() } throws IllegalStateException(WORDS)
        every { document(any(), any()) } throws IllegalStateException(WORDS)
        every { withdrawal(any()) } throws IllegalStateException(WORDS)
    }

private fun ApplicationTestBuilder.app(
    h: Harness,
    operations: Operations,
) = application {
    module(
        PrometheusMeterRegistry(PrometheusConfig.DEFAULT),
        PackState.Loaded(h.pack),
        operations = operations,
        auth = OperatorAuth("svc-token", BearerAuthenticator(verifySignature = false), h.store),
    )
}

private suspend fun HttpResponse.field(name: String): String =
    Json
        .parseToJsonElement(bodyAsText())
        .jsonObject
        .getValue(name)
        .jsonPrimitive.content

/** sheet-001's split read [deliveries] times by the worker, its completion applied: the error its first run keeps. */
private fun Harness.splitError(deliveries: Int): String {
    val planId = register(Registrations.of("sheet-001.en")).planId
    repeat(deliveries) {
        hosted.pollOnce()
        clock.advance(61)
    }
    consumer.pollOnce()
    return state.tx { run(Planner.stepId(planId, "split", StepRow.DOCUMENT) + "/1")!! }.error.orEmpty()
}

private inline fun logOf(block: () -> Unit): List<ILoggingEvent> {
    val logger = LoggerFactory.getLogger("org.tatrman.docwh.pipeline") as Logger
    val lines = ListAppender<ILoggingEvent>().apply { start() }
    logger.addAppender(lines)
    try {
        block()
    } finally {
        logger.detachAppender(lines)
    }
    return lines.list.toList()
}
