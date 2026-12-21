// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.mcp

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import shared.ktor.mcp.safeMcpTool

/**
 * A refused call is told apart in the pod's log. The wrapper every tool runs under logs the field `errorCode` of
 * the result; the refusal used to carry its code only in `error`, so the line read `errorCode=null`.
 */
class McpRefusalLogSpec :
    FunSpec({
        test("a refused call logs its code through the shared wrapper, not null") {
            val logger = LoggerFactory.getLogger("shared.ktor.mcp.safeMcpTool") as Logger
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            logger.addAppender(appender)
            try {
                val forwarder =
                    LibraryForwarder(
                        HttpClient(
                            MockEngine {
                                respond("{}", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                            },
                        ),
                        "http://docwh-store:7261",
                    )
                val tools = McpTools(forwarder)
                val handler = safeMcpTool("library.getUnit", 5_000) { tools.dispatch("library.getUnit", it) }
                val args =
                    buildJsonObject {
                        put("notebookId", "A")
                        put("id", "-1")
                    }
                val result = handler(CallToolRequest(CallToolRequestParams("library.getUnit", args)))
                result.isError shouldBe true
                val line = appender.list.map { it.formattedMessage }.single { "outcome=error" in it }
                line shouldContain "toolName=library.getUnit"
                line shouldContain "errorCode=\"INVALID_ARGUMENT\""
            } finally {
                logger.detachAppender(appender)
            }
        }
    })
