// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.server.routing.RoutingCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tatrman.automation.bundle.PreviewPerson
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.caller
import org.tatrman.automation.workflow.TrialReader
import org.tatrman.automation.workflow.requireClient
import java.util.UUID

/**
 * Who reads the rows that a run was given: they were read under the deployment's identity, so it is who reads a protocol
 * ([protocolRoutes]), a caller with one of [roles], whoever asked for the run. To anyone else, and for a run that is not
 * there, it is the same refusal. The person of a trial reads them too, with their token in [ON_BEHALF_OF]; whoever sends
 * one and has no such trial gets the refusal of a request that nobody made.
 */
class DecisionReaders(
    private val roles: Set<String>,
    private val callers: CallerVerifier,
) {
    /** Refuses who may not read [run]; [isTrialOf] says whether it is a trial of a client and a person. */
    internal suspend fun require(
        call: RoutingCall,
        run: UUID,
        isTrialOf: (UUID, String, PreviewPerson) -> Boolean,
    ) {
        val caller = call.caller()
        if (caller.roles.any(roles::contains)) return
        val token = call.onBehalfOf() ?: throw protocolNotAvailable()
        withContext(Dispatchers.IO) {
            val reader = TrialReader(token, callers)
            val person = reader.person ?: reader.refuse()
            if (!isTrialOf(run, caller.requireClient(), person)) reader.refuse()
        }
    }
}
