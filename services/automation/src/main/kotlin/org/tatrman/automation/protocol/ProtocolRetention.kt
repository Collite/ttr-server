// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.protocol

import org.slf4j.LoggerFactory
import org.tatrman.automation.api.protocolExpired
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.ledger.RunStatus
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

/**
 * Deletes what a run's protocol holds when `retention.protocolDays` are over since the run's end. The run itself, its
 * result, its effects and its verdicts stay.
 *
 * A number of [days] deletes only after it has stood for [STANDS], for a wrong one would delete for good. The ledger
 * keeps the number and since when; a replica whose own number is another one deletes nothing, and says so each day.
 *
 * Only days on which a replica with that number ran count: the ledger keeps, once an hour, when one was last seen, and
 * a gap of more than a day moves the beginning by the gap.
 */
class ProtocolRetention(
    private val db: DataSource,
    private val clock: Clock,
    private val days: Long,
) {
    private val log = LoggerFactory.getLogger(ProtocolRetention::class.java)

    /** The ledger's number, and since when it stands. */
    private data class Kept(
        val days: Long,
        val since: Instant,
    ) {
        /** From then on it deletes. */
        val from: Instant get() = since.plus(STANDS)

        fun stands(now: Instant): Boolean = !now.isBefore(from)
    }

    private data class Told(
        val kept: Kept,
        val at: Instant,
    )

    /** What this replica has said last. */
    private val told = AtomicReference<Told?>()

    /** At a replica's start: keeps its number in the ledger, with the time of now when it is a new one, and says so. */
    fun begin() {
        val now = now()
        val (before, kept) =
            db.readCommitted { c ->
                val before = kept(c)
                // One statement: of two replicas that start on an empty table the second one finds the row of the first.
                c.exec(
                    "INSERT INTO automation.protocol_retention AS k (days, since, seen) VALUES (?, ?, ?) " +
                        "ON CONFLICT (one) DO UPDATE SET days = excluded.days, since = excluded.since, " +
                        "seen = excluded.seen WHERE k.days <> excluded.days",
                    days,
                    now.utc(),
                    now.utc(),
                )
                seen(c, now)
                before to checkNotNull(kept(c))
            }
        // The connection is given back before another one is taken for the count.
        say(kept, now, before?.days)
    }

    /**
     * Deletes the protocols that are due, [PORTION] runs in one transaction, until none is left or [most] is over; the
     * portion in hand is always ended. The answer is the number of runs.
     */
    fun pass(most: Duration = LONGEST_PASS): Int {
        val now = now()
        val began = System.nanoTime()
        val kept = look(now)
        if (kept == null) {
            begin()
            return 0
        }
        if (kept.days != days || !kept.stands(now)) {
            val last = told.get()
            // Once a day, and at once when the ledger's number is another one than before.
            if (last?.kept != kept || !now.isBefore(last.at.plus(DAY))) say(kept, now)
            return 0
        }
        var deleted = 0
        do {
            val portion = portion(now)
            deleted += portion
        } while (portion == PORTION && System.nanoTime() - began < most.toNanos())
        if (deleted > 0) {
            log.info("deleted {}: their runs ended {} days ago or longer", protocols(deleted.toLong()), days)
        }
        return deleted
    }

    /**
     * For what is no protocol and is kept as long as one: [delete] gets the time before which it is over, in the
     * transaction that has asked for the ledger's number. While this replica's number does not stand there, nothing is
     * deleted.
     */
    fun whenItStands(delete: (Connection, Instant) -> Int): Int {
        val now = now()
        look(now)
        return db.readCommitted { c -> if (stands(c, now)) delete(c, now.minus(Duration.ofDays(days))) else 0 }
    }

    /** The runs whose time is over and whose protocol is still there. */
    fun due(): Long = due(now())

    private fun due(now: Instant): Long =
        db.readCommitted { c ->
            c.query("SELECT count(*) FROM automation.runs r WHERE $DUE", over(now)) { it.getLong(1) }.single()
        }

    /** How long protocols are kept, how many are over their time, and what stands before their deletion. */
    private fun say(
        kept: Kept,
        now: Instant,
        before: Long? = null,
    ) {
        if (kept.days != days) {
            log.warn(
                "retention.protocolDays is {} days here, and {} days in the ledger, set by another replica at {}: " +
                    "this replica deletes nothing; if its own number is the right one, start it again",
                days,
                kept.days,
                kept.since,
            )
        } else {
            log.info(
                "protocols are deleted {} days after their run's end{}; due now: {}{}",
                days,
                if (before == null || before == days) "" else ", and before it was $before days",
                protocols(due(now)),
                if (kept.stands(now)) "" else "; none is deleted before ${kept.from}",
            )
        }
        told.set(Told(kept, now))
    }

    /** Up to [PORTION] runs, those that ended first; one that somebody holds is left for the next pass. */
    private fun portion(now: Instant): Int {
        var runs = emptyList<UUID>()
        try {
            db.readCommitted { c ->
                if (!stands(c, now)) return@readCommitted
                runs =
                    c.query(
                        "SELECT r.id FROM automation.runs r WHERE $DUE ORDER BY r.ended_at, r.id LIMIT $PORTION " +
                            "FOR UPDATE OF r SKIP LOCKED",
                        over(now),
                    ) { it.getObject(1, UUID::class.java) }
                if (runs.isNotEmpty()) deleteProtocols(c, runs, now)
            }
        } catch (e: SQLException) {
            if (runs.isEmpty()) throw e
            throw SQLException("the protocols of the runs ${runs.joinToString()} are still there", e.sqlState, e)
        }
        return runs.size
    }

    /**
     * The ledger's number, moved by the time in which no replica was there. Whoever deletes looks first. By itself, so
     * that it stands when the deletion fails: a replica that cannot delete runs all the same.
     */
    private fun look(now: Instant): Kept? =
        db.readCommitted { c ->
            seen(c, now)
            kept(c)
        }

    /** A replica with the ledger's number is there. By the row alone: two that come back together move it once. */
    private fun seen(
        c: Connection,
        now: Instant,
    ) {
        c.exec(
            // In seconds: added as days, a gap would change its length with the clock of the session's time zone.
            "UPDATE automation.protocol_retention SET seen = ?, since = CASE WHEN ? - seen > interval '24 hours' " +
                "THEN since + make_interval(secs => extract(epoch FROM ? - seen)) ELSE since END " +
                "WHERE days = ? AND seen <= ? - interval '1 hour'",
            now.utc(),
            now.utc(),
            now.utc(),
            days,
            now.utc(),
        )
    }

    /**
     * Whether this replica's number is the ledger's and may delete. A number that is being changed is waited for, and
     * until the end of the transaction none is changed.
     */
    private fun stands(
        c: Connection,
        now: Instant,
    ): Boolean {
        val kept = kept(c, "FOR SHARE")
        return kept != null && kept.days == days && kept.stands(now)
    }

    private fun kept(
        c: Connection,
        lock: String = "",
    ): Kept? =
        c
            .query("SELECT days, since FROM automation.protocol_retention $lock") {
                Kept(it.getLong(1), it.getObject(2, OffsetDateTime::class.java).toInstant())
            }.singleOrNull()

    /** Whoever ended then or before is due: the same moment in which the way to the protocol closes. */
    private fun over(now: Instant): OffsetDateTime = now.minus(Duration.ofDays(days)).utc()

    /** As the ledger keeps a time. */
    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    companion object {
        const val PORTION = 20
        val STANDS: Duration = Duration.ofDays(7)
        val LONGEST_PASS: Duration = Duration.ofSeconds(5)
        private val DAY: Duration = Duration.ofDays(1)

        /**
         * A run `r` that has ended by `?` and still has its protocol. One whose callback is still to be sent is not due:
         * each attempt is written there.
         */
        private val DUE =
            "r.protocol_deleted_at IS NULL AND r.ended_at <= ? " +
                "AND r.status IN (${RunStatus.entries.filter { it.terminal }.joinToString { "'${it.wire}'" }}) " +
                "AND NOT EXISTS (SELECT 1 FROM automation.outbox o WHERE o.run_id = r.id AND o.state = 'pending')"

        private fun Instant.utc(): OffsetDateTime = atOffset(ZoneOffset.UTC)

        private fun protocols(number: Long): String = if (number == 1L) "1 protocol" else "$number protocols"
    }
}

