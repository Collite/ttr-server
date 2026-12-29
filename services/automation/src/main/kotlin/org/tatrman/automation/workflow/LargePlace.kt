// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.cibseven.bpm.engine.OptimisticLockingException
import org.slf4j.LoggerFactory
import java.time.Duration

/**
 * What tells one evaluation from another before anything of it is read. With a key and without one a recipe reads parts
 * of very different sizes.
 */
data class Evaluated(
    val recipe: String,
    val fingerprints: List<String>,
    val keyed: Boolean,
)

/** The step's job has gone back to the engine. A job that ends with this exception counts no try. */
internal class PlaceTaken(
    message: String,
) : OptimisticLockingException(message)

/** The engine's jobs, as far as the place needs them. */
internal interface WaitingJobs {
    /** Frees [job], which this process still has, and which is offered again after a [pause]. */
    fun waits(
        job: String,
        pause: Duration,
    )

    /** Offers [job] again now. */
    fun wake(job: String): Woken
}

internal enum class Woken {
    YES,

    /** A thread of this process has it: it is about to ask, or has just asked. */
    OURS,

    /** Its run has ended, or another replica has it. */
    GONE,

    /** The database did not answer, and would not for the next one either. */
    UNKNOWN,
}

/**
 * The one place of this process for a large evaluation: two over parts at the message's limit do not fit in its memory.
 * An evaluation is small when the same one was last seen with parts of at most [smallBytes] together; every other needs
 * the place, one not seen yet included, because a size is known only when the memory for it is used.
 *
 * Nobody waits here on a thread, or enough large ones would stop every run. When the place is taken the job goes back to
 * the engine, and the jobs get the place in the order in which they first asked: the first is offered again as soon as the
 * place is free, and every one after a [pause] in any case.
 *
 * A job is freed only when the engine has finished with it ([left]). Freed before, it could be taken again while its thread
 * is still on the way out, and the engine, which then sets the job's time itself, could undo what offered it.
 */
internal class LargePlace(
    private val jobs: WaitingJobs,
    private val smallBytes: Long,
    private val pause: Duration = Duration.ofSeconds(5),
    private val now: () -> Long = System::nanoTime,
) {
    private val small = HashSet<Evaluated>()
    private var taken = false

    /** Each with the time it last asked, in the order of the first asking. */
    private val waiting = LinkedHashMap<String, Long>()

    /** Those that go back, and that the engine has not finished with. Nobody can offer them yet. */
    private val leaving = HashSet<String>()

    /** Offered again when the place came free, although others may stand before it. */
    private var woken: String? = null

    /**
     * The turn of the evaluation [what] in [job]; it throws [PlaceTaken] when there is none now. One whose step is
     * [over] already evaluates nothing, and goes on without the place; it is asked only of a job that would go back.
     */
    fun enter(
        job: String,
        what: Evaluated,
        over: () -> Boolean = { false },
    ): Turn {
        val asked =
            synchronized(this) {
                // One that does not ask any more has another end; the others must not wait for it.
                waiting.values.removeIf { now() - it > pause.toNanos() * PAUSES_TO_BE_GONE }
                val free = !taken && (woken == job || waiting.isEmpty() || waiting.keys.first() == job)
                when {
                    what in small -> Asked(Turn(what, holds = false))
                    free -> Asked(Turn(what, holds = true)).also { taken = true }
                    else -> Asked(null, waiting.put(job, now()) == null, waiting.size)
                }.also {
                    if (it.turn != null) {
                        waiting -= job
                        if (woken == job) woken = null
                    }
                }
            }
        asked.turn?.let { return it }
        if (over()) {
            synchronized(this) { waiting -= job }
            // It may have been the first, and the place free since.
            passOn()
            return Turn(what, holds = false, over = true)
        }
        if (asked.first) {
            log.info(
                "a decision of the recipe {} waits: another large one is under way in this process; {} wait(s)",
                what.recipe,
                asked.waiting,
            )
        }
        synchronized(this) { leaving += job }
        throw PlaceTaken("the recipe ${what.recipe} waits for the place of a large evaluation")
    }

    /** The engine has finished with [job], whatever its end. */
    fun left(job: String) {
        if (synchronized(this) { job !in leaving }) return
        jobs.waits(job, pause)
        synchronized(this) { leaving -= job }
        // The place may have come free before the job was.
        passOn()
    }

    private class Asked(
        val turn: Turn?,
        val first: Boolean = false,
        val waiting: Int = 0,
    )

    /** Offers the first job that can be offered. When none can, each comes again by itself after its pause. */
    private fun passOn() {
        val passed = HashSet<String>()
        while (true) {
            val next =
                synchronized(this) {
                    if (taken) return
                    val first = waiting.keys.firstOrNull { it !in passed } ?: return
                    // It is offered as soon as it can be.
                    if (first in leaving) return
                    first.also { woken = it }
                }
            when (jobs.wake(next)) {
                Woken.YES, Woken.UNKNOWN -> return
                Woken.OURS -> passed += next
                Woken.GONE -> synchronized(this) { waiting -= next }
            }
        }
    }

    inner class Turn internal constructor(
        private val what: Evaluated,
        private var holds: Boolean,
        /** It has no place, and evaluates nothing. */
        val over: Boolean = false,
    ) {
        /** The parts have come: their messages had [bytes] together, null when nobody has counted them. */
        fun sized(bytes: Long?) {
            val isSmall = bytes != null && bytes <= smallBytes
            synchronized(this@LargePlace) { if (isSmall) small += what else small -= what }
            if (isSmall) end()
        }

        /** On every way out; more than once does no harm. */
        fun end() {
            synchronized(this@LargePlace) {
                if (!holds) return
                holds = false
                taken = false
            }
            passOn()
        }
    }

    private companion object {
        /** So many pauses without asking, and a job has gone. The engine may offer one a pause late. */
        const val PAUSES_TO_BE_GONE = 6
        val log = LoggerFactory.getLogger(LargePlace::class.java)!!
    }
}
