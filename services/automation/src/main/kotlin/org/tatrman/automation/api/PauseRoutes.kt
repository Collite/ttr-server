// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.caller
import org.tatrman.automation.journal.NUL
import org.tatrman.automation.journal.Pause
import org.tatrman.automation.journal.PauseState

private const val PAUSE_PATH = "/automation/pause"
private const val MAX_REASON = 500

/** Seconds after which a refused caller may ask again: a pause is ended by a person. */
private const val ASK_AGAIN = "30"

/** Who has paused the service, and the switch itself; for the roles of `ops.pauseRoles` only. */
fun Route.pauseRoutes(
    pause: Pause,
    roles: Set<String>,
) {
    get(PAUSE_PATH) {
        call.requirePauser(roles)
        call.respond(json(withContext(Dispatchers.IO) { pause.state() }))
    }
    put(PAUSE_PATH) {
        val caller = call.requirePauser(roles)
        val (paused, reason) = change(call.receiveText())
        call.respond(json(withContext(Dispatchers.IO) { pause.set(paused, reason, caller.principal) }))
    }
}

/**
 * Refuses the calls of this route while the service is paused. It stands before the check of the token, so a refusal is
 * nobody's and is recorded nowhere. It belongs to the route and not to a path, which can be written in several ways.
 */
fun Route.refusedWhilePaused(paused: () -> Boolean) =
    install(
        createRouteScopedPlugin("RefusedWhilePaused") {
            onCall { call ->
                if (withContext(Dispatchers.IO) { paused() }) {
                    call.response.header(HttpHeaders.RetryAfter, ASK_AGAIN)
                    throw AutomationException(ErrorCode.PAUSED, "automation is paused")
                }
            }
        },
    )

private fun ApplicationCall.requirePauser(roles: Set<String>): Caller =
    caller().also {
        if (it.roles.none(roles::contains)) {
            throw AutomationException(ErrorCode.IDENTITY, "the pause is not available to this caller")
        }
    }

private fun change(text: String): Pair<Boolean, String?> {
    val body =
        try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (e: SerializationException) {
            null
        } ?: bad("the body must be a JSON object")
    val paused =
        (body["paused"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            ?: bad("paused must be true or false")
    val reason =
        when (val given = body["reason"] ?: JsonNull) {
            JsonNull -> null
            is JsonPrimitive -> given.takeIf { it.isString }?.content ?: bad("reason must be a text")
            else -> bad("reason must be a text")
        }
    if (reason != null && (reason.length > MAX_REASON || NUL in reason)) {
        bad("reason may have $MAX_REASON characters")
    }
    return paused to reason
}

private fun bad(message: String): Nothing = throw AutomationException(ErrorCode.BAD_REQUEST, message)

private fun json(state: PauseState): JsonObject =
    buildJsonObject {
        put("paused", state.paused)
        put("reason", state.reason)
        put("by", state.by)
        put("since", state.since?.toString())
        put("static", state.static)
    }
