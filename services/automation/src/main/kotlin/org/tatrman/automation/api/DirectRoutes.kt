// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.path
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.caller
import org.tatrman.automation.identity.clientRoles
import org.tatrman.automation.workflow.DirectRuns
import org.tatrman.automation.workflow.RunView

/** Opens the call of a modeled operation. */
const val GUARDED_WRITE = "guarded-write"

/** Opens the call of a procedure that no model names. */
const val RAW_WRITE = "raw-write"

/**
 * One call outside any workflow, as its caller: a user's header is not read. The two roles are those of the service's own
 * client in the realm, [audience]; when that is not set, nobody has one.
 */
fun Route.directRoutes(
    calls: DirectRuns,
    audience: String?,
    raw: Boolean,
    paused: () -> Boolean,
) {
    post("/automation/operations/{operation}/call") {
        val caller = call.requireRole(calls, audience, GUARDED_WRITE)
        call.respondDirect(calls) { body -> calls.call(caller, call.parameters["operation"].orEmpty(), body) }
    }.refusedWhilePaused(paused)
    if (raw) {
        post("/automation/raw/procedure") {
            val caller = call.requireRole(calls, audience, RAW_WRITE)
            call.respondDirect(calls) { body -> calls.raw(caller, body) }
        }.refusedWhilePaused(paused)
    }
}

/** What the start says of the two roles; null when they can be held. */
fun directCallsClosed(audience: String?): String? =
    if (audience != null) {
        null
    } else {
        "auth.audience is not set, so nobody holds $GUARDED_WRITE or $RAW_WRITE: every direct call is answered 403"
    }

/** A try without the role is recorded: it is what an operator looks for first at a route that writes. */
private suspend fun RoutingCall.requireRole(
    calls: DirectRuns,
    audience: String?,
    role: String,
): Caller {
    val caller = caller()
    if (audience != null && role in caller.clientRoles(audience)) return caller
    withContext(Dispatchers.IO) { calls.refused(caller, request.path(), ErrorCode.IDENTITY.code) }
    throw AutomationException(ErrorCode.IDENTITY, "this call needs the role $role of this service")
}

private suspend fun RoutingCall.respondDirect(
    calls: DirectRuns,
    ask: (String) -> RunView,
) {
    val body = receiveText()
    val asked = withContext(Dispatchers.IO) { ask(body) }
    val run = if (respondsAsync()) asked else calls.ended(asked)
    val result = run.result
    if (result == null || respondsAsync()) {
        response.header(HttpHeaders.Location, "/automation/requests/${run.id}")
        respondJson(HttpStatusCode.Accepted, buildJsonObject { put("runId", run.id.toString()) })
    } else {
        respondJson(HttpStatusCode.OK, answer(run, result))
    }
}

/** `Prefer: respond-async` (RFC 7240), alone or among others. */
private fun RoutingCall.respondsAsync(): Boolean =
    request.headers
        .getAll("Prefer")
        .orEmpty()
        .flatMap { it.split(',') }
        .any { it.substringBefore(';').trim().equals("respond-async", ignoreCase = true) }

/** What became of the one call; the names of its step and operation say nothing to who made it. */
private fun answer(
    run: RunView,
    result: JsonObject,
): JsonObject =
    buildJsonObject {
        put("runId", run.id.toString())
        put("status", result.getValue("status"))
        val effect = (result["effects"] as? JsonArray)?.firstOrNull() as? JsonObject
        effect?.let { put("effect", JsonObject(it - "step" - "operation")) }
    }

/** As text: the JSON plugin would pass the numbers through Double. */
private suspend fun RoutingCall.respondJson(
    status: HttpStatusCode,
    body: JsonObject,
) = respondText(body.toString(), ContentType.Application.Json, status)
