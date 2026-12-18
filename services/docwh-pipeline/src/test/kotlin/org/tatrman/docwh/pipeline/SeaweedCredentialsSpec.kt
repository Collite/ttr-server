// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline

import com.sun.net.httpserver.HttpServer
import com.typesafe.config.ConfigFactory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.grpc.Status
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.docwh.pipeline.catalog.AssetRefusedException
import org.tatrman.docwh.pipeline.catalog.RegisterAssetService
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.stage.SeaweedAssetStore
import org.tatrman.docwh.pipeline.stage.UnavailableStage
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

/**
 * An S3-compatible endpoint can accept unsigned requests when both keys are blank. Blank keys used to fall to the AWS SDK's default chain, which finds nothing in a pod, so
 * every RegisterAsset with content failed `INTERNAL: Unable to load credentials`. Blank is now unsigned; one key alone
 * is refused at boot — the pod stays up, its stage refusing with the reason, and nothing is processed
 * until a restart with the config fixed.
 */
class SeaweedCredentialsSpec :
    StringSpec({
        fun gateway(seen: AtomicReference<String?>) =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/") { ex ->
                    seen.set(ex.requestHeaders.getFirst("Authorization") ?: "")
                    ex.requestBody.readAllBytes()
                    ex.responseHeaders.add("ETag", "\"0\"")
                    ex.sendResponseHeaders(200, -1)
                    ex.close()
                }
                start()
            }

        fun s3(
            port: Int,
            access: String,
            secret: String,
        ) = buildS3Client(
            ConfigFactory.parseMap(
                mapOf(
                    "docwh.pipeline.seaweed.endpoint" to "http://127.0.0.1:$port",
                    "docwh.pipeline.seaweed.access-key" to access,
                    "docwh.pipeline.seaweed.secret-key" to secret,
                ),
            ),
        )

        fun put(client: software.amazon.awssdk.services.s3.S3Client) =
            client.putObject(
                PutObjectRequest
                    .builder()
                    .bucket("docwh-stage")
                    .key("mini-rag/a-1/sheet.html")
                    .build(),
                RequestBody.fromString("<p>x</p>"),
            )

        "blank keys: the stage's PUT reaches the gateway unsigned" {
            val seen = AtomicReference<String?>(null)
            val server = gateway(seen)
            try {
                s3(server.address.port, "", "").use { put(it) }
                seen.get() shouldBe ""
            } finally {
                server.stop(0)
            }
        }

        "both keys: the PUT is signed with them" {
            val seen = AtomicReference<String?>(null)
            val server = gateway(seen)
            try {
                s3(server.address.port, "stage-key", "stage-secret").use { put(it) }
                seen.get()!! shouldStartWith "AWS4-HMAC-SHA256 Credential=stage-key/"
            } finally {
                server.stop(0)
            }
        }

        "one key without the other is refused; the providers by case" {
            shouldThrow<IllegalArgumentException> { seaweedCredentials("stage-key", "") }
            shouldThrow<IllegalArgumentException> { seaweedCredentials("", "stage-secret") }
            seaweedCredentials("", "").shouldBeInstanceOf<AnonymousCredentialsProvider>()
            seaweedCredentials("k", "s").shouldBeInstanceOf<StaticCredentialsProvider>()
        }

        "one key alone — the pod up, no loop; RegisterAsset, /ready, /status say why" {
            fun config(
                access: String,
                secret: String,
            ) = ConfigFactory.parseMap(
                mapOf(
                    "docwh.pipeline.seaweed.endpoint" to "http://127.0.0.1:1",
                    "docwh.pipeline.seaweed.bucket" to "docwh-stage",
                    "docwh.pipeline.seaweed.access-key" to access,
                    "docwh.pipeline.seaweed.secret-key" to secret,
                    // a pipeline DB is configured: nothing may connect to it
                    "docwh.pipeline.pipeline.db.url" to "jdbc:postgresql://127.0.0.1:1/pipeline",
                ),
            )
            val reason =
                "docwh.pipeline.seaweed: set both access-key and secret-key, or neither (an unauthenticated gateway)"
            val broken = stageOf(config("stage-key", "")) // what main boots with: no throw
            broken.failure shouldBe reason
            broken.store.shouldBeInstanceOf<UnavailableStage>()

            fun refusal(block: () -> Unit) =
                shouldThrow<AssetRefusedException>(block).also {
                    it.slug shouldBe "asset/stage-unavailable"
                    it.status shouldBe Status.Code.UNAVAILABLE
                    it.message shouldContain reason
                }
            refusal { broken.store.get("mini-rag/a-1/sheet.html") }

            // main's wiring on that stage: no loop, no DB connection, the stage's reason as the processing failure
            val h = Harness()
            val scope = CoroutineScope(SupervisorJob())
            val http = HttpClient(MockEngine { error("no call expected: ${it.url}") })
            val wiring =
                wire(
                    config("stage-key", ""),
                    PackState.Loaded(h.pack),
                    null,
                    null,
                    http,
                    "http://docwh-store",
                    h.catalog,
                    broken,
                    SimpleMeterRegistry(),
                    scope,
                )
            wiring.processing shouldBe null
            wiring.processingFailure!! shouldContain reason
            scope.coroutineContext[Job]!!.children.count() shouldBe 0
            // RegisterAsset: the stage's reason, not asset/no-pipeline-db (that DB is configured)
            refusal { wiring.registration!!.register(Registrations.of("sheet-001.en")) }
            refusal {
                RegisterAssetService(
                    PackState.Loaded(h.pack),
                    h.catalog,
                    broken.store,
                    h.state,
                    h.planner,
                    h.dispatcher,
                ).register(Registrations.of("sheet-001.en"))
            }
            testApplication {
                application {
                    module(
                        PrometheusMeterRegistry(PrometheusConfig.DEFAULT),
                        processingFailure = wiring.processingFailure,
                        stageFailure = broken.failure,
                    )
                }

                suspend fun seaweed(path: String): Pair<HttpStatusCode, String> {
                    val answer = client.get(path)
                    return answer.status to
                        Json
                            .parseToJsonElement(answer.bodyAsText())
                            .jsonObject
                            .getValue("seaweed")
                            .jsonObject
                            .getValue("error")
                            .jsonPrimitive.content
                }
                seaweed("/ready") shouldBe (HttpStatusCode.ServiceUnavailable to reason)
                seaweed("/status") shouldBe (HttpStatusCode.OK to reason)
            }
            stageOf(config("", "")).let {
                it.failure shouldBe null
                it.store.shouldBeInstanceOf<SeaweedAssetStore>()
            }
        }
    })
