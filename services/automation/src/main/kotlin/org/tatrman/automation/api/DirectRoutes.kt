// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.server.routing.Route
import org.tatrman.automation.workflow.DirectCalls

/** Calls outside any workflow. The two roles are roles of the service's own client, [audience]; without it nobody has one. */
@Suppress("UNUSED_PARAMETER")
fun Route.directRoutes(
    calls: DirectCalls,
    audience: String?,
    raw: Boolean,
    paused: () -> Boolean,
) = Unit
