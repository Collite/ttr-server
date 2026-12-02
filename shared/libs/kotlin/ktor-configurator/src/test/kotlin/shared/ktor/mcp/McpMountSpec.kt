// SPDX-License-Identifier: Apache-2.0
package shared.ktor.mcp

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities

class McpMountSpec :
    StringSpec({
        "the default rejects a foreign Host and accepts localhost" {
            testApplication {
                mountDoor()

                initialize("foreign.invalid").status shouldBe HttpStatusCode.Forbidden
                val local = initialize("localhost")
                local.status shouldBe HttpStatusCode.OK
                local.headers["Mcp-Session-Id"].shouldNotBeNull()
            }
        }

        "cluster service names work when protection is disabled" {
            testApplication {
                environment { config = MapApplicationConfig("mcp.dns-rebinding-protection" to "false") }
                mountDoor()

                val cluster = initialize("query-mcp.ttr-server.svc.cluster.local")
                cluster.status shouldBe HttpStatusCode.OK
                cluster.headers["Mcp-Session-Id"].shouldNotBeNull()
            }
        }

        "GET without a session id returns 400" {
            testApplication {
                mountDoor()

                client
                    .get("/mcp") {
                        header(HttpHeaders.Host, "localhost")
                        header(HttpHeaders.Accept, ContentType.Text.EventStream.toString())
                    }.status shouldBe HttpStatusCode.BadRequest
            }
        }
    })

private fun ApplicationTestBuilder.mountDoor() {
    application {
        val server =
            Server(
                serverInfo = Implementation(name = "mount-spec", version = "0"),
                options = ServerOptions(capabilities = ServerCapabilities()),
            )
        mountMcpStreamableHttp { server }
    }
}

private suspend fun ApplicationTestBuilder.initialize(host: String) =
    client.post("/mcp") {
        header(HttpHeaders.Host, host)
        header(HttpHeaders.Accept, "application/json, text/event-stream")
        contentType(ContentType.Application.Json)
        setBody(
            """
            {"jsonrpc":"2.0","id":1,"method":"initialize","params":{
              "protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"test","version":"0"}
            }}
            """.trimIndent(),
        )
    }
