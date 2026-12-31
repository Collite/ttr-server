// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.server.plugins.BadRequestException
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import org.tatrman.automation.protocol.ProtocolRecorder
import java.time.Instant
import java.time.ZoneOffset

/** One answer to who may not read a protocol and for a run that does not exist, so that neither tells them apart. */
internal fun protocolNotAvailable() =
    AutomationException(ErrorCode.IDENTITY, "the protocol is not available to this caller")

/** The time of a run's protocol is over; [deletedAt], when it was deleted already and no setting brings it back. */
internal fun protocolExpired(deletedAt: Instant? = null) =
    AutomationException(
        ErrorCode.PROTOCOL_EXPIRED,
        if (deletedAt == null) {
            "the protocol is outside the historical read window"
        } else {
            "the time of the protocol is over: it was deleted on ${deletedAt.atOffset(ZoneOffset.UTC).toLocalDate()}"
        },
    )

/**
 * A run's protocol holds what was read under the deployment's identity, so it is for operators: a caller with one of
 * [roles], as [gate] asks them, reads a protocol whoever started the run, and nobody else reads any, not even who did.
 * With no roles nobody does. The entries are answered as they are stored, also a text that came from outside the
 * service.
 */
fun Route.protocolRoutes(
    protocol: ProtocolRecorder,
    roles: Set<String>,
    gate: RoleGate,
) {
    get("/automation/runs/{id}/protocol") {
        val run = call.runId()
        // Before the run is looked up: the answer must not tell whether it exists.
        if (gate.holder(call, roles) == null) throw protocolNotAvailable()
        val expired = protocol.expiry(run)
        when (call.request.queryParameters["render"]) {
            null, "raw" -> {
                if (expired != null) throw expired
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