/**
 * What [read] makes of the protocol of [run], which it reads in more than one transaction. When the protocol was
 * deleted meanwhile, it is expired, whatever [read] has found or failed with.
 */
internal fun <T> DataSource.whileProtocolIsThere(
    run: UUID,
    read: () -> T,
): T {
    fun deletedAt(): Instant? =
        readCommitted { c ->
            c
                .query(
                    "SELECT protocol_deleted_at FROM automation.runs WHERE id = ? AND protocol_deleted_at IS NOT NULL",
                    run,
                ) { it.getObject(1, OffsetDateTime::class.java).toInstant() }
                .singleOrNull()
        }
    val answer =
        try {
            read()
        } catch (e: Exception) {
            val deleted = runCatching { deletedAt() }.getOrNull() ?: throw e
            throw protocolExpired(deleted)
        }
    deletedAt()?.let { throw protocolExpired(it) }
    return answer
}

/**
 * Deletes the protocols of [runs], whose rows the caller holds, with what the journal has of the same texts: what a step
 * answered, and what a target said. The mark comes last, so whoever finds it finds nothing half there.
 */
internal fun deleteProtocols(
    c: Connection,
    runs: List<UUID>,
    at: Instant,
) {
    val ids = c.createArrayOf("uuid", runs.toTypedArray())
    // For this transaction alone: the table's trigger refuses every deletion without it.
    c.exec("SET LOCAL automation.retention = 'on'")
    c.exec("DELETE FROM automation.run_protocol WHERE run = ANY (?)", ids)
    c.exec("DELETE FROM automation.run_route_rows WHERE run = ANY (?)", ids)
    c.exec(
        "UPDATE automation.effects SET output = NULL, error = NULL, sends = NULL WHERE run_id = ANY (?) " +
            "AND (output IS NOT NULL OR error IS NOT NULL OR sends IS NOT NULL)",
        ids,
    )
    c.exec(
        "UPDATE automation.runs SET protocol_deleted_at = ?, " +
            "route_history = CASE route_history WHEN 'available' THEN 'expired' ELSE route_history END " +
            "WHERE id = ANY (?)",
        at.atOffset(ZoneOffset.UTC),
        ids,
    )
}
