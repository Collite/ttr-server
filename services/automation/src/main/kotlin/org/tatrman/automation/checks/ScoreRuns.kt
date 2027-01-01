// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.tatrman.automation.EndOfMemory
import org.tatrman.automation.bundle.Bundles
import org.tatrman.automation.databaseError
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.ttrp.cases.CaseFile
import org.tatrman.ttrp.cases.CaseFileException
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

/**
 * Measures the golden sets of the checks that run, in each replica one at a time. No run of the engine does it, so a replica
 * holds a set by a lease, which it renews: when the replica is gone another one begins the set again, and only so often,
 * because each beginning costs the calls anew.
 */
internal class ScoreRuns(
    private val db: DataSource,
    private val bundles: Bundles,
    /** Null without an LLM gateway. */
    private val golden: GoldenScore?,
    /** Is told when a set is done. */
    private val done: () -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var under: Work? = null

    /** A set in the hands of this replica. [attempt] tells it from the same one that another replica has begun again. */
    private class Held(
        val check: UUID,
        val seq: Int,
        val bundle: String,
        val file: String,
        val name: String,
        val fingerprint: String,
        val form: String,
        val attempt: Int,
    )

    private class Work(
        val held: Held,
        val job: Job,
    ) {
        var renewed: Long = System.nanoTime()
    }

    /** Takes the next set when none is under way here, and holds on to the one that is. For one thread. */
    fun turn() {
        val work = under?.takeIf { it.job.isActive }
        under = work
        // Its own lease first, which can have lapsed while the database was away.
        if (work != null) renew(work)
        db.readCommitted { c ->
            c.exec(
                "UPDATE automation.check_items SET state = 'done', lease = NULL, reason = ? " +
                    "WHERE kind = 'golden_set' AND state = 'running' AND lease < clock_timestamp() " +
                    "AND attempts >= $TRIES",
                "it was begun $TRIES times and never came to an end; the log of the service says more",
            )
        }
        if (work != null) return
        val held = db.readCommitted(::next) ?: return
        under = Work(held, scope.launch { measure(held) })
    }

    /** What is under way ends, and the next replica has it at once. That was no attempt. */
    fun close() {
        val work = under ?: return
        under = null
        try {
            runBlocking { withTimeoutOrNull(CLOSE.toMillis()) { work.job.cancelAndJoin() } } ?: return
            db.readCommitted { c ->
                c.exec(
                    "UPDATE automation.check_items SET state = 'waiting', lease = NULL, attempts = attempts - 1 $MINE",
                    *work.held.mine(),
                )
            }
        } catch (e: Exception) {
            EndOfMemory.tell(e)
            log.warn("a golden set stays until its lease has lapsed{}", e.databaseError(), e)
        }
    }

    private fun next(c: Connection): Held? =
        c
            .query(
                "UPDATE automation.check_items i SET state = 'running', attempts = i.attempts + 1, " +
                    "lease = clock_timestamp() + $LEASE FROM automation.checks k " +
                    "WHERE k.id = i.check_id AND (i.check_id, i.seq) = (" +
                    "SELECT n.check_id, n.seq FROM automation.check_items n " +
                    "JOIN automation.checks o ON o.id = n.check_id " +
                    "WHERE n.kind = 'golden_set' AND n.attempts < $TRIES AND " +
                    "(n.state = 'waiting' OR (n.state = 'running' AND n.lease < clock_timestamp())) " +
                    "ORDER BY o.started_at, o.id, n.seq LIMIT 1 FOR UPDATE OF n SKIP LOCKED) " +
                    "RETURNING i.check_id, i.seq, k.bundle_id, i.file, i.piece, i.fingerprint, i.form, i.attempts",
            ) {
                Held(
                    it.getObject(1, UUID::class.java),
                    it.getInt(2),
                    it.getString(3),
                    it.getString(4),
                    it.getString(5),
                    it.getString(6),
                    it.getString(7),
                    it.getInt(8),
                )
            }.singleOrNull()

    private fun renew(work: Work) {
        if (System.nanoTime() - work.renewed < RENEWED.toNanos()) return
        val mine =
            db.readCommitted { c ->
                c.exec(
                    "UPDATE automation.check_items SET lease = clock_timestamp() + $LEASE $MINE",
                    *work.held.mine(),
                )
            }
        // It lapsed while this replica could not renew it, and another one has the set.
        if (mine == 0) work.job.cancel()
        work.renewed = System.nanoTime()
    }

    private suspend fun measure(held: Held) {
        try {
            write(held, score(held))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            EndOfMemory.tell(e)
            log.warn(
                "the golden set {} of the check {} could not be measured{}",
                held.seq,
                held.check,
                e.databaseError(),
                e,
            )
            soon(held)
        }
        done()
    }

    /** The calls of a score are paid: what cannot be written is tried again for as long as a lease lasts, not measured anew. */
    private suspend fun write(
        held: Held,
        score: Measured,
    ) {
        val until = System.nanoTime() + WRITTEN.toNanos()
        while (true) {
            try {
                return db.readCommitted { end(it, held, score) }
            } catch (e: SQLException) {
                if (until - System.nanoTime() <= 0) throw e
                log.warn(
                    "the score of the golden set {} of the check {} could not be written; trying again{}",
                    held.seq,
                    held.check,
                    e.databaseError(),
                    e,
                )
            }
            delay(AGAIN.toMillis())
        }
    }

    /** It is begun again in a moment, here or in another replica. Without this it would be when the lease has lapsed. */
    private fun soon(held: Held) {
        try {
            db.readCommitted { c ->
                c.exec(
                    "UPDATE automation.check_items SET lease = clock_timestamp() + $SOON $MINE",
                    *held.mine(),
                )
            }
        } catch (e: Exception) {
            EndOfMemory.tell(e)
        }
    }

    private suspend fun score(held: Held): Measured {
        val bundle = checkNotNull(bundles.bundle(held.bundle)) { "the bundle ${held.bundle} has no files" }
        val set =
            try {
                db.readCommitted { read(it, held) }
            } catch (e: CaseFileException) {
                // Another version of the service has taken it for a set.
                return Measured(Score.None(unreadable(held.file, e.line)), null)
            }

        fun none(why: String) = Measured(Score.None(why), set.cases.size)
        val measures = golden ?: return none(NO_GATEWAY)
        val call =
            AskedLlmCall.of(bundle, held.name).singleOrNull {
                it.fingerprint == held.fingerprint && it.form == held.form
            } ?: return none(OTHER_FORM)
        return Measured(measures.measure(call, set.cases, held.check), set.cases.size)
    }

    private class Measured(
        val score: Score,
        /** Null when the set cannot be read. */
        val cases: Int?,
    )

    private fun read(
        c: Connection,
        held: Held,
    ): CaseFile.GoldenSet {
        val text =
            c
                .query(
                    "SELECT content FROM automation.bundle_files WHERE bundle_id = ? AND path = ?",
                    held.bundle,
                    held.file,
                ) { it.getBytes(1) }
                .single()
        return CaseFile.parse(text.toString(Charsets.UTF_8)) as CaseFile.GoldenSet
    }

    private fun end(
        c: Connection,
        held: Held,
        of: Measured,
    ) {
        val score = of.score as? Score.Measured
        c.exec(
            "UPDATE automation.check_items SET state = 'done', lease = NULL, passed = ?::boolean, reason = ?, " +
                "outcome = ?::jsonb, detail = ?::jsonb $MINE",
            // Whatever the number is: it is for a person to say whether it is enough.
            if (score == null) null else true,
            (of.score as? Score.None)?.reason,
            (score?.outcome ?: of.cases?.let { cases(it) })?.toString(),
            score?.let { buildJsonObject { put(WRONG, JsonArray(it.wrong)) }.toString() },
            *held.mine(),
        )
    }

    private fun Held.mine(): Array<Any> = arrayOf(check, seq, attempt)

    companion object {
        /** What a check says of a set when nobody can be asked. */
        const val NO_GATEWAY = "this installation has no LLM gateway, so nothing is measured"
        private const val OTHER_FORM =
            "this version of the service sends the call another schema than the one that began the check; ask again"
        private const val WRONG = "wrong"

        /** What is known of a set without a score. */
        fun cases(count: Int) = buildJsonObject { put("cases", count) }

        /** The set is still in the hands of the replica that began it as the attempt that is given. */
        private const val MINE = "WHERE check_id = ? AND seq = ? AND state = 'running' AND attempts = ?"

        /** So long nobody else takes a set after its replica was last heard of. */
        private const val LEASE = "interval '2 minutes'"
        private const val SOON = "interval '5 seconds'"
        private val RENEWED: Duration = Duration.ofSeconds(30)

        /** How often a set is begun before it is given up. */
        private const val TRIES = 3
        private val CLOSE: Duration = Duration.ofSeconds(5)

        /** How long a score is tried to be written, and how long it waits after a failure. */
        private val WRITTEN: Duration = Duration.ofMinutes(2)
        private val AGAIN: Duration = Duration.ofSeconds(2)
        private val log: Logger = LoggerFactory.getLogger(ScoreRuns::class.java)
    }
}
