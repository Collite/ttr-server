// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.mcp.mcp

import com.auth0.jwt.JWT
import io.ktor.server.application.Application
import io.micrometer.core.instrument.MeterRegistry
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.tatrman.query.mcp.QueryMcpConfig
import org.tatrman.mcp.identity.BearerVerifier
import org.tatrman.mcp.identity.IdentityGate
import org.tatrman.mcp.identity.IdentityPolicy
import org.tatrman.mcp.identity.IdentityResolver
import org.tatrman.mcp.identity.IdentitySource
import org.tatrman.mcp.identity.UserIdentity
import org.tatrman.mcp.identity.Verification
import org.tatrman.query.mcp.identityPolicyOf
import shared.ktor.mcp.McpRequestHeaders
import shared.ktor.mcp.mcpStreamableHttpWithSessionExpiry
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

private val logger = LoggerFactory.getLogger("query-mcp.transport")

/**
 * Mounts the StreamableHTTP MCP transport with [registry]'s tools.
 *
 * Cancellation: when the StreamableHTTP transport disconnects, the SDK
 * cancels the coroutine running the in-flight handler; that cancellation
 * propagates to upstream gRPC streams via the standard Flow collector
 * cancellation pathway (see `tools/query-mcp/.../upstream/UpstreamClients.kt`).
 *
 * Identity: each tool call reads the `Authorization` / `X-User-Id` of the HTTP request it serves
 * from [McpRequestHeaders], which the application installs with `installMcpRequestHeaders()`. It
 * rides the request's coroutine, so a call that resumes on another thread still reads its own
 * caller's headers (it used to be a thread-local; see [McpRequestHeaders] for why that was wrong).
 *
 * Sessions (ttr-server#201): a session no request has used for `cfg.sessionIdleTimeoutSeconds` is
 * closed, and a `DELETE` ends one at once, so a client that opens a session per call and never ends
 * it cannot pile them up. See [mcpStreamableHttpWithSessionExpiry].
 *
 * @param verifier LR G2b — when set, the gate verifies the bearer (and trusts nothing else:
 *   [identityPolicyOf]); the HTTP interceptor has already answered 401 for one that fails.
 */
fun Application.installQueryMcp(
    cfg: QueryMcpConfig,
    registry: ToolRegistry,
    verifier: BearerVerifier? = null,
    metrics: MeterRegistry? = null,
) {
    val policy = identityPolicyOf(verifier)
    val scopedWorld = cfg.security.scopedQueryWorld
    val scopedVerifier = if (scopedWorld.isNotEmpty()) requireNotNull(verifier) else null
    val server =
        Server(
            serverInfo = Implementation(name = "query-mcp", version = "0.1.0"),
            options =
                ServerOptions(
                    handlerCoroutineContext = McpRequestHeaders.handlerCoroutineContext,
                    capabilities =
                        ServerCapabilities(
                            tools = ServerCapabilities.Tools(listChanged = false),
                        ),
                ),
        )

    for (tool in registry.all()) {
        server.addTool(
            name = tool.name,
            description = tool.description,
            inputSchema = tool.inputSchema,
            outputSchema = tool.outputSchema,
        ) { request ->
            val headers = McpRequestHeaders.current()
            if (scopedVerifier != null && tool.name == "query") {
                return@addTool tool.executeScopedQuery(request, headers, scopedWorld, scopedVerifier)
            }
            val authHeader = headers.authorization
            val userIdHeader = headers.userId
            val argUserId =
                runCatching {
                    request.params.arguments
                        ?.let { args ->
                            (args as? kotlinx.serialization.json.JsonObject)
                                ?.get("user_id")
                                ?.let { el ->
                                    (el as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNullIfNotString()
                                }
                        }
                }.getOrNull()
            // The OBO identity gate (kantheon-security §2/§2.1) — pure decision in
            // IdentityGate so the fail-closed behavior is unit-tested. Rejects spoofing
            // (token vs user_id conflict) and, when identity is required, missing identity
            // (incl. a service-account token with no user claim).
            when (
                val decision =
                    withContext(Dispatchers.IO) {
                        IdentityGate.decide(
                            authHeader,
                            userIdHeader,
                            argUserId,
                            cfg.security.requireIdentity,
                            policy = policy,
                            verifier = verifier,
                        )
                    }
            ) {
                is IdentityGate.Decision.Reject -> {
                    logger.warn("Identity gate rejected tool '{}': {}", tool.name, decision.code)
                    return@addTool buildErrorResult(
                        toolName = tool.name,
                        code = decision.code,
                        message = decision.message,
                    )
                }
                is IdentityGate.Decision.Allow -> tool.execute(request, decision.identity)
            }
        }
    }

    logger.info(
        "MCP transport bound at default path with {} tools: {}",
        registry.all().size,
        registry.all().joinToString { it.name },
    )
    mcpStreamableHttpWithSessionExpiry(idleTimeout = cfg.sessionIdleTimeoutSeconds.seconds) { server }
    metrics?.gauge("query_mcp_open_sessions", server) { it.sessions.size.toDouble() }
}

private fun kotlinx.serialization.json.JsonPrimitive.contentOrNullIfNotString(): String? =
    if (isString) content else null

/** Present only while executing a verified scoped query. Never stored in the MCP session. */
internal class QueryRunAuthorization(
    val value: String,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<QueryRunAuthorization>
}

private suspend fun McpTool.executeScopedQuery(
    request: CallToolRequest,
    headers: McpRequestHeaders,
    world: String,
    verifier: BearerVerifier,
): CallToolResult {
    val args = request.params.arguments
    if (args?.stringFieldOrNull("world") != world) {
        return buildErrorResult(name, "scoped_world_required", "Supply the world configured for this Query endpoint.")
    }
    val token =
        IdentityResolver.bearerTokenOf(headers.authorization)
            ?: return buildErrorResult(name, "missing_user_identity", "A signed caller token is required.")
    if (withContext(Dispatchers.IO) { verifier.verify(token) } != Verification.Valid) {
        return buildErrorResult(name, "invalid_token", "The caller token was not accepted.")
    }
    val subject =
        JWT.decode(token).subject?.takeIf { it.isNotBlank() }
            ?: return buildErrorResult(name, "missing_user_identity", "The signed token must contain a subject.")
    if ((headers.userId != null && headers.userId != subject) ||
        (args.containsKey("user_id") && args.stringFieldOrNull("user_id") != subject)
    ) {
        return buildErrorResult(name, "identity_conflict", "The asserted caller ID must equal the signed subject.")
    }
    val roles = IdentityResolver.resolve(headers.authorization, null, null, IdentityPolicy.TOKEN_ONLY)?.roles.orEmpty()
    return withContext(QueryRunAuthorization("Bearer $token")) {
        execute(request, UserIdentity(subject, roles, IdentitySource.TOKEN))
    }
}
