// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.mockk.every
import io.mockk.mockk
import org.cibseven.bpm.engine.OptimisticLockingException
import org.cibseven.bpm.engine.ProcessEngine
import org.cibseven.bpm.engine.runtime.Job
import org.cibseven.bpm.engine.runtime.JobQuery
import org.cibseven.bpm.engine.runtime.ProcessInstanceQuery
import org.tatrman.automation.Logged
import org.tatrman.automation.Unreportable
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/** What the deadline threads make of a timer that cannot be fired, against a stand-in engine. */
class DeadlineFailuresSpec :
    StringSpec({
        "a lasting fault is reported once, also when the first failure was another thread's conflict" {
            val engine = FailingEngine()
            engine.timer("t") { attempt ->
                if (attempt == 1) throw OptimisticLockingException("taken") else error("no such handler")
            }
            Logged().use { logged ->
                engine.watched(sealed = false) {
                    eventually(5.seconds) { engine.attempts("t") shouldBeGreaterThan 4 }
                    logged.ofDeadlines() shouldHaveSize 1
                }
            }
        }

        "a timer that is still there after its run was sealed is tried again, and is no fault to report" {
            val engine = FailingEngine()
            engine.timer("t") { error("the session was cut before the engine's own commit") }
            Logged().use { logged ->
                engine.watched(sealed = true) {
                    eventually(5.seconds) { engine.attempts("t") shouldBeGreaterThan 3 }
                    logged.ofDeadlines().shouldBeEmpty()
                }
            }
        }

        "an Error from one timer is that timer's failure: it is reported once, and the next timer is fired" {
            val engine = FailingEngine()
            engine.timer("a") { throw NoClassDefFoundError("gone") }
            engine.timer("b") { engine.remove("b") }
            Logged().use { logged ->
                engine.watched(sealed = false) {
                    eventually(5.seconds) {
                        engine.left() shouldHaveSize 1
                        engine.attempts("a") shouldBeGreaterThan 3
                    }
                    logged.ofDeadlines() shouldHaveSize 1
                }
            }
        }

        "a look for due timers whose failure cannot be reported is not the last one" {
            val engine = FailingEngine()
            engine.timer("t") { engine.remove("t") }
            engine.unread = Unreportable()
            engine.watched(sealed = false) {
                eventually(5.seconds) { engine.left().shouldBeEmpty() }
            }
        }
    })

/** An engine that knows due timers only, in the order they were added; each does what its spec says when it is fired. */
private class FailingEngine {
    private val timers = CopyOnWriteArrayList<Job>()
    private val fired = ConcurrentHashMap<String, Int>()
    private val acts = ConcurrentHashMap<String, (Int) -> Unit>()
    private val run = UUID.randomUUID().toString()

    /** What the next look for due timers ends with. */
    @Volatile
    var unread: Throwable? = null

    fun timer(
        id: String,
        act: (attempt: Int) -> Unit,
    ) {
        acts[id] = act
        timers +=
            mockk<Job> {
                every { this@mockk.id } returns id
                every { processInstanceId } returns "instance-$id"
            }
    }

    fun attempts(id: String): Int = fired[id] ?: 0

    fun left(): List<Job> = timers.toList()

    fun remove(id: String) {
        timers.removeIf { it.id == id }
    }

    /** One thread that looks every 10 ms. */
    suspend fun watched(
        sealed: Boolean,
        block: suspend () -> Unit,
    ) = DeadlineThreads(engine(), { sealed }, 1, Duration.ofMillis(10)).use {
        it.start()
        block()
    }

    private fun engine() =
        mockk<ProcessEngine> {
            every { managementService.createJobQuery() } answers { query() }
            every { managementService.executeJob(any()) } answers {
                val id = firstArg<String>()
                acts.getValue(id)(fired.merge(id, 1, Int::plus)!!)
            }
            every { runtimeService.createProcessInstanceQuery() } answers {
                mockk<ProcessInstanceQuery> {
                    every { processInstanceId(any()) } returns this@mockk
                    every { singleResult() } returns mockk { every { businessKey } returns run }
                }
            }
        }

    private fun query() =
        mockk<JobQuery> {
            var wanted: String? = null
            every { timers() } returns this@mockk
            every { duedateLowerThan(any()) } returns this@mockk
            every { orderByJobDuedate() } returns this@mockk
            every { orderByJobId() } returns this@mockk
            every { asc() } returns this@mockk
            every { jobId(any()) } answers {
                wanted = firstArg()
                this@mockk
            }
            every { listPage(any(), any()) } answers {
                unread?.let {
                    unread = null
                    throw it
                }
                this@FailingEngine.timers.drop(firstArg()).take(secondArg())
            }
            every { singleResult() } answers { this@FailingEngine.timers.find { it.id == wanted } }
        }
}
