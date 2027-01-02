// SPDX-License-Identifier: Apache-2.0
package shared.ktor.mcp

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.opentelemetry.api.OpenTelemetry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory

private const val SECRET = "jdbc:postgresql://db.internal:5432/app refused the user reader"

/** An error nobody foresaw: the caller gets a fixed sentence and a number, the log has the words beside the number. */
class UnexpectedErrorSpec :
    StringSpec({
        suspend fun logged(
            name: String,
            block: suspend () -> Unit,
        ): List<ILoggingEvent> {
            val logger = LoggerFactory.getLogger(name) as Logger
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            logger.addAppender(appender)
            try {
                block()
            } finally {
                logger.detachAppender(appender)
            }
            return appender.list.toList()
        }

        fun List<ILoggingEvent>.shouldHoldTheWordsWith(number: String) {
            val line = single { it.throwableProxy != null }
            line.formattedMessage shouldContain number
            line.throwableProxy.message shouldBe SECRET
        }

        suspend fun call(failure: Throwable): Pair<CallToolResult, List<ILoggingEvent>> {
            lateinit var result: CallToolResult
            val lines =
                logged("shared.ktor.mcp.safeMcpTool") {
                    result =
                        safeMcpTool("look", 5_000) { throw failure }(
                            CallToolRequest(CallToolRequestParams("look", JsonObject(emptyMap()))),
                        )
                }
            return result to lines
        }

        "a tool that fails says neither the words nor the class of the exception" {
            val (result, lines) = call(IllegalStateException(SECRET))
            val said = result.structuredContent.shouldNotBeNull()
            val number = said["number"].shouldNotBeNull().jsonPrimitive.content
            number shouldBe Regex("[0-9a-f]{8}").matchEntire(number)?.value

            result.isError shouldBe true
            (result.content.single() as TextContent).text shouldBe
                "Tool 'look' failed: An unexpected error. Number for the operator: $number."
            // callers take `error` for a code: it is the same each time, and the number stands beside it
            said["error"]?.jsonPrimitive?.content shouldBe "An unexpected error."
            said["errorCode"]?.jsonPrimitive?.content shouldBe "EXECUTION_ERROR"
            said["message"]?.jsonPrimitive?.content shouldBe "An unexpected error. Number for the operator: $number."
            said["extras"]
                ?.jsonObject
                ?.get("tool")
                ?.jsonPrimitive
                ?.content shouldBe "look"
            lines.shouldHoldTheWordsWith(number)
        }

        "two failures have two numbers" {
            val numbers = List(2) { call(IllegalStateException(SECRET)).first.structuredContent?.get("number") }
            numbers.toSet().size shouldBe 2
        }

        "an error outside of a tool is a 500 without the words and the class" {
            testApplication {
                application {
                    installMcpKtorBase(
                        McpKtorConfig("unexpected", 0, readinessProbe = { throw IllegalStateException(SECRET) }),
                        OpenTelemetry.noop(),
                    )
                }
                lateinit var body: String
                val lines =
                    logged("unexpected-mcp-server") {
                        val response = client.get("/ready")
                        response.status shouldBe HttpStatusCode.InternalServerError
                        body = response.bodyAsText()
                    }
                body shouldNotContain "jdbc"
                body shouldNotContain "IllegalState"
                val said = Json.parseToJsonElement(body).jsonObject
                said.keys shouldBe setOf("error", "type", "number")
                said["error"]?.jsonPrimitive?.content shouldBe "An unexpected error."
                said["type"]?.jsonPrimitive?.content shouldBe "InternalServerError"
                lines.shouldHoldTheWordsWith(said["number"].shouldNotBeNull().jsonPrimitive.content)
            }
        }
    })
