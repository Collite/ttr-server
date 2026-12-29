// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.http.ContentType
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tatrman.automation.identity.caller
import org.tatrman.automation.protocol.ProtocolRecorder
import org.tatrman.automation.workflow.RunCases
import org.tatrman.automation.workflow.RunRef
import org.tatrman.automation.workflow.WorkflowRuns

/** A dry run as a golden case, for who may read the run ([requestRoutes]) and as long as its protocol is answered. */
fun Route.caseRoutes(
    runs: WorkflowRuns,
    cases: RunCases,
    protocol: ProtocolRecorder,
) {
    get("/automation/requests/{runId}/case") {
        val caller = call.caller()
        val ref = RunRef.ByRun(call.parameters["runId"].orEmpty())
        val run = withContext(Dispatchers.IO) { runs.read(caller, ref, call.onBehalfOf()).id }
        if (protocol.isGetExpired(run)) {
            throw AutomationException(ErrorCode.PROTOCOL_EXPIRED, "the protocol is outside the historical read window")
        }
        // As text: the JSON plugin would pass the decimals through Double.
        call.respondText(withContext(Dispatchers.IO) { cases.of(run) }, ContentType.Application.Json)
    }
}
