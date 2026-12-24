// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.cibseven.bpm.engine.OptimisticLockingException
import org.cibseven.bpm.engine.impl.cfg.TransactionState
import org.cibseven.bpm.engine.impl.context.Context
import org.slf4j.LoggerFactory
import org.tatrman.automation.journal.exec
import java.sql.Connection
import java.sql.Timestamp
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * Everything that reaches past the engine's public API. Check each place at every engine upgrade:
 * 1. the locks of its jobs, by SQL on `act_ru_job`: renewed while a step runs, released at start;
 * 2. [connection], the connection of its running transaction with a rollback of our own;
 * 3. the unique index on `act_ru_execution` (V19): one instance per run.
 *
 * [locks] is a small pool of its own. A step's thread already holds a connection of the engine's pool; were it to wait
 * there for a second one, enough such threads would stop each other for good.
 */
internal class EngineInternals(
    private val locks: DataSource,
    private val replica: String,
    private val lockTime: Duration,
    private val renewEvery: Duration,
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(EngineInternals::class.java)
    private val inFlight: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val timer =
        Executors.newSingleThreadScheduledExecutor { Thread(it, "engine-locks").apply { isDaemon = true } }

    fun start() {
        val every = renewEvery.toMillis()
        timer.scheduleAtFixedRate({ inFlight.forEach(::renewQuietly) }, every, every, TimeUnit.MILLISECONDS)
    }

    /** A dead predecessor's locks are ours by name: no other live process can be running those jobs. */
    fun releaseOwnLocks(): Int =
        locks.connection.use { c ->
            c.autoCommit = true
            c.exec("UPDATE act_ru_job SET lock_owner_ = NULL, lock_exp_time_ = NULL WHERE lock_owner_ = ?", replica)
        }

    /**
     * Runs a step under its job's lock and renews the lock until the step ends. Only the jobs of steps in flight are
     * renewed: renewing all of this process's jobs would keep a failed one locked for ever.
     */
    fun <T> hold(
        job: String?,
        block: () -> T,
    ): T {
        if (job == null) return block()
        // The engine hands a job back without counting a try when it sees this exception.
        if (!renew(job, lockTime.dividedBy(10))) {
            throw OptimisticLockingException("the lock of job $job was lost before its step began")
        }
        inFlight += job
        try {
            return block()
        } finally {
            inFlight -= job
        }
    }

    private fun renewQuietly(job: String) {
        try {
            if (!renew(job, Duration.ZERO)) log.warn("the lock of job {} is no longer ours", job)
        } catch (e: Exception) {
            log.warn("the lock of job {} could not be renewed: {}", job, e.javaClass.simpleName)
        }
    }

    /** False when the lock is another's, or has less than [margin] left. */
    private fun renew(
        job: String,
        margin: Duration,
    ): Boolean =
        locks.connection.use { c ->
            c.autoCommit = true
            val now = System.currentTimeMillis()
            c.exec(
                "UPDATE act_ru_job SET lock_exp_time_ = ? WHERE id_ = ? AND lock_owner_ = ? AND lock_exp_time_ > ?",
                Timestamp(now + lockTime.toMillis()),
                job,
                replica,
                Timestamp(now + margin.toMillis()),
            ) == 1
        }

    override fun close() {
        timer.shutdownNow()
    }

    companion object {
        /**
         * The connection of the engine's running transaction, for a row that must commit or roll back with it. The
         * engine rolls back only what it wrote itself, and closing its session then commits the rest; the listener
         * makes its rollback ours too.
         */
        fun connection(): Connection {
            val context = Context.getCommandContext()
            val connection = context.dbSqlSession.sqlSession.connection
            context.transactionContext.addTransactionListener(TransactionState.ROLLINGBACK) { connection.rollback() }
            return connection
        }
    }
}
