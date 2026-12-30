// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.delivery

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.lockRun
import org.tatrman.automation.journal.protocol
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import java.sql.Connection
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

/** How many results wait to be delivered, and how many were given up, in the whole ledger. */
data class OpenCallbacks(
    val pending: Long,
    val undelivered: Long,
)

/** A result that one replica has taken to deliver. */
internal class Delivery(
    val id: UUID,
    val run: UUID,
    val client: String,
    val address: String,
    val correlation: String?,
    /** Which attempt this is, from 1. */
    val attempt: Int,
    /** Its time is over: it is not sent any more. */
    val expired: Boolean,
    val lastError: String?,
)

/** What became of an attempt. No text of the receiver is in a [Failed.why]. */
internal sealed interface Attempt {
    data class Delivered(
        val status: Int,
    ) : Attempt

    /** [again] is false for what no further attempt can change. */
    data class Failed(
        val why: String,
        val again: Boolean = true,
        val status: Int? = null,
    ) : Attempt
}

/**
 * The ledger's side of the callbacks. A row is taken and its end recorded in a transaction each, and none is open while a
 * call is out: who dies in between leaves a row that is due again once [CLAIM] is over.
 */
internal class Outbox(
    private val db: DataSource,
    /** How long after a run's end its result is still tried. */
    private val window: Duration,
) {
    /**
     * Takes the row that has been due the longest and that no other replica holds, of a client that is not among [busy];
     * null when there is none. Without [sending], only one whose time is over. That is no row before one attempt of it is
     * recorded, also when no replica ran for the whole time; only one that has ended several replicas goes without.
     */
    fun take(
        busy: Collection<String> = emptyList(),
        sending: Boolean = true,
    ): Delivery? =
        db.readCommitted { c ->
            c
                .query(
                    // Materialized: inside a join it could be read twice, and would lock a second row.
                    "WITH t AS MATERIALIZED (" +
                        "SELECT q.id, e.expired FROM automation.outbox q JOIN automation.runs r ON r.id = q.run_id " +
                        "CROSS JOIN LATERAL (SELECT r.sealed_at + ? * interval '1 second' <= clock_timestamp() " +
                        "AND (q.last_error IS NOT NULL OR q.attempts >= $UNRECORDED) AS expired) e " +
                        "WHERE q.state = 'pending' AND q.next_at <= clock_timestamp() AND q.client <> ALL (?) " +
                        "AND (? OR e.expired) " +
                        "ORDER BY q.next_at LIMIT 1 FOR UPDATE OF q SKIP LOCKED) " +
                        "UPDATE automation.outbox o SET " +
                        "attempts = o.attempts + CASE WHEN t.expired THEN 0 ELSE 1 END, " +
                        "next_at = clock_timestamp() + ? * interval '1 second' FROM t WHERE o.id = t.id " +
                        "RETURNING o.id, o.run_id, o.client, o.address, o.correlation, o.attempts, t.expired, " +
                        "o.last_error",
                    window.seconds,
                    c.createArrayOf("text", busy.toTypedArray()),
                    sending,
                    CLAIM.seconds,
                ) {
                    Delivery(
                        it.getObject(1, UUID::class.java),
                        it.getObject(2, UUID::class.java),
                        it.getString(3),
                        it.getString(4),
                        it.getString(5),
                        it.getInt(6),
                        it.getBoolean(7),
                        it.getString(8),
                    )
                }.singleOrNull()
        }

    /** The run's result, as it is stored. */
    fun result(run: UUID): String =
        db.readCommitted { c ->
            c.query("SELECT result::text FROM automation.runs WHERE id = ?", run) { it.getString(1) }.single()
        }

    /**
     * Records what became of [delivery], and notes it in the run's protocol. An attempt that took so long that another
     * replica has begun the next one changes the row only when it was delivered.
     */
    fun record(
        delivery: Delivery,
        format: String?,
        attempt: Attempt,
    ) = db.readCommitted { c ->
        // The run's row first, as the sealing does.
        lockRun(c, delivery.run)
        val state =
            when (attempt) {
                is Attempt.Delivered -> DELIVERED
                is Attempt.Failed -> if (attempt.again) PENDING else UNDELIVERED
            }
        if (attempt is Attempt.Failed) {
            c.exec(
                "UPDATE automation.outbox o SET state = ?, format = coalesce(?, format), last_error = ?, " +
                    "next_at = least(clock_timestamp() + ? * interval '1 second', " +
                    "greatest(clock_timestamp(), r.sealed_at + ? * interval '1 second')) " +
                    "FROM automation.runs r WHERE r.id = o.run_id AND o.id = ? AND o.state = 'pending' " +
                    "AND o.attempts = ?",
                state,
                format,
                attempt.why,
                pause(delivery.attempt).seconds,
                window.seconds,
                delivery.id,
                delivery.attempt,
            )
        } else {
            c.exec(
                "UPDATE automation.outbox SET state = ?, format = ?, last_error = NULL WHERE id = ?",
                state,
                format,
                delivery.id,
            )
        }
        protocol(
            c,
            delivery.run,
            "addendum",
            buildJsonObject {
                put("what", "callback")
                put("delivery", "${delivery.id}")
                put("attempt", delivery.attempt)
                format?.let { put("format", it) }
                put("state", state)
                when (attempt) {
                    is Attempt.Delivered -> put("status", attempt.status)
                    is Attempt.Failed -> {
                        attempt.status?.let { put("status", it) }
                        put("error", attempt.why)
                    }
                }
            },
        )
    }

    fun open(): OpenCallbacks =
        db.readCommitted { c ->
            c
                .query(
                    "SELECT count(*) FILTER (WHERE state = 'pending'), count(*) FILTER (WHERE state = 'undelivered') " +
                        "FROM automation.outbox WHERE state <> 'delivered'",
                ) { OpenCallbacks(it.getLong(1), it.getLong(2)) }
                .single()
        }

    companion object {
        const val PENDING = "pending"
        const val DELIVERED = "delivered"
        const val UNDELIVERED = "undelivered"

        /** For how long a row that was taken is nobody else's: past the longest call and the record of it. */
        val CLAIM: Duration = Duration.ofSeconds(30)

        /** So many attempts without a record, each of them a replica's end, count as one that was recorded. */
        private const val UNRECORDED = 5

        private val FIRST_PAUSE = Duration.ofSeconds(5)
        private val LONGEST_PAUSE = Duration.ofMinutes(15)

        /** After the attempt [number]: 5 s, and twice as long each time, up to 15 minutes. */
        fun pause(number: Int): Duration =
            minOf(LONGEST_PAUSE, FIRST_PAUSE.multipliedBy(1L shl (number - 1).coerceIn(0, 10)))

        /** The row of a run that is being sealed on [c], when its request asked for a callback. */
        fun add(
            c: Connection,
            run: UUID,
        ) = c.exec(
            "INSERT INTO automation.outbox (run_id, client, address, correlation, next_at) " +
                "SELECT id, client, callback_address, callback_correlation, clock_timestamp() " +
                "FROM automation.runs WHERE id = ? AND callback_address IS NOT NULL",
            run,
        )
    }
}
