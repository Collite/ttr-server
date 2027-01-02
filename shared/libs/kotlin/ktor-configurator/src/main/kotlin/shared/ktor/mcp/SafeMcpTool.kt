// SPDX-License-Identifier: Apache-2.0
package shared.ktor.mcp

import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.milliseconds

private val logger = org.slf4j.LoggerFactory.getLogger("shared.ktor.mcp.safeMcpTool")

fun Map<String, Long>.timeoutFor(
    name: String,
    default: Long,
): Long = this[name] ?: default

/**
 * Runs the tool [name] with a time limit and turns what it throws into a result: a [ToolArgumentException] with its own
 * words, anything else as an [UnexpectedError], whose words are in the log only.
 */
suspend fun safeMcpTool(
    name: String,
    timeoutMs: Long,
    block: suspend (CallToolRequest) -> CallToolResult,
): suspend (CallToolRequest) -> CallToolResult =
    { request ->
        val startNs = System.nanoTime()
        try {
            withTimeout(timeoutMs.milliseconds) {
                block(request)
            }.also { result ->
                val durationMs = (System.nanoTime() - startNs) / 1_000_000
                val errorCode = result.structuredContent?.get("errorCode")?.toString()
                if (result.isError == true) {
                    logger.warn(
                        "toolName={} durationMs={} outcome=error errorCode={}",
                        name,
                        durationMs,
                        errorCode,
                    )
                } else {
                    logger.info("toolName={} durationMs={} outcome=ok", name, durationMs)
                }
            }
        } catch (t: TimeoutCancellationException) {
            val durationMs = (System.nanoTime() - startNs) / 1_000_000
            logger.warn("toolName={} durationMs={} outcome=timeout errorCode=TIMEOUT", name, durationMs)
            CallToolResult(
                isError = true,
                content =
                    listOf(
                        TextContent(
                            text = "Tool '$name' timed out after $timeoutMs ms",
                        ),
                    ),
                structuredContent =
                    buildJsonObject {
                        put("errorCode", "TIMEOUT")
                        put("error", "Tool '$name' timed out after $timeoutMs ms")
                        put("message", "Tool '$name' timed out after $timeoutMs ms")
                        put(
                            "extras",
                            buildJsonObject {
                                put("tool", name)
                            },
                        )
                    },
            )
        } catch (refused: ToolArgumentException) {
            val durationMs = (System.nanoTime() - startNs) / 1_000_000
            logger.warn("toolName={} durationMs={} outcome=error errorCode=INVALID_ARGUMENT", name, durationMs)
            CallToolResult(
                isError = true,
                content = listOf(TextContent(text = refused.message)),
                structuredContent =
                    buildJsonObject {
                        put("errorCode", "INVALID_ARGUMENT")
                        put("error", refused.message)
                        put("message", refused.message)
                        put(
                            "extras",
                            buildJsonObject {
                                put("tool", name)
                            },
                        )
                    },
            )
        } catch (t: Throwable) {
            val durationMs = (System.nanoTime() - startNs) / 1_000_000
            val unexpected =
                UnexpectedError.logged(
                    logger,
                    "toolName=$name durationMs=$durationMs outcome=error errorCode=EXECUTION_ERROR",
                    t,
                )
            CallToolResult(
                isError = true,
                content =
                    listOf(
                        TextContent(
                            text = "Tool '$name' failed: ${unexpected.message}",
                        ),
                    ),
                structuredContent =
                    buildJsonObject {
                        put("errorCode", "EXECUTION_ERROR")
                        // Callers take `error` for a code, so the number is not in it.
                        put("error", UnexpectedError.SENTENCE)
                        put("message", unexpected.message)
                        put("number", unexpected.number)
                        put(
                            "extras",
                            buildJsonObject {
                                put("tool", name)
                            },
                        )
                    },
            )
        }
    }
