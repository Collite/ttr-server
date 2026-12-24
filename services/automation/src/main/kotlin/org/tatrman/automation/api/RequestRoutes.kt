// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tatrman.automation.identity.caller
import org.tatrman.automation.workflow.RunRequest
import org.tatrman.automation.workflow.RunView
import org.tatrman.automation.workflow.WorkflowRuns

/** The request API: a workflow run is asked for once, under the caller's own id, and its result is read by run id. */
fun Route.requestRoutes(runs: WorkflowRuns) {
    post("/automation/requests") {
        val request = call.receive<RunRequest>()
        val caller = call.caller()
        val run = withContext(Dispatchers.IO) { runs.request(caller, request) }
        call.response.header(HttpHeaders.Location, "/automation/requests/${run.id}")
        call.respondRun(if (run.sealed) HttpStatusCode.OK else HttpStatusCode.Accepted, run)
    }
    get("/automation/requests/{runId}") {
        val id = call.parameters["runId"].orEmpty()
        val caller = call.caller()
        call.respondRun(HttpStatusCode.OK, withContext(Dispatchers.IO) { runs.read(caller, id) })
    }
}

/** As text: the JSON plugin would pass the numbers of the request's key through Double. */
private suspend fun RoutingCall.respondRun(
    status: HttpStatusCode,
    run: RunView,
) = respondText(run.body.toString(), ContentType.Application.Json, status)
