// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.embeddings

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.post as wmPost
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

/**
 * The LLM-gateway embeddings client against a Wiremock'd
 * the LLM gateway. Stubs the REAL OpenAI-shaped surface
 * The LLM gateway serves: `POST /v1/embeddings` → `{data:[{index, embedding}]}`.
 * The conformed dimension N is checked against each embedding's length (mismatch
 * = config error); a data count that disagrees with the inputs throws; an embed
 * error throws (the service catches → PENDING).
 */
class LlmGatewayEmbeddingsClientSpec :
    StringSpec({
        val config = EmbedConfig(modelId = "bge-m3", modelVersion = "1", dimensions = 3)

        fun client(
            wm: WireMockServer,
            cfg: EmbedConfig = config,
        ): LlmGatewayEmbeddingsClient {
            val http = HttpClient(CIO) { install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) } }
            return LlmGatewayEmbeddingsClient(http, "http://localhost:${wm.port()}", cfg)
        }

        "sends the ttrk- key as an Authorization: Bearer header when configured" {
            val wm =
                WireMockServer(
                    WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort(),
                ).also { it.start() }
            try {
                // The stub matches ONLY when the Authorization header is present — so a passing
                // embed proves the client sent `Bearer ttrk-test` (2.0 /v1 is key-gated).
                wm.stubFor(
                    wmPost(urlPathEqualTo("/v1/embeddings"))
                        .withHeader("Authorization", equalTo("Bearer ttrk-test"))
                        .willReturn(
                            aResponse()
                                .withStatus(200)
                                .withHeader("Content-Type", "application/json")
                                .withBody("""{"data":[{"index":0,"embedding":[0.1,0.2,0.3]}],"model":"bge-m3"}"""),
                        ),
                )
                val http = HttpClient(CIO) { install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) } }
                val keyed = LlmGatewayEmbeddingsClient(http, "http://localhost:${wm.port()}", config, "ttrk-test")
                runBlocking { keyed.embed(listOf("alpha")) }.vectors.size shouldBe 1
            } finally {
                wm.stop()
            }
        }

        "embeds a batch and returns one vector per input (ordered by index)" {
            val wm =
                WireMockServer(
                    WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort(),
                ).also { it.start() }
            try {
                // Deliberately out of order, with extra OpenAI keys — the client must
                // restore submission order by `index` and ignore the unknown keys.
                val body =
                    """
                    {"object":"list","model":"bge-m3","data":[
                      {"object":"embedding","index":1,"embedding":[0.4,0.5,0.6]},
                      {"object":"embedding","index":0,"embedding":[0.1,0.2,0.3]}
                    ]}
                    """.trimIndent()
                wm.stubFor(
                    wmPost(urlPathEqualTo("/v1/embeddings")).willReturn(
                        aResponse()
                            .withStatus(200)
                            .withHeader("Content-Type", "application/json")
                            .withBody(body),
                    ),
                )
                val result = runBlocking { client(wm).embed(listOf("alpha", "beta")) }
                result.vectors.size shouldBe 2
                result.vectors[0].toList() shouldBe listOf(0.1f, 0.2f, 0.3f)
                result.vectors[1].toList() shouldBe listOf(0.4f, 0.5f, 0.6f)
                result.dimensions shouldBe 3
            } finally {
                wm.stop()
            }
        }

        "a dimension mismatch is a config error" {
            val wm =
                WireMockServer(
                    WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort(),
                ).also { it.start() }
            try {
                wm.stubFor(
                    wmPost(urlPathEqualTo("/v1/embeddings")).willReturn(
                        aResponse()
                            .withStatus(200)
                            .withHeader("Content-Type", "application/json")
                            .withBody("""{"data":[{"index":0,"embedding":[0.1,0.2]}],"model":"bge-m3"}"""),
                    ),
                )
                shouldThrow<EmbeddingDimensionMismatch> { runBlocking { client(wm).embed(listOf("alpha")) } }
            } finally {
                wm.stop()
            }
        }

        "a count mismatch (fewer vectors than inputs) throws rather than mis-aligning" {
            val wm =
                WireMockServer(
                    WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort(),
                ).also { it.start() }
            try {
                wm.stubFor(
                    wmPost(urlPathEqualTo("/v1/embeddings")).willReturn(
                        aResponse()
                            .withStatus(200)
                            .withHeader("Content-Type", "application/json")
                            .withBody("""{"data":[{"index":0,"embedding":[0.1,0.2,0.3]}],"model":"bge-m3"}"""),
                    ),
                )
                shouldThrow<EmbeddingCountMismatch> { runBlocking { client(wm).embed(listOf("alpha", "beta")) } }
            } finally {
                wm.stop()
            }
        }

        "an embed HTTP error throws (the service turns this into PENDING)" {
            val wm =
                WireMockServer(
                    WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort(),
                ).also { it.start() }
            try {
                wm.stubFor(wmPost(urlPathEqualTo("/v1/embeddings")).willReturn(aResponse().withStatus(503)))
                shouldThrow<Exception> { runBlocking { client(wm).embed(listOf("alpha")) } }
            } finally {
                wm.stop()
            }
        }

        "asks for the gateway's embeddings tier and keys the vectors by the model the reply names" {
            val wm =
                WireMockServer(
                    WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort(),
                ).also { it.start() }
            try {
                // The stub answers only a request for `embedding`: the tier, never a model name.
                wm.stubFor(
                    wmPost(urlPathEqualTo("/v1/embeddings"))
                        .withRequestBody(matchingJsonPath("$.model", equalTo("embedding")))
                        .willReturn(
                            aResponse()
                                .withStatus(200)
                                .withHeader("Content-Type", "application/json")
                                .withBody(
                                    """{"data":[{"index":0,"embedding":[0.1,0.2,0.3]}],"model":"text-embedding-3-small"}""",
                                ),
                        ),
                )
                val tier = config.copy(modelId = "embedding")
                val result = runBlocking { client(wm, tier).embed(listOf("alpha")) }
                result.modelId shouldBe "text-embedding-3-small"
                result.modelVersion shouldBe "1"
            } finally {
                wm.stop()
            }
        }

        "a reply model that can't be a vector key is refused (it is inlined in the pgvector SQL)" {
            val wm =
                WireMockServer(
                    WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort(),
                ).also { it.start() }
            try {
                wm.stubFor(
                    wmPost(urlPathEqualTo("/v1/embeddings")).willReturn(
                        aResponse()
                            .withStatus(200)
                            .withHeader("Content-Type", "application/json")
                            .withBody("""{"data":[{"index":0,"embedding":[0.1,0.2,0.3]}],"model":"x' OR '1'='1"}"""),
                    ),
                )
                shouldThrow<UnusableEmbeddingModel> { runBlocking { client(wm).embed(listOf("alpha")) } }
            } finally {
                wm.stop()
            }
        }

        "an empty batch short-circuits with no call" {
            val wm =
                WireMockServer(
                    WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort(),
                ).also { it.start() }
            try {
                runBlocking { client(wm).embed(emptyList()) }.vectors.size shouldBe 0
            } finally {
                wm.stop()
            }
        }
    })
