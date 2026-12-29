// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.http.ContentType
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tatrman.automation.protocol.ProtocolRecorder
import org.tatrman.automation.workflow.RunCases

/**
 * A dry run as a golden case. It holds the rows that the run was given, so it is for [readers] and not for who made the
 * request. It is answered as long as the protocol is.
 */
fun Route.caseRoutes(
    cases: RunCases,
    protocol: ProtocolRecorder,
    readers: DecisionReaders,
) {
    get("/automation/requests/{id}/case") {
        val run = call.runId()
        readers.require(call, run, cases::isTrialOf)
        if (protocol.isGetExpired(run)) {
            throw AutomationException(ErrorCode.PROTOCOL_EXPIRED, "the protocol is outside the historical read window")
        }
        val case = withContext(Dispatchers.IO) { cases.of(run) } ?: throw protocolNotAvailable()
        // As text: the JSON plugin would pass the decimals through Double.
        call.respondText(case, ContentType.Application.Json)
    }
}
