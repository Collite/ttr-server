// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.caller
import org.tatrman.automation.workflow.declaring
import org.tatrman.automation.workflow.person
import org.tatrman.automation.workflow.requireClient

/**
 * Whose roles count on a route that is not for everybody. A client that may ask on behalf of a person sends that
 * person's own token in [ON_BEHALF_OF], and then the person's roles count and the client's do not. Without it they are
 * the caller's. A client that may not is refused as it is for a request.
 */
class RoleGate(
    private val served: () -> Bundle?,
    private val callers: CallerVerifier,
) {
    suspend fun asker(call: ApplicationCall): Caller {
        val caller = call.caller()
        val token = call.onBehalfOf() ?: return caller
        // The check of a token may have to fetch the realm's keys.
        return withContext(Dispatchers.IO) { served.declaring(caller.requireClient()).person(token, callers) }
    }

    /** The one who asks, when they have one of [roles]; else null. */
    suspend fun holder(
        call: ApplicationCall,
        roles: Set<String>,
    ): Caller? = asker(call).takeIf { it.roles.any(roles::contains) }
}
