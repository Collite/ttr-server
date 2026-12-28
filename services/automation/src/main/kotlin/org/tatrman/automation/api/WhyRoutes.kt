// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import org.tatrman.automation.workflow.WhyNot

fun Route.whyRoutes(
    why: WhyNot,
    roles: Set<String>,
) {
    get("/automation/runs/{id}/steps/{path}/why") { TODO("$why $roles") }
}
