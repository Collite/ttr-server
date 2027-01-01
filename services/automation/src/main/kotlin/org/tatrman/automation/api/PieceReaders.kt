// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.ktor.server.routing.RoutingCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.Bundles
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.ledger.REQUESTED_RUN_KINDS_SQL
import org.tatrman.automation.workflow.RunRequest
import org.tatrman.automation.workflow.isTrialOf
import org.tatrman.automation.workflow.requestUnknown
import org.tatrman.automation.workflow.slotUnknown
import java.util.UUID
import javax.sql.DataSource

/**
 * The bundle whose pieces a call looks at, for who may see them: the one in the `slot` that the query names, `main`
 * without one, or that of the run in `runId`. Whoever has one of [roles] sees every slot. The person a preview is of
 * sees that one, and to everybody else it is a slot that is not there. A run's pieces are for [readers] of what the run
 * was given.
 */
class PieceReaders(
    private val bundles: Bundles,
    private val db: DataSource,
    private val roles: Set<String>,
    private val gate: RoleGate,
    private val readers: DecisionReaders,
) {
    suspend fun bundle(call: RoutingCall): Bundle {
        // With a slip in the name of one the answer would be of what is served.
        call.knows(setOf("slot", "runId"))
        val slot = call.one("slot")
        val run = call.one("runId")
        return when {
            run == null -> at(gate.asker(call), slot ?: RunRequest.MAIN)
            slot == null -> of(call, runOf(run))
            else -> throw AutomationException(ErrorCode.BAD_REQUEST, "the query names a slot or a runId, not both")
        }
    }

    /** Whether [asker] has one of the roles that see every slot. */
    fun seesAll(asker: Caller): Boolean = asker.roles.any(roles::contains)

    /** The bundle of [slot], which [asker] has to be allowed to see. */
    suspend fun at(
        asker: Caller,
        slot: String,
    ): Bundle {
        val all = seesAll(asker)
        if (slot == RunRequest.MAIN) {
            if (!all) throw notAvailable()
            return bundles.served
                ?: throw RequestRefused(RequestErrorCode.BUNDLE_NOT_LOADED, "this replica serves no bundle yet")
        }
        return withContext(Dispatchers.IO) {
            if (all) bundles.previewOf(slot)?.bundle else bundles.previewAt(slot, asker)?.bundle
        } ?: slotUnknown()
    }

    private suspend fun of(
        call: RoutingCall,
        run: UUID,
    ): Bundle {
        readers.require(call, run, db::isTrialOf, this::notAvailable)
        return withContext(Dispatchers.IO) {
            val pinned =
                db.readCommitted { c ->
                    c.query(
                        "SELECT bundle_id FROM automation.runs WHERE id = ? AND kind IN $REQUESTED_RUN_KINDS_SQL",
                        run,
                    ) { listOfNotNull(it.getString(1)) }
                }
            val id = (pinned.singleOrNull() ?: requestUnknown()).singleOrNull()
            id?.let(bundles::readable)
                ?: throw RequestRefused(RequestErrorCode.BUNDLE_UNKNOWN, "the bundle of this run is no longer kept")
        }
    }

    private fun notAvailable() =
        AutomationException(ErrorCode.IDENTITY, "the pieces of a bundle are not available to this caller")
}
