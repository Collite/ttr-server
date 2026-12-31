// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.server.routing.Route
import org.tatrman.automation.protocol.ProtocolRecorder
import org.tatrman.automation.runner.RunStatusReader

/** Everything that still answers for the runs of the ledger: they are read, never opened or driven, by these calls. */
fun Route.durableRunRoutes(
    status: RunStatusReader,
    protocol: ProtocolRecorder,
    displayRows: Int,
    protocolRoles: Set<String>,
    gate: RoleGate,
) {
    runStatusRoutes(status::read)
    routeRows(status, displayRows)
    protocolRoutes(protocol, protocolRoles, gate)
    batchRoutes(status)
}
