// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.server.plugins.BadRequestException
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import org.tatrman.automation.identity.caller
import org.tatrman.automation.protocol.ProtocolRecorder

/** One answer to who may not read a protocol and for a run that does not exist, so that neither tells them apart. */
internal fun protocolNotAvailable() =
    AutomationException(ErrorCode.IDENTITY, "the protocol is not available to this caller")

/**
 * A run's protocol holds what was read under the deployment's identity, so it is for operators: a caller with one of
 * [roles] reads a protocol whoever started the run, and nobody else reads any, not even who did. With no roles nobody
 * does. The entries are answered as they are stored, also a text that came from outside the service.
 */
fun Route.protocolRoutes(
    protocol: ProtocolRecorder,
    roles: Set<String>,
) {
    get("/automation/runs/{id}/protocol") {
        val run = call.runId()
        // Before the run is looked up: the answer must not tell whether it exists.
        if (call.caller().roles.none(roles::contains)) throw protocolNotAvailable()
        val expired = protocol.isGetExpired(run)
        when (call.request.queryParameters["render"]) {
            null, "raw" -> {
                if (expired) {
                    throw AutomationException(
                        ErrorCode.PROTOCOL_EXPIRED,
                        "the protocol is outside the historical read window",
                    )
                }
                call.respond(protocol.read(run))
            }
            "pt" -> throw AutomationException(
                ErrorCode.PROTOCOL_RENDERER_UNAVAILABLE,
                "the PT reader is not configured",
            )
            else -> throw BadRequestException("render must be raw or pt")
        }
    }
}
