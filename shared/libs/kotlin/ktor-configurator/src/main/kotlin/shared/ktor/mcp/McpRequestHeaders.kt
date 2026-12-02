// SPDX-License-Identifier: Apache-2.0
package shared.ktor.mcp

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.request.header
import io.opentelemetry.context.Context
import io.opentelemetry.context.Scope
import kotlinx.coroutines.CopyableThreadContextElement
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

private val inboundHeaders = ThreadLocal<McpRequestHeaders>()

/** The identity-bearing headers of one inbound HTTP request, available throughout its handler. */
class McpRequestHeaders(
    val authorization: String?,
    val userId: String?,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<McpRequestHeaders> {
        private val NONE = McpRequestHeaders(authorization = null, userId = null)

        /** SDK handler context for HTTP tools that read the caller's headers. */
        val handlerCoroutineContext: CoroutineContext = Dispatchers.Default + McpHandlerContext.capture

        /** Outside an inbound request both headers are absent, allowing the identity gate to fail closed. */
        suspend fun current(): McpRequestHeaders {
            val context = currentCoroutineContext()
            return context[Key] ?: context[McpHandlerContext]?.headers ?: NONE
        }
    }

    /** Never prints a credential — this element ends up in coroutine debug dumps. */
    override fun toString(): String =
        "McpRequestHeaders(authorization=${presence(authorization)}, userId=${presence(userId)})"

    private fun presence(value: String?): String = if (value == null) "absent" else "present"
}

/**
 * The SDK launches each post-handshake handler from its connection scope, using the HTTP
 * request's thread to start the launch. Copy that call's immutable context at launch time.
 * Handler code and its children then read the snapshot even after dispatcher switches.
 */
@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
private class McpHandlerContext(
    val headers: McpRequestHeaders?,
    private val trace: Context?,
    private val captureOnLaunch: Boolean = false,
) : AbstractCoroutineContextElement(Key),
    CopyableThreadContextElement<Scope?> {
    companion object Key : CoroutineContext.Key<McpHandlerContext> {
        val capture = McpHandlerContext(headers = null, trace = null, captureOnLaunch = true)
    }

    override fun copyForChild(): McpHandlerContext =
        if (captureOnLaunch) McpHandlerContext(inboundHeaders.get(), Context.current()) else this

    override fun mergeForChild(overwritingElement: CoroutineContext.Element): CoroutineContext = overwritingElement

    override fun updateThreadContext(context: CoroutineContext): Scope? = trace?.makeCurrent()

    override fun restoreThreadContext(
        context: CoroutineContext,
        oldState: Scope?,
    ) {
        oldState?.close()
    }
}

/** Installs the call context before the MCP transport dispatches a tool. */
fun Application.installMcpRequestHeaders() {
    intercept(ApplicationCallPipeline.Plugins) {
        val headers =
            McpRequestHeaders(
                authorization = context.request.header("Authorization"),
                userId = context.request.header("X-User-Id"),
            )
        withContext(headers + inboundHeaders.asContextElement(headers)) { proceed() }
    }
}
