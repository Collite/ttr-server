// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.server.routing.RoutingCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tatrman.automation.bundle.PreviewPerson
import org.tatrman.automation.bundle.previewPerson
import org.tatrman.automation.identity.caller
import org.tatrman.automation.workflow.requestUnknown
import org.tatrman.automation.workflow.requireClient
import java.util.UUID

/**
 * Who reads the rows that a run was given. They were read under the deployment's identity, so it is who reads a
 * protocol ([protocolRoutes]): whoever has one of [roles] by [gate], no matter who asked for the run. To anyone else,
 * and for a run that is not there, it is the same refusal. The person of a trial reads them too, with their token in
 * [ON_BEHALF_OF]; whoever sends one and has no such trial gets the refusal of a request that nobody made.
 */
class DecisionReaders(
    private val roles: Set<String>,
    private val gate: RoleGate,
) {
    /**
     * Refuses who may not read [run], without a person's token by [refusal]. [isTrialOf] says whether it is a trial of
     * a client and a person.
     */
    internal suspend fun require(
        call: RoutingCall,
        run: UUID,
        isTrialOf: (UUID, String, PreviewPerson) -> Boolean,
        refusal: () -> AutomationException = ::protocolNotAvailable,
    ) {
        val asker = gate.asker(call)
        if (asker.roles.any(roles::contains)) return
        if (call.onBehalfOf() == null) throw refusal()
        val person = asker.previewPerson() ?: requestUnknown()
        val client = call.caller().requireClient()
        if (!withContext(Dispatchers.IO) { isTrialOf(run, client, person) }) requestUnknown()
    }
}
