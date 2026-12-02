// SPDX-License-Identifier: Apache-2.0
package shared.ktor.mcp

import io.ktor.server.application.Application
import io.ktor.server.routing.RoutingContext
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

internal const val DEFAULT_MCP_MAX_SESSIONS = 10_000

/** Mounts stateful MCP with the SDK's default Host and Origin checks on local runs. */
fun Application.mountMcpStreamableHttp(
    path: String = "/mcp",
    sessionIdleTimeout: Duration = 30.minutes,
    maxSessions: Int = DEFAULT_MCP_MAX_SESSIONS,
    block: RoutingContext.() -> Server,
) {
    val protection =
        environment.config.propertyOrNull("mcp.dns-rebinding-protection")?.getString()
            ?: System.getenv("MCP_DNS_REBINDING_PROTECTION")
    mcpStreamableHttp(
        path = path,
        enableDnsRebindingProtection = protection?.toBooleanStrict() ?: true,
        sessionIdleTimeout = sessionIdleTimeout,
        maxSessions = maxSessions,
        block = block,
    )
}
