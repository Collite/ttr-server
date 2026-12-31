// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.caller
import org.tatrman.automation.workflow.RunRef
import org.tatrman.automation.workflow.RunView
import org.tatrman.automation.workflow.WorkflowRuns

/** The token of the user a request is made for, as the realm gave it. */
const val ON_BEHALF_OF = "X-Ttr-On-Behalf-Of"

/**
 * The request API: a workflow run is asked for once, under the caller's own id. It is read and cancelled by its run id or by
 * that one, also while the service is paused.
 */
fun Route.requestRoutes(
    runs: WorkflowRuns,
    paused: () -> Boolean,
) {
    post("/automation/requests") {
        val caller = call.caller()
        // Read by the runs: who asks is looked at before what is asked.
        val body = call.receiveText()
        val run = withContext(Dispatchers.IO) { runs.request(caller, body, call.onBehalfOf()) }
        call.response.header(HttpHeaders.Location, "/automation/requests/${run.id}")
        call.respondRun(if (run.sealed) HttpStatusCode.OK else HttpStatusCode.Accepted, run)
    }.refusedWhilePaused(paused)
    get("/automation/requests/{runId}") { call.respondFound(runs::read, call.runId()) }
    get("/automation/requests") { call.respondFound(runs::read, call.requestId()) }
    post("/automation/requests/{runId}/cancel") { call.respondFound(runs::cancel, call.runId()) }
    post("/automation/requests/cancel") { call.respondFound(runs::cancel, call.requestId()) }
}

/** Two of them are no token. */
internal fun ApplicationCall.onBehalfOf(): String? =
    request.headers
        .getAll(ON_BEHALF_OF)
        ?.joinToString(",")

private fun RoutingCall.runId() = RunRef.ByRun(parameters["runId"].orEmpty())

/** Null unless the query names exactly one id. */
private fun RoutingCall.requestId(): RunRef? =
    request.queryParameters
        .getAll("requestId")
        ?.singleOrNull()
        ?.ifBlank { null }
        ?.let(RunRef::ByRequest)

private suspend fun RoutingCall.respondFound(
    ask: (Caller, RunRef, String?) -> RunView,
    ref: RunRef?,
) {
    val caller = caller()
    if (ref == null) throw AutomationException(ErrorCode.BAD_REQUEST, "the query must name one requestId")
    respondRun(HttpStatusCode.OK, withContext(Dispatchers.IO) { ask(caller, ref, onBehalfOf()) })
}

/** As text: the JSON plugin would pass the numbers of the request's key through Double. */
private suspend fun RoutingCall.respondRun(
    status: HttpStatusCode,
    run: RunView,
) = respondText(run.body.toString(), ContentType.Application.Json, status)
