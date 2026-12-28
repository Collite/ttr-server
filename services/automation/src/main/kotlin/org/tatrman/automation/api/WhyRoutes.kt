// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import org.tatrman.automation.workflow.requireClient
import org.tatrman.automation.workflow.TrialReader
import org.tatrman.automation.identity.CallerVerifier
import io.ktor.http.ContentType
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tatrman.automation.identity.caller
import org.tatrman.automation.protocol.ProtocolRecorder
import org.tatrman.automation.workflow.WhyNot

/**
 * Why a step of a run decided about a candidate as it did. The answer holds what the protocol holds, so it is for who
 * reads a protocol ([protocolRoutes]): a caller with one of [roles]. To anyone else, and for a run that is not there, it
 * is the same refusal. The person of a trial reads it too, with their token in [ON_BEHALF_OF]; whoever sends one and has no
 * such trial gets the refusal of a request that nobody made. It is answered as long as the protocol is.
 */
fun Route.whyRoutes(
    why: WhyNot,
    protocol: ProtocolRecorder,
    roles: Set<String>,
    callers: CallerVerifier,
) {
    get("/automation/runs/{id}/steps/{path}/why") {
        val run = call.runId()
        val caller = call.caller()
        if (caller.roles.none(roles::contains)) {
            val token = call.onBehalfOf() ?: throw protocolNotAvailable()
            withContext(Dispatchers.IO) {
                val reader = TrialReader(token, callers)
                val person = reader.person ?: reader.refuse()
                if (!why.isTrialOf(run, caller.requireClient(), person)) reader.refuse()
            }
        }
        if (protocol.isGetExpired(run)) {
            throw AutomationException(ErrorCode.PROTOCOL_EXPIRED, "the protocol is outside the historical read window")
        }
        val key = call.request.queryParameters["key"] ?: throw BadRequestException("key is required")
        val path = call.parameters["path"].orEmpty()
        val answer = withContext(Dispatchers.IO) { why.of(run, path, key) } ?: throw protocolNotAvailable()
        // As text, like the run's result: the JSON plugin would pass the decimals through Double.
        call.respondText(answer.toString(), ContentType.Application.Json)
    }
}
