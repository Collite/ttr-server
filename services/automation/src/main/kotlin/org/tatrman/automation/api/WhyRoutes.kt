// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.server.plugins.BadRequestException
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tatrman.automation.identity.caller
import org.tatrman.automation.workflow.WhyNot

/**
 * Why a step of a run decided about a candidate as it did. The answer holds what the protocol holds, so it is for who
 * reads a protocol ([protocolRoutes]): a caller with one of [roles]. To anyone else, and for a run that is not there, it
 * is the same refusal.
 */
fun Route.whyRoutes(
    why: WhyNot,
    roles: Set<String>,
) {
    get("/automation/runs/{id}/steps/{path}/why") {
        val run = call.runId()
        if (call.caller().roles.none(roles::contains)) throw protocolNotAvailable()
        val key = call.request.queryParameters["key"] ?: throw BadRequestException("key is required")
        val path = call.parameters["path"].orEmpty()
        call.respond(withContext(Dispatchers.IO) { why.of(run, path, key) } ?: throw protocolNotAvailable())
    }
}
