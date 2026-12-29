// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.llm

import java.net.URI

/** The LLM gateway that answers the calls of a recipe. */
data class LlmConfig(
    val gatewayUrl: URI,
    val gatewayKey: String,
    /** Who pays. The gateway takes it when it begins with the prefix of the key's team. */
    val costCenter: String,
    val completionsPath: String = COMPLETIONS,
    /** The calls under way together, for one step. */
    val callsAtOnce: Int = 4,
    /** A step that would ask about more rows fails before its first call. */
    val maxCallsPerStep: Int = 500,
) {
    init {
        require(
            gatewayUrl.scheme in setOf("http", "https") &&
                gatewayUrl.host != null &&
                gatewayUrl.rawUserInfo == null &&
                gatewayUrl.rawQuery == null &&
                gatewayUrl.rawFragment == null,
        ) { "automation.llm.gatewayUrl must be an http or https URL without user info, query or fragment" }
        require(completionsPath.startsWith("/")) { "automation.llm.completionsPath must begin with /" }
        require(HEADER.matches(gatewayKey)) { "automation.llm.gatewayKey must be one word" }
        require(HEADER.matches(costCenter)) { "automation.llm.costCenter must be one word" }
        require(callsAtOnce > 0) { "automation.llm.callsAtOnce must be positive" }
        require(maxCallsPerStep > 0) { "automation.llm.maxCallsPerStep must be positive" }
    }

    val endpoint: URI get() = URI.create(gatewayUrl.toString().trimEnd('/') + completionsPath)

    override fun toString(): String =
        "LlmConfig(endpoint=$endpoint, gatewayKey=***, costCenter=$costCenter, callsAtOnce=$callsAtOnce, " +
            "maxCallsPerStep=$maxCallsPerStep)"

    companion object {
        const val COMPLETIONS = "/v1/chat/completions"

        /** What a header can carry without being changed. */
        private val HEADER = Regex("[\\x21-\\x7e]+")

        /** Null without a gateway: a recipe that asks an LLM is then refused when it is asked for. */
        fun of(
            gatewayUrl: String?,
            gatewayKey: String?,
            costCenter: String?,
            completionsPath: String? = null,
            callsAtOnce: Int = 4,
            maxCallsPerStep: Int = 500,
        ): LlmConfig? {
            if (gatewayUrl == null) return null
            return LlmConfig(
                requireNotNull(runCatching { URI(gatewayUrl) }.getOrNull()) { "automation.llm.gatewayUrl is no URL" },
                requireNotNull(
                    gatewayKey,
                ) { "automation.llm.gatewayUrl is set, so automation.llm.gatewayKey is required" },
                requireNotNull(
                    costCenter,
                ) { "automation.llm.gatewayUrl is set, so automation.llm.costCenter is required" },
                completionsPath ?: COMPLETIONS,
                callsAtOnce,
                maxCallsPerStep,
            )
        }
    }
}
