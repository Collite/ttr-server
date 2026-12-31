// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.http.ContentType
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.workflow.WorkflowGraph

/** A workflow's steps and what leads from one to another, for [readers] of the bundle that has it. */
fun Route.graphRoutes(readers: PieceReaders) {
    get("/automation/workflows/{name}/graph") {
        // Who may not see the bundle is not told whether the workflow is in it.
        val bundle = readers.bundle(call)
        val name = call.parameters["name"].orEmpty()
        val graph =
            bundle.pieces[name]?.let { WorkflowGraph.of(it) }
                ?: throw RequestRefused(RequestErrorCode.WORKFLOW_UNKNOWN, "the bundle has no workflow $name")
        // As text: the JSON plugin would pass the numbers of a branch through Double.
        call.respondText(
            JsonObject(mapOf("bundleId" to JsonPrimitive(bundle.id)) + graph).toString(),
            ContentType.Application.Json,
        )
    }
}
