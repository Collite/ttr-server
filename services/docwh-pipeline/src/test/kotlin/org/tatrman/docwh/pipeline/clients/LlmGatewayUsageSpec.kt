// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.clients

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.not
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

/** What the chat client reads of the gateway's answer besides its text, and the cap it sends. */
class LlmGatewayUsageSpec :
    StringSpec({
        val wm = WireMockServer(options().bindAddress("127.0.0.1").dynamicPort())
        val http = pipelineHttpClient()
        beforeSpec { wm.start() }
        afterSpec {
            http.close()
            wm.stop()
        }
        beforeTest { wm.resetAll() }

        val path = urlPathEqualTo("/v1/chat/completions")

        fun client() = HttpLlmGatewayClient(http, "http://localhost:${wm.port()}", "fast")

        fun answers(
            body: String,
            status: Int = 200,
        ) = wm.stubFor(
            post(path).willReturn(
                aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body),
            ),
        )

        "the gateway's usage, cost, cached flag and finish reason are read; one without usage is an answer" {
            answers(
                """{"model":"m-1","cached":true,"choices":[{"message":{"content":"x"},"finish_reason":"length"}],""" +
                    """"usage":{"prompt_tokens":11,"completion_tokens":7,"cost":0.0042,"estimated":false}}""",
            )
            client().chat("s", "u") shouldBe ChatAnswer("x", 11, 7, 0.0042, cached = true, "m-1", "length")
            client().chat("s", "u").cutAtCap shouldBe true
            answers("""{"choices":[{"message":{"content":"x"}}]}""")
            client().chat("s", "u") shouldBe ChatAnswer("x")
            client().complete("s", "u") shouldBe "x"
            answers("""{"model":null,"choices":[{"message":{"content":null},"finish_reason":null}],"usage":null}""")
            client().chat("s", "u") shouldBe ChatAnswer("")
        }

        "max_tokens is sent when a cap is set, and is absent when none is" {
            answers("""{"choices":[{"message":{"content":"x"}}]}""")
            client().chat("s", "u", maxOutputTokens = 300)
            wm.verify(1, postRequestedFor(path).withRequestBody(matchingJsonPath("$.max_tokens", equalTo("300"))))
            client().chat("s", "u")
            wm.verify(1, postRequestedFor(path).withRequestBody(not(matchingJsonPath("$.max_tokens"))))
        }

        "a 4xx is the gateway's refusal, a 5xx is a call that broke off" {
            answers("{}", 429)
            shouldThrow<LlmGatewayRefusedException> { client().chat("s", "u") }
            answers("{}", 502)
            (shouldThrow<IllegalArgumentException> { client().chat("s", "u") } is LlmGatewayRefusedException) shouldBe
                false
        }
    })
