// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.Hook
import io.ktor.server.application.call
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.auth.AuthenticationChecked
import io.ktor.server.auth.principal
import io.ktor.server.request.ApplicationReceivePipeline
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.routing.Route
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.Caller

/**
 * Every route below this one takes a body of at most [most] bytes; a larger one is `413 request_too_large`, and [refused]
 * is told of it. A length that the caller names is looked at after its token and before the body; whatever it names, no more
 * than one byte over the limit is kept in memory.
 */
fun Route.bodiesUpTo(
    most: Int,
    refused: (caller: Caller, path: String, code: String) -> Unit,
) {
    install(BodyLimit) {
        this.most = most.toLong()
        this.refused = refused
    }
}

/** This route counts its body itself. */
internal fun Route.countsItsBody() {
    install(BodyLimit) { most = null }
}

internal class BodyLimitSettings {
    var most: Long? = null
    var refused: (Caller, String, String) -> Unit = { _, _, _ -> }
}

/** Of the ones on the way to a route only the nearest works. */
internal val BodyLimit =
    createRouteScopedPlugin("BodyLimit", ::BodyLimitSettings) {
        val most = pluginConfig.most ?: return@createRouteScopedPlugin
        val refused = pluginConfig.refused

        suspend fun refuse(
            call: ApplicationCall,
            caller: Caller,
        ): Nothing {
            val code = RequestErrorCode.REQUEST_TOO_LARGE
            withContext(Dispatchers.IO) { refused(caller, call.request.path(), code.code) }
            throw RequestRefused(
                code,
                "the body of the request is larger than $most bytes",
                buildJsonObject { put("maxRequestBytes", most) },
            )
        }

        on(AuthenticationChecked) { call ->
            // Without one the call is refused already.
            val caller = call.principal<Caller>(AUTOMATION_AUTH) ?: return@on
            val named = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull() ?: return@on
            if (named > most) refuse(call, caller)
        }
        on(BodyTaken) { call, body ->
            val caller = checkNotNull(call.principal<Caller>(AUTOMATION_AUTH)) { "a body is read without a caller" }
            val read = body.readBuffer(most + 1)
            // An error that closed the body ends the reading without a word, and what is there would pass as a whole one.
            body.closedCause?.let { throw it }
            if (read.size > most) refuse(call, caller)
            ByteReadChannel(read)
        }
    }

/** Before anything makes a text or an object of a body; the handler gives what is read in its place. */
private object BodyTaken : Hook<suspend (ApplicationCall, ByteReadChannel) -> ByteReadChannel> {
    override fun install(
        pipeline: ApplicationCallPipeline,
        handler: suspend (ApplicationCall, ByteReadChannel) -> ByteReadChannel,
    ) = pipeline.receivePipeline.intercept(ApplicationReceivePipeline.Before) { body ->
        if (body is ByteReadChannel) proceedWith(handler(call, body))
    }
}
