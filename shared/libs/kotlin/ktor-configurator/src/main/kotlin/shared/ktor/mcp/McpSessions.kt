// SPDX-License-Identifier: Apache-2.0
package shared.ktor.mcp

import io.ktor.server.application.Application
import io.ktor.server.routing.RoutingContext
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlin.time.Duration

/** Mounts MCP with an explicit idle timeout. The SDK tracks, expires and caps sessions. */
fun Application.mcpStreamableHttpWithSessionExpiry(
    path: String = "/mcp",
    idleTimeout: Duration,
    maxSessions: Int = DEFAULT_MCP_MAX_SESSIONS,
    block: RoutingContext.() -> Server,
) {
    mountMcpStreamableHttp(
        path = path,
        sessionIdleTimeout = idleTimeout,
        maxSessions = maxSessions,
        block = block,
    )
}
