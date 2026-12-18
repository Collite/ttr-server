// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.clients

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigValueType
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpRequestTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.tatrman.docwh.pipeline.gatewayBaseOf
import org.tatrman.docwh.pipeline.llmGatewayOf
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * T8f W5-3 — compile's chat call to the gateway died at CIO's 15 s default request timeout, so every live compile
 * degraded to its mechanical summary. Here the call runs on `main`'s own client ([pipelineHttpClient]) with the timeout
 * `application.conf` gives it, against a reply slower than 15 s, and must complete. The store and embeddings calls on
 * the same client stay bounded at [CALL_TIMEOUT].
 */
class LlmGatewayTimeoutSpec :
    StringSpec({
        val wm = WireMockServer(options().dynamicPort())
        val http = pipelineHttpClient()
        beforeSpec { wm.start() }
        afterSpec {
            http.close()
            wm.stop()
        }
        beforeTest { wm.resetAll() }

        // past CIO's 15 s default and CALL_TIMEOUT, well inside the compile's 120 s
        val slowMs = 16_000

        fun config(extra: String = ""): Config =
            ConfigFactory
                .parseString("docwh.pipeline.llmgateway { host = \"localhost\", port = ${wm.port()} }\n$extra")
                .withFallback(ConfigFactory.load())

        fun reply(
            body: String,
            delayMs: Int,
        ) = aResponse()
            .withFixedDelay(delayMs)
            .withHeader("Content-Type", "application/json")
            .withBody(body)

        "W5-3: a chat reply slower than 15 s completes; the store and embed calls on its client are cut at 15 s" {
            wm.stubFor(
                post(urlPathEqualTo("/v1/chat/completions"))
                    .willReturn(reply("""{"choices":[{"message":{"content":"compiled"}}]}""", slowMs)),
            )
            wm.stubFor(
                post(urlPathEqualTo("/v1/embeddings"))
                    .willReturn(reply("""{"data":[{"index":0,"embedding":[0.5]}],"model":"embedding"}""", slowMs)),
            )
            wm.stubFor(get(urlPathEqualTo("/sources")).willReturn(reply("""{"sources":[]}""", slowMs)))
            val llm = llmGatewayOf(config(), http)
            llm.requestTimeout shouldBe 120.seconds
            val embeddings = HttpEmbeddingsClient(http, gatewayBaseOf(config()), "")
            val store = HttpStoreClient(http, wm.baseUrl(), "svc-token")
            coroutineScope {
                val chat = async(Dispatchers.IO) { llm.complete("system", "user") }
                val embed = async(Dispatchers.IO) { runCatching { embeddings.embed("embedding", listOf("x")) } }
                val sources = async(Dispatchers.IO) { runCatching { store.sourcesOf("doc-1", "v1") } }
                embed.await().exceptionOrNull().let {
                    it.shouldBeInstanceOf<GatewayException>()
                    it.message shouldContain "request_timeout=15000 ms"
                }
                sources.await().exceptionOrNull().let {
                    it.shouldBeInstanceOf<StoreException>()
                    it.message shouldContain "request_timeout=15000 ms"
                }
                chat.await() shouldBe "compiled"
            }
        }

        "W5-3: the chat call is still bounded, by its own timeout" {
            wm.stubFor(
                post(urlPathEqualTo("/v1/chat/completions"))
                    .willReturn(reply("""{"choices":[{"message":{"content":"late"}}]}""", 3_000)),
            )
            val llm = llmGatewayOf(config("docwh.pipeline.llmgateway.request-timeout = 1s"), http)
            llm.requestTimeout shouldBe 1.seconds
            shouldThrow<HttpRequestTimeoutException> { llm.complete("system", "user") }
                .message shouldContain "request_timeout=1000 ms"
        }

        "W5-3: docwh.pipeline.llmgateway.request-timeout is read; absent, it is 120 s" {
            llmGatewayOf(config("docwh.pipeline.llmgateway.request-timeout = 300s"), http).requestTimeout shouldBe
                300.seconds
            llmGatewayOf(ConfigFactory.empty(), http).requestTimeout shouldBe 120.seconds
        }

        "W5-3: a client without HttpTimeout is refused: a per-request timeout there would leave the chat unbounded" {
            HttpClient(CIO).use { plain ->
                shouldThrow<IllegalArgumentException> { HttpLlmGatewayClient(plain, "http://localhost:1", "fast") }
                    .message shouldContain "HttpTimeout"
            }
            shouldThrow<IllegalArgumentException> {
                HttpLlmGatewayClient(http, "http://localhost:1", "fast", requestTimeout = Duration.ZERO)
            }.message shouldContain "at least 1s"
        }

        "a sub-second request-timeout is refused at construction" {
            for (value in listOf("500us", "999ms")) {
                shouldThrow<IllegalArgumentException> {
                    llmGatewayOf(config("docwh.pipeline.llmgateway.request-timeout = $value"), http)
                }.message shouldContain "at least 1s"
            }
            llmGatewayOf(config("docwh.pipeline.llmgateway.request-timeout = 1s"), http).requestTimeout shouldBe
                1.seconds
        }

        "a request-timeout without its unit is refused, whatever its size; with one, it builds" {
            // a NUMBER, a quoted STRING, and a fraction: HOCON reads each as milliseconds
            for (value in listOf("120", "1200", "\"1200\"", "1.5", "\" 1200 \"")) {
                shouldThrow<IllegalArgumentException> {
                    llmGatewayOf(config("docwh.pipeline.llmgateway.request-timeout = $value"), http)
                }.message shouldContain "needs its unit"
            }
            // the environment's path (application.conf l.57–58): the variable's value arrives as a STRING
            val fromEnv =
                ConfigFactory
                    .parseString(
                        "docwh.pipeline.llmgateway { request-timeout = 120s\n" +
                            "request-timeout = \${?DOCWH_PIPELINE_LLM_GATEWAY_REQUEST_TIMEOUT} }",
                    ).withFallback(
                        ConfigFactory.parseMap(mapOf("DOCWH_PIPELINE_LLM_GATEWAY_REQUEST_TIMEOUT" to "1200")),
                    ).resolve()
            fromEnv.getValue("docwh.pipeline.llmgateway.request-timeout").valueType() shouldBe ConfigValueType.STRING
            shouldThrow<IllegalArgumentException> { llmGatewayOf(fromEnv.withFallback(config()), http) }
                .message shouldBe
                "docwh.pipeline.llmgateway.request-timeout needs its unit (was '1200'), e.g. 120s"
            // an explicit unit is the writer's choice
            for ((value, expected) in listOf("1200ms" to 1200.milliseconds, "1s" to 1.seconds, "2m" to 2.minutes)) {
                llmGatewayOf(config("docwh.pipeline.llmgateway.request-timeout = $value"), http).requestTimeout shouldBe
                    expected
            }
        }
    })
