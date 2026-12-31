// SPDX-License-Identifier: Apache-2.0
@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package org.tatrman.automation.protocol

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.json.JsonElement
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.protocolNotAvailable
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.ledger.NoSuchRun
import java.util.UUID

/** Entries keep their original section sequence and timestamp; every document has all the sections of its schema. */
@Serializable
data class ProtocolEntry(
    val seq: Int,
    val at: String,
    val payload: JsonElement,
)

@Serializable
data class ProtocolDocument(
    val run: String,
    val sections: Map<String, List<ProtocolEntry>>,
    @EncodeDefault val schema: String = RECIPE,
) {
    companion object {
        const val RECIPE = "protocol/v1"

        /** The schema of a workflow run's document. */
        const val WORKFLOW = "protocol/v2"
    }
}

/** Durable evidence only. Reading never consults a current bundle, token cache, executor or Query. */
class ProtocolRecorder(
    private val ledger: Ledger,
) {
    /** The protocol of any run: the route asks the caller's role before it comes here. */
    suspend fun read(run: UUID): ProtocolDocument = readKnown { ledger.readProtocol(run) }

    /** The refusal when the run's protocol may no longer be handed out, else null. */
    internal suspend fun expiry(run: UUID): AutomationException? = readKnown { ledger.protocolExpiry(run) }

    private suspend fun <T> readKnown(read: () -> T): T =
        withContext(Dispatchers.IO) {
            try {
                read()
            } catch (_: NoSuchRun) {
                // The same answer as to a caller without the role.
                throw protocolNotAvailable()
            }
        }
}
