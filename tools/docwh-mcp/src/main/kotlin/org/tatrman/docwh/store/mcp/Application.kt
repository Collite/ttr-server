// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.mcp

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.server.application.serverConfig
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.EngineConnectorBuilder
import io.ktor.server.engine.embeddedServer
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.tatrman.capabilities.client.CapabilitiesClient
import shared.ktor.mcp.McpKtorConfig
import shared.ktor.mcp.McpTelemetry
import shared.ktor.mcp.installMcpKtorBase
import shared.ktor.mcp.mountMcpStreamableHttp
import shared.ktor.mcp.safeMcpTool
import shared.ktor.serveUntilStopped

private val log = LoggerFactory.getLogger("docwh-mcp")

/**
 * Thin MCP wrapper over the docwh-store read/RAG/browse surface.
 * Streamable-HTTP at `POST /mcp`; forwards `library.*` calls with the caller bearer.
 * Only `library.getContext` can use the retrieval upstream. Registers the
 * `library.*:v1` `ToolCapability` manifests with capabilities-mcp (heartbeat).
 */
fun main(): Unit =
    runBlocking {
        val config = ConfigFactory.load()
        val port = config.getInt("docwh-mcp.port")
        val telemetry = McpTelemetry("docwh-mcp", "http")

        val storeBase =
            "http://${config.getString("docwh-mcp.store-http.host")}:" +
                config.getInt("docwh-mcp.store-http.port")
        val http = HttpClient(CIO)
        val retrieval = config.getConfig("docwh.mcp.retrieval")
        val forwarder =
            LibraryForwarder(
                http,
                storeBase,
                retrievalUpstream = retrieval.getString("upstream"),
                retrievalDeadlineMs = retrieval.getLong("deadline-ms"),
            )
        val meters =
            io.micrometer.prometheusmetrics.PrometheusMeterRegistry(
                io.micrometer.prometheusmetrics.PrometheusConfig.DEFAULT,
            )
        val tools =
            McpTools(
                forwarder,
                org.tatrman.docwh.store.mcp.rls
                    .MartRlsGuard(forwarder, meters, mcpAdminRole(config)),
                // The mart writes, once the admin check passed (empty: the caller's bearer)
                config.getString("docwh-mcp.store-http.service-token"),
            )

        registerWithCapabilities(config)

        val mcpConfig = McpKtorConfig(serviceName = "docwh-mcp", serverPort = port)
        val appConfig =
            serverConfig {
                module {
                    installMcpKtorBase(mcpConfig, telemetry.openTelemetrySdk)
                    val server = buildDocwhMcpServer(tools)
                    mountMcpStreamableHttp { server }
                }
            }

        log.info("docwh-mcp listening on :{} (library.* → {})", port, storeBase)
        embeddedServer(
            factory = ServerCIO,
            rootConfig = appConfig,
            configure = {
                connectors.add(
                    EngineConnectorBuilder().apply {
                        this.port = port
                        this.host = "0.0.0.0"
                    },
                )
            },
        ).serveUntilStopped()
    }

internal fun buildDocwhMcpServer(tools: McpTools): Server {
    val server =
        Server(
            serverInfo = Implementation(name = "docwh-mcp", version = "0.1.0"),
            options =
                ServerOptions(
                    capabilities =
                        ServerCapabilities(
                            tools = ServerCapabilities.Tools(listChanged = false),
                        ),
                ),
        )
    tools.all.forEach { tool ->
        server.addTool(
            name = tool.name,
            description = tool.description ?: "",
            inputSchema = tool.inputSchema,
        ) { request ->
            safeMcpTool(tool.name, 60_000) { tools.dispatch(tool.name, it) }(request)
        }
    }
    return server
}

/** The realm role for the admin scope and the mart writes (`docwh.mcp.auth.admin-role`); unset or blank is the default. */
internal fun mcpAdminRole(config: Config): String {
    val default = org.tatrman.docwh.store.mcp.rls.MartRls.ADMIN_ROLE
    return (if (config.hasPath("docwh.mcp.auth.admin-role")) config.getString("docwh.mcp.auth.admin-role") else default)
        .ifBlank { default }
}

/**
 * Register the `library.*:v1` manifests with capabilities-mcp (warn-and-continue;
 * background heartbeat). Set `CAPABILITIES_MCP_URL` to enable.
 */
internal fun registerWithCapabilities(config: Config) {
    val endpoint =
        System.getenv("CAPABILITIES_MCP_URL")
            ?: if (config.hasPath("capabilities-mcp.url")) config.getString("capabilities-mcp.url") else ""
    val key = "docwh-mcp.service-endpoint"
    val advertised = if (config.hasPath(key)) config.getString(key) else null
    val capabilities = ManifestLoader(advertised).loadAll()
    if (endpoint.isBlank() || capabilities.isEmpty()) {
        log.info(
            "capabilities-mcp registration skipped (endpoint blank or no manifests); {} library.* manifests loaded",
            capabilities.size,
        )
        return
    }
    capabilities.forEach { cap ->
        CapabilitiesClient.startupRegisterRecovering(capability = cap, endpoint = endpoint)
        log.info("docwh-mcp registering '{}'", cap.tool.capabilityId)
    }
}
