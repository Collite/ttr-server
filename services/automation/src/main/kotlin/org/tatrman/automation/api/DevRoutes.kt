// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.tatrman.automation.bundle.ApprovalFps
import org.tatrman.automation.bundle.Approver
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.NeededApprovals
import org.tatrman.automation.bundle.WorldScope
import org.tatrman.automation.identity.Caller

/** One approval of the current fingerprints of a served object. */
@Serializable
data class DevApprovalRequest(
    val objectKind: String,
    @SerialName("object") val obj: String,
    val kind: String,
    val fps: ApprovalFps,
    val note: String? = null,
)

/** The approvals seed, mounted only when `AUTOMATION_DEV_ROUTES=true` (otherwise the path is a plain 404), inside the bearer check. */
fun Route.devRoutes(
    enabled: Boolean,
    gate: RoleGate,
    approver: Approver? = null,
    served: () -> Bundle? = { null },
) {
    if (!enabled) return
    // The approvals of a test cluster, by `scripts/approve-all.sh`: of what `main` serves, and without a check. A recipe has
    // to have a golden case here too. It needs `role.ops` in every world the object is deployed in, or in any world for an
    // object that no deployment uses yet.
    if (approver != null) {
        post("/automation/dev/approvals") {
            val caller = gate.asker(call)
            val request = call.receive<DevApprovalRequest>()
            requireOps(caller, served(), request.objectKind, request.obj)
            val record =
                withContext(Dispatchers.IO) {
                    approver.approve(
                        request.objectKind,
                        request.obj,
                        request.fps,
                        request.kind,
                        caller.principal,
                        request.note,
                    )
                }
            call.respond(HttpStatusCode.Created, buildJsonObject { put("id", record.id) })
        }
    }
}

/** The worlds an approval of ([objectKind], [obj]) speaks for: those of the deployments that use it. */
internal fun approvalWorlds(
    bundle: Bundle,
    objectKind: String,
    obj: String,
): List<WorldScope> {
    val ofPrograms =
        bundle.deployments.values
            .filter { d ->
                if (objectKind == "deployment") d.qname.name == obj else bundle.programs[d.program]?.recipe == obj
            }.mapNotNull { bundle.worldOf(it) }
    val ofWorkflows =
        bundle.worlds.values.filter { w ->
            w.workflowDeployments.any { d ->
                if (objectKind == "deployment") {
                    d.qname.name == obj
                } else {
                    NeededApprovals.piecesOf(d, bundle).any { it.name == obj }
                }
            }
        }
    return (ofPrograms + ofWorkflows).distinctBy { it.name }
}

private fun requireOps(
    caller: Caller,
    bundle: Bundle?,
    objectKind: String,
    obj: String,
) {
    val worlds = bundle?.let { approvalWorlds(it, objectKind, obj) }.orEmpty()
    val allowed =
        if (worlds.isEmpty()) {
            bundle
                ?.worlds
                ?.values
                .orEmpty()
                .any { caller.holdsOps(it) }
        } else {
            worlds.all { caller.holdsOps(it) }
        }
    if (!allowed) {
        throw AutomationException(
            ErrorCode.IDENTITY,
            "${caller.principal} may not seed approvals of $objectKind $obj: it needs role.$OPS in " +
                (worlds.map { it.name }.ifEmpty { listOf("a served world") }).joinToString(", "),
            buildJsonObject { put("reason", "no-grant") },
        )
    }
}

/** The role that may seed approvals. */
private const val OPS = "ops"

private fun Caller.holdsOps(world: WorldScope?): Boolean {
    val ops = world?.roles?.firstOrNull { it.name == OPS } ?: return false
    return ops.keycloakGroups.any { it in roles || it in groups }
}
