// SPDX-License-Identifier: Apache-2.0
package org.tatrman.llmgateway.provider

import org.tatrman.llmgateway.auth.KeyPrincipal
import org.tatrman.llmgateway.wire.ChatRequest

/** Optional application-owned control for keys that cannot use ordinary paid routes. */
interface ChatCompletionControl {
    fun controls(principal: KeyPrincipal): Boolean

    suspend fun complete(
        request: ControlledCompletion,
        send: suspend () -> ProviderResult,
    ): ProviderResult
}

class ControlledCompletion(
    val principal: KeyPrincipal,
    val turnRefs: List<String>,
    val request: ChatRequest,
    val model: String,
    val target: UpstreamTarget,
    val fallbackConfigured: Boolean,
    val url: String,
    val body: String,
)
