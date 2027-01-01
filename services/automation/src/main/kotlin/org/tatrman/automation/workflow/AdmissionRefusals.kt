// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory
import org.tatrman.automation.EndOfMemory
import org.tatrman.automation.databaseError
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.journal.NUL
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.readCommitted
import java.sql.Connection
import java.time.Instant
import java.time.ZoneOffset
import javax.sql.DataSource

/** `automation.admission_refusals`: what a caller whose token verified was refused. */
class AdmissionRefusals(
    private val db: DataSource,
) {
    /** The caller gets its refusal also when it cannot be recorded. */
    fun record(
        caller: Caller,
        asked: Asked,
        code: String,
    ) {
        try {
            db.readCommitted { c ->
                c.exec(
                    "INSERT INTO automation.admission_refusals (client, principal, request_id, workflow, code, key) " +
                        "VALUES (?, ?, ?, ?, ?, ?::jsonb)",
                    caller.client()?.let(::short),
                    short(caller.principal),
                    asked.requestId?.let(::short),
                    asked.workflow?.let(::short),
                    code,
                    asked.key?.toString(),
                )
            }
        } catch (e: Exception) {
            EndOfMemory.tell(e)
            // Without the exception: the database's message can quote the key.
            log.error(
                "automation: the refusal {} of a request could not be recorded{}",
                code,
                e.databaseError().ifEmpty { ": ${e.javaClass.name}" },
            )
        }
    }

    /** Deletes what is older than [until]. */
    fun purge(
        c: Connection,
        until: Instant,
    ): Int = c.exec("DELETE FROM automation.admission_refusals WHERE at <= ?", until.atOffset(ZoneOffset.UTC))

    /** What could be read of a request, whether it was a good one or not. */
    data class Asked(
        val requestId: String? = null,
        val workflow: String? = null,
        /** By [RefusedKey]. It is the customer's data, and stands in no log line. */
        val key: JsonObject? = null,
    )

    private fun short(text: String) = text.filter { it != NUL }.take(MAX)

    private companion object {
        /** A refused request may hold a text of any length. */
        const val MAX = 200
        val log = LoggerFactory.getLogger(AdmissionRefusals::class.java)
    }
}
