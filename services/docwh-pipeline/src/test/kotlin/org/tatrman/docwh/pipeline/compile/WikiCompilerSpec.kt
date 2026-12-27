// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.compile

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.post as wmPost
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.tatrman.docwh.store.v1.PageKind
import org.tatrman.docwh.pipeline.clients.HttpLlmGatewayClient
import org.tatrman.docwh.pipeline.clients.pipelineHttpClient

/**
 * The WikiCompiler against a Wiremock'd LLM gateway. Source
 * parts → ENTITY/CONCEPT/SUMMARY page drafts with `derivedFromParts` provenance;
 * a malformed/failed LLM response degrades to a mechanical SUMMARY (never crashes
 * the run).
 */
class WikiCompilerSpec :
    StringSpec({
        val parts = listOf(PartInput(8, "Kaufland is a retail chain."), PartInput(9, "It operates many stores."))

        fun compilerFor(wm: WireMockServer): WikiCompiler =
            WikiCompiler(HttpLlmGatewayClient(pipelineHttpClient(), "http://localhost:${wm.port()}", "sonnet"))

        fun wiremock() =
            WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort()).also {
                it.start()
            }

        "source parts compile into ENTITY/SUMMARY pages with provenance" {
            val wm = wiremock()
            try {
                wm.stubFor(
                    wmPost(urlPathEqualTo("/v1/chat/completions")).willReturn(
                        aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(
                            """{"choices":[{"message":{"content":"[{\"kind\":\"ENTITY\",\"title\":\"Kaufland\",\"contentMd\":\"# Kaufland\",\"derivedFromParts\":[8,9],\"entityType\":\"customer\",\"entityLabel\":\"Kaufland\"},{\"kind\":\"SUMMARY\",\"title\":\"Overview\",\"contentMd\":\"...\",\"derivedFromParts\":[8,9]}]"}}]}""",
                        ),
                    ),
                )
                val drafts = runBlocking { compilerFor(wm).compile(parts).pages }
                drafts.map { it.kind } shouldContainExactly listOf(PageKind.ENTITY, PageKind.SUMMARY)
                val entity = drafts.first { it.kind == PageKind.ENTITY }
                entity.derivedFromParts shouldContainExactly listOf(8L, 9L)
                entity.conceptRef!!.displayLabel shouldBe "Kaufland"
                entity.conceptRef!!.entityId shouldBe "wiki:kaufland"
                entity.conceptRef!!.metadataQname shouldBe "" // §6 seam — empty at v1
            } finally {
                wm.stop()
            }
        }

        "generated provider metadata preserves an ENTITY compile and its provenance" {
            val content =
                """
                [{
                  "kind": "ENTITY",
                  "title": "Synthetic entity",
                  "contentMd": "# Synthetic entity",
                  "derivedFromParts": [8, 9],
                  "entityType": "customer",
                  "entityLabel": "Synthetic entity"
                }]
                """.trimIndent()
            val response =
                buildJsonObject {
                    putJsonObject("usage") {
                        put("prompt_tokens", 12)
                        put("completion_tokens", 8)
                        put("total_tokens", 20)
                    }
                    putJsonArray("choices") {
                        addJsonObject {
                            put("finish_reason", "stop")
                            putJsonObject("content_filter_results") {
                                putJsonObject("violence") {
                                    put("filtered", false)
                                    put("severity", "safe")
                                }
                            }
                            putJsonObject("message") { put("content", content) }
                        }
                    }
                }
            val wm = wiremock()
            try {
                wm.stubFor(
                    wmPost(urlPathEqualTo("/v1/chat/completions")).willReturn(
                        aResponse()
                            .withStatus(200)
                            .withHeader("Content-Type", "application/json")
                            .withBody(response.toString()),
                    ),
                )
                val entity = runBlocking { compilerFor(wm).compile(parts).pages }.single()
                entity.kind shouldBe PageKind.ENTITY
                entity.contentMd shouldBe "# Synthetic entity"
                entity.derivedFromParts shouldContainExactly listOf(8L, 9L)
                entity.conceptRef!!.displayLabel shouldBe "Synthetic entity"
            } finally {
                wm.stop()
            }
        }

        "a malformed LLM response degrades to a mechanical SUMMARY" {
            val wm = wiremock()
            try {
                wm.stubFor(
                    wmPost(urlPathEqualTo("/v1/chat/completions")).willReturn(
                        aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(
                            """{"choices":[{"message":{"content":"not valid json at all"}}]}""",
                        ),
                    ),
                )
                val drafts = runBlocking { compilerFor(wm).compile(parts).pages }
                drafts.size shouldBe 1
                drafts.first().kind shouldBe PageKind.SUMMARY
                drafts.first().derivedFromParts shouldContainExactly listOf(8L, 9L)
            } finally {
                wm.stop()
            }
        }

        "an LLM error degrades to a mechanical SUMMARY (the corpus stays queryable)" {
            val wm = wiremock()
            try {
                wm.stubFor(wmPost(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse().withStatus(503)))
                val drafts = runBlocking { compilerFor(wm).compile(parts).pages }
                drafts.size shouldBe 1
                drafts.first().kind shouldBe PageKind.SUMMARY
            } finally {
                wm.stop()
            }
        }
    })
