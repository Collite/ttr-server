// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.journal

import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import javax.sql.DataSource

/** What holds: [paused] by either switch. The other three are the operator's, and null when only the installation's is on. */
data class PauseState(
    val paused: Boolean,
    val static: Boolean,
    val reason: String? = null,
    val by: String? = null,
    val since: Instant? = null,
)

/**
 * The two switches that pause the service: the installation's own ([static]), and the operator's in the ledger, which every
 * replica reads each time it asks. Nothing is kept in memory, so a change that was answered holds everywhere.
 */
class Pause(
    private val db: DataSource,
    val static: Boolean = false,
) {
    private val log = LoggerFactory.getLogger(Pause::class.java)

    fun holds(): Boolean = static || db.readCommitted(::holds)

    /** On the caller's transaction, as a statement of its own: it sees every change committed before it. */
    internal fun holds(c: Connection): Boolean =
        static ||
            c.query("SELECT value FROM automation.switches WHERE name = '$PAUSED'") { it.getBoolean(1) }.any { it }

    fun state(): PauseState =
        db.readCommitted { c ->
            state(
                c.query(
                    "SELECT value, reason, set_by, set_at FROM automation.switches WHERE name = '$PAUSED'",
                    read = ::row,
                ),
            )
        }

    /** A pause that is on already keeps the time it began. */
    fun set(
        paused: Boolean,
        reason: String?,
        by: String,
    ): PauseState {
        val rows =
            db.readCommitted { c ->
                c.query(
                    "INSERT INTO automation.switches AS s (name, value, reason, set_by) VALUES ('$PAUSED', ?, ?, ?) " +
                        "ON CONFLICT (name) DO UPDATE SET value = excluded.value, reason = excluded.reason, " +
                        "set_by = excluded.set_by, " +
                        "set_at = CASE WHEN s.value AND excluded.value THEN s.set_at ELSE clock_timestamp() END " +
                        "RETURNING value, reason, set_by, set_at",
                    paused,
                    reason,
                    by,
                    read = ::row,
                )
            }
        log.info("automation: the pause was switched {} by {}", if (paused) "on" else "off", by)
        return state(rows)
    }

    private fun row(r: ResultSet): PauseState =
        PauseState(
            r.getBoolean(1),
            static,
            r.getString(2),
            r.getString(3),
            r.getObject(4, OffsetDateTime::class.java).toInstant(),
        )

    private fun state(rows: List<PauseState>): PauseState =
        rows.singleOrNull { it.paused } ?: PauseState(static, static)

    private companion object {
        const val PAUSED = "paused"
    }
}
