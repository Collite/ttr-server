// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.mcp

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory

/** Resolved configuration block for the query-mcp service. */
data class QueryMcpConfig(
    val serverPort: Int,
    val mcpTransport: String,
    val mcpPath: String,
    val upstream: Upstream,
    val limits: Limits,
    val security: Security,
    val toolTimeoutsMs: Map<String, Long>,
    /** DF-ME02-CACHE — TTL for in-process caching of attribute decorations in GrpcMetadataClient. */
    val metadataDecorationCacheTtlSeconds: Long = 30L,
    /**
     * ttr-server#201 — an MCP session no request has used for this long is closed, whatever the
     * client does. A request in flight is never cut; the clock restarts when it ends.
     */
    val sessionIdleTimeoutSeconds: Long = DEFAULT_SESSION_IDLE_TIMEOUT_SECONDS,
    val serverBindAddress: String = DEFAULT_BIND_ADDRESS,
) {
    init {
        require(serverBindAddress.isNotBlank()) { "server.bind-address must not be blank" }
        require(security.scopedQueryWorld.isEmpty() || serverBindAddress == "127.0.0.1") {
            "scoped Query MCP requires server.bind-address=127.0.0.1"
        }
        require(sessionIdleTimeoutSeconds > 0) {
            "query-mcp.mcp.session-idle-timeout-seconds must be positive: $sessionIdleTimeoutSeconds"
        }
    }

    data class GrpcEndpoint(
        val host: String,
        val port: Int,
        val deadlineSeconds: Long,
    )

    data class Upstream(
        val queryRunner: GrpcEndpoint,
        val translator: GrpcEndpoint,
        val validator: GrpcEndpoint,
        val metadata: GrpcEndpoint,
    )

    data class Limits(
        val rowLimitDefault: Int,
        val rowLimitMax: Int,
        val requestTimeoutSeconds: Long,
        val maxMessageBytes: Int,
    )

    data class Security(
        val requireIdentity: Boolean,
        /** LR G2b — verify the bearer's RS256 signature, `iss` and `exp` before trusting any claim. */
        val verifySignature: Boolean = false,
        val issuer: String = "",
        /** Blank = `<issuer>/protocol/openid-connect/certs`. */
        val jwksUri: String = "",
        /** Blank = `aud` is not checked. */
        val audience: String = "",
        /** Nonempty opts this instance into signed caller forwarding for this exact Query world. */
        val scopedQueryWorld: String = "",
    ) {
        init {
            if (scopedQueryWorld.isNotEmpty()) {
                require(
                    scopedQueryWorld.isNotBlank() && verifySignature && issuer.isNotBlank() && audience.isNotBlank(),
                ) {
                    "query-mcp.security.scoped-query-world requires a world, signature verification, issuer and audience"
                }
            }
        }
    }

    companion object {
        private const val DEFAULT_BIND_ADDRESS = "0.0.0.0"

        const val DEFAULT_SESSION_IDLE_TIMEOUT_SECONDS: Long = 600L

        fun load(config: Config = ConfigFactory.load()): QueryMcpConfig {
            val root = config.getConfig("query-mcp")
            return QueryMcpConfig(
                serverPort = config.getString("server.port").toInt(),
                serverBindAddress =
                    if (config.hasPath(
                            "server.bind-address",
                        )
                    ) {
                        config.getString("server.bind-address")
                    } else {
                        DEFAULT_BIND_ADDRESS
                    },
                mcpTransport = root.getString("mcp.transport"),
                mcpPath = root.getString("mcp.path"),
                upstream =
                    Upstream(
                        queryRunner = endpointOf(root.getConfig("upstream.query")),
                        translator = endpointOf(root.getConfig("upstream.translate")),
                        validator = endpointOf(root.getConfig("upstream.validate")),
                        metadata = endpointOf(root.getConfig("upstream.metadata")),
                    ),
                limits =
                    Limits(
                        rowLimitDefault = root.getInt("limits.row-limit-default"),
                        rowLimitMax = root.getInt("limits.row-limit-max"),
                        requestTimeoutSeconds = root.getLong("limits.request-timeout-seconds"),
                        maxMessageBytes = root.getInt("limits.max-message-bytes"),
                    ),
                security =
                    Security(
                        requireIdentity = root.getBoolean("security.require-identity"),
                        verifySignature = root.getBoolean("security.verify-signature"),
                        issuer = root.getString("security.issuer"),
                        jwksUri = root.getString("security.jwks-uri"),
                        audience = root.getString("security.audience"),
                        scopedQueryWorld =
                            if (root.hasPath(
                                    "security.scoped-query-world",
                                )
                            ) {
                                root.getString("security.scoped-query-world")
                            } else {
                                ""
                            },
                    ),
                toolTimeoutsMs =
                    root
                        .getConfig("tool-timeouts")
                        .entrySet()
                        .associate {
                            it.key to
                                it.value
                                    .unwrapped()
                                    .toString()
                                    .toLong()
                        },
                metadataDecorationCacheTtlSeconds =
                    if (root.hasPath("upstream.metadata.decoration-cache-ttl-seconds")) {
                        root.getLong("upstream.metadata.decoration-cache-ttl-seconds")
                    } else {
                        30L
                    },
                sessionIdleTimeoutSeconds =
                    if (root.hasPath("mcp.session-idle-timeout-seconds")) {
                        root.getLong("mcp.session-idle-timeout-seconds")
                    } else {
                        DEFAULT_SESSION_IDLE_TIMEOUT_SECONDS
                    },
            )
        }

        private fun endpointOf(c: Config): GrpcEndpoint =
            GrpcEndpoint(
                host = c.getString("host"),
                port = c.getString("port").toInt(),
                deadlineSeconds = c.getLong("deadline-seconds"),
            )
    }
}
