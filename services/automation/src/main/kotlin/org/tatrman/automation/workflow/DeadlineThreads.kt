// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.automation.EndOfMemory
import org.cibseven.bpm.engine.OptimisticLockingException
import org.cibseven.bpm.engine.ProcessEngine
import org.cibseven.bpm.engine.runtime.Job
import org.slf4j.LoggerFactory
import org.tatrman.automation.databaseError
import java.time.Duration
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Threads of the service's own that fire due deadline timers. The engine fires a timer on a job thread, and a step
 * holds one for its whole call: with every job thread in a call no deadline would be kept. The engine also gives up on
 * a timer whose retries are used up; here the count does not matter. All of it is the engine's public API.
 *
 * The engine's job threads and the other replicas fire the same timers. Who comes second fails, and that is no error:
 * what a failed attempt means is read from the timer and the run ([sealed]), not from the exception.
 */
internal class DeadlineThreads(
    private val engine: ProcessEngine,
    private val sealed: (UUID) -> Boolean,
    private val threads: Int,
    private val every: Duration,
) : AutoCloseable {
    /** A timer that failed [failures] times in a row and is left alone until [until], by `System.nanoTime`. */
    private class Pause(
        val failures: Int,
        val length: Duration,
        val until: Long,
        val reported: Boolean,
    )

    private enum class After { GONE, SEALED, OPEN }

    private val log = LoggerFactory.getLogger(DeadlineThreads::class.java)
    private val inHand: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val pauses = ConcurrentHashMap<String, Pause>()
    private val blind = AtomicBoolean()
    private val pool =
        Executors.newScheduledThreadPool(threads.coerceAtLeast(1)) {
            Thread(it, "engine-deadlines").apply { isDaemon = true }
        }

    fun start() {
        val ms = every.toMillis()
        repeat(threads) { pool.scheduleWithFixedDelay(::look, ms * (it + 1) / threads, ms, TimeUnit.MILLISECONDS) }
    }

    /** Lets nothing through, not even what the report ends with: a task that throws is not run again. */
    private fun look() {
        try {
            fireDue()
            if (blind.getAndSet(false)) log.info("due deadlines are read again")
        } catch (e: Throwable) {
            EndOfMemory.tell(e)
            try {
                if (!blind.getAndSet(true)) {
                    log.warn("due deadlines cannot be read; trying again{}", e.databaseError(), e)
                }
            } catch (_: Throwable) {
                // Not runCatching: it needs memory itself, for its result.
            }
        }
    }

    /** Page after page in the order of the due dates; what stays behind is read past, so that it holds up no other. */
    private fun fireDue() {
        val due =
            engine.managementService
                .createJobQuery()
                .timers()
                .duedateLowerThan(Date())
                .orderByJobDuedate()
                .asc()
                .orderByJobId()
                .asc()
        var behind = 0
        do {
            val page = due.listPage(behind, PAGE)
            behind += page.count { !pool.isShutdown && !fire(it) }
        } while (page.size == PAGE && !pool.isShutdown)
        val now = System.nanoTime()
        pauses.values.removeIf { now - it.until > FORGET.toNanos() }
    }

    /** False when the timer is still there. */
    private fun fire(timer: Job): Boolean {
        val pause = pauses[timer.id]
        if (pause != null && System.nanoTime() - pause.until < 0) return false
        if (!inHand.add(timer.id)) return false
        try {
            engine.managementService.executeJob(timer.id)
            pauses -= timer.id
            return true
        } catch (e: Throwable) {
            EndOfMemory.tell(e)
            // An Error too: it is this timer's, and must not end the look for the others.
            return failed(timer, pause, e)
        } finally {
            inHand -= timer.id
        }
    }

    private fun failed(
        timer: Job,
        pause: Pause?,
        cause: Throwable,
    ): Boolean {
        val after =
            try {
                after(timer)
            } catch (e: Exception) {
                EndOfMemory.tell(e)
                cause.addSuppressed(e)
                After.OPEN
            }
        if (after == After.GONE) {
            log.debug("deadline timer {} was fired by another thread", timer.id)
            pauses -= timer.id
            return true
        }
        val failures = (pause?.failures ?: 0) + 1
        val length = pause?.length?.multipliedBy(2)?.coerceAtMost(LONGEST_PAUSE) ?: every
        val reported = pause?.reported ?: false
        // An engine thread that has just taken the timer changed its row; a first conflict says no more than that.
        val report = after == After.OPEN && !reported && (failures > 1 || cause !is OptimisticLockingException)
        pauses[timer.id] = Pause(failures, length, System.nanoTime() + length.toNanos(), reported || report)
        if (report) {
            log.warn(
                "deadline timer {} of instance {} cannot be fired; trying again{}",
                timer.id,
                timer.processInstanceId,
                cause.databaseError(),
                cause,
            )
        } else {
            log.debug("deadline timer {} failed {} time(s): {}", timer.id, failures, cause.message)
        }
        return false
    }

    private fun after(timer: Job): After {
        engine.managementService
            .createJobQuery()
            .jobId(timer.id)
            .singleResult() ?: return After.GONE
        val run =
            engine.runtimeService
                .createProcessInstanceQuery()
                .processInstanceId(timer.processInstanceId)
                .singleResult()
                ?.businessKey ?: return After.GONE
        return if (sealed(UUID.fromString(run))) After.SEALED else After.OPEN
    }

    override fun close() {
        pool.shutdown()
        if (!pool.awaitTermination(CLOSE_SECONDS, TimeUnit.SECONDS)) log.warn("a deadline is still being kept at close")
    }

    private companion object {
        const val PAGE = 50
        const val CLOSE_SECONDS = 10L
        val LONGEST_PAUSE: Duration = Duration.ofSeconds(30)

        /** A timer that still fails is tried again long before this; what is older belongs to one that is gone. */
        val FORGET: Duration = Duration.ofMinutes(1)
    }
}
