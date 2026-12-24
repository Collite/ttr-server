// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import org.tatrman.automation.identity.caller
import org.tatrman.automation.runner.RunStatusReader

@Serializable
data class RoutePage(
    val rows: List<JsonObject>,
    val rowCount: Long,
    val ref: String,
    val truncated: Boolean,
)

/** Bounded pages of a past run's stored route rows. */
fun Route.routeRows(
    history: RunStatusReader,
    displayRows: Int,
) {
    require(displayRows > 0)
    get("/automation/runs/{id}/routes/{route}") {
        val id = call.runId()
        val name = call.parameters["route"].orEmpty()
        val page =
            history.historicalRoute(id, call.caller(), name) { call.pageBounds(displayRows) }
                ?: throw AutomationException(ErrorCode.RUN_CLOSED, "the run keeps no rows of this route")
        val rows = page.rows.map { JsonObject(it + ("detail" to JsonObject(emptyMap()))) }
        call.respond(
            RoutePage(rows, page.rowCount, "/automation/runs/$id/routes/$name", page.rowCount > rows.size),
        )
    }
}

private fun ApplicationCall.pageBounds(displayRows: Int): Pair<Int, Int> =
    requireNotNull(number("offset", 0)) to requireNotNull(number("limit", displayRows, 1, displayRows))

private fun ApplicationCall.number(
    name: String,
    default: Int?,
    minimum: Int = 0,
    maximum: Int = Int.MAX_VALUE,
): Int? {
    val values = request.queryParameters.getAll(name) ?: return default
    val value = values.singleOrNull()?.toIntOrNull()
    if (value == null || value !in minimum..maximum) throw BadRequestException("invalid $name")
    return value
}
