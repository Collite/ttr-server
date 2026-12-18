// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.clients

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The bound of every call but the compile's chat: CIO's own default, which the store and embed calls always had. */
val CALL_TIMEOUT: Duration = 15.seconds

/**
 * The pipeline's one HTTP client (T8f W5-3): docwh-store, the gateway's embeddings and the compile's chat share it.
 * [HttpTimeout] bounds every call at [CALL_TIMEOUT], so a hung store or embed call never holds a worker longer than it
 * did. Once the plugin is installed CIO's own request timeout no longer applies to any call, so this bound is the only
 * one: never install the plugin without it. The compile's chat call alone raises it, per request
 * ([HttpLlmGatewayClient], `docwh.pipeline.llmgateway.request-timeout`, default 120 s).
 */
fun pipelineHttpClient(): HttpClient =
    HttpClient(CIO) {
        install(ContentNegotiation) { json() }
        install(HttpTimeout) { requestTimeoutMillis = CALL_TIMEOUT.inWholeMilliseconds }
    }
