// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.cibseven.bpm.engine.OptimisticLockingException
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.UUID

/**
 * What tells one evaluation from another before anything of it is read. With a key and without one a recipe reads parts
 * of very different sizes, and so it does for two principals, of whom one may see few rows.
 */
data class Evaluated(
    val recipe: String,
    val fingerprints: List<String>,
    val keyed: Boolean,
    val reader: Reader,
    /** The step whose expression reads whole sets, when that is what is evaluated; there is no recipe then. */
    val step: String? = null,
    /** The steps whose sets it is given, each with its workflow: another one's set has another size. */
    val given: List<String> = emptyList(),
) {
    /** For the log. */
    internal val words: String get() = step?.let { "the expression of the step $it" } ?: "the recipe $recipe"

    /** Whose rows are read, and of which world. */
    data class Reader(
        val world: String,
        val principal: String,
    )
}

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
 * An evaluation is small when the same one was seen with parts that held at most [smallBytes] together, and never with more;
 * every other needs the place, one not seen yet included, because a size is known only when the memory for it is used.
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
    /** So many evaluations are remembered. One that is forgotten counts as not seen yet, and needs the place. */
    private val maxSeen: Int = 10_000,
) {
    /** What was seen, true when it was large once. The one that was not asked for the longest goes first. */
    private val seen =
        object : LinkedHashMap<Evaluated, Boolean>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<Evaluated, Boolean>) = size > maxSeen
        }

    /** Who has the place, in words for the log; null when it is free. */
    private var holder: String? = null

    /** Each with the time it last asked, in the order of the first asking. */
    private val waiting = LinkedHashMap<String, Long>()

    /** Those that go back, and that the engine has not finished with. Nobody can offer them yet. */
    private val leaving = HashSet<String>()

    /** Offered again when the place came free, although others may stand before it. */
    private var woken: String? = null

    /**
     * The turn of the evaluation [what] of [run] in [job]; it throws [PlaceTaken] when there is none now. One whose step is
     * [over] already evaluates nothing, and goes on without the place; it is asked only of a job that would go back.
     */
    fun enter(
        job: String,
        run: UUID,
        what: Evaluated,
        over: () -> Boolean = { false },
    ): Turn {
        val asked =
            synchronized(this) {
                forget()
                val free = holder == null && (woken == job || waiting.isEmpty() || waiting.keys.first() == job)
                when {
                    seen[what] == false -> Asked(Turn(what, holds = false))
                    free ->
                        Asked(Turn(what, holds = true)).also {
                            holder =
                                "the large one of ${what.words} in the run $run"
                        }
                    else -> Asked(null, waiting.put(job, now()) == null, waiting.size, holder)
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
                "{} in the run {} waits for {}; {} wait(s)",
                if (what.step == null) "the decision of ${what.words}" else what.words,
                run,
                asked.holder ?: "those before it",
                asked.waiting,
            )
        }
        synchronized(this) { leaving += job }
        throw PlaceTaken("${what.words} waits for the place of a large evaluation")
    }

    /**
     * The place for [what] a request asks, which has no job and so nothing that could wait: null when it is taken, and
     * when a job waits for it. It leaves nothing behind, and says nothing of any recipe's size. Closed, more than once
     * does no harm, it offers the place to the first job.
     */
    fun tryEnter(what: String): AutoCloseable? {
        // Made before the place is taken: with no memory left for it, nobody could give the place back.
        var holds = false
        val asked =
            AutoCloseable {
                val held =
                    synchronized(this) {
                        holds.also {
                            if (it) holder = null
                            holds = false
                        }
                    }
                if (held) passOn()
            }
        synchronized(this) {
            forget()
            if (holder != null || waiting.isNotEmpty()) return null
            holder = what
            holds = true
        }
        return asked
    }

    /** One that does not ask any more has another end; the others must not wait for it. */
    private fun forget() = waiting.values.removeIf { now() - it > pause.toNanos() * PAUSES_TO_BE_GONE }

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
        val holder: String? = null,
    )

    /** Offers the first job that can be offered. When none can, each comes again by itself after its pause. */
    private fun passOn() {
        val passed = HashSet<String>()
        while (true) {
            val next =
                synchronized(this) {
                    if (holder != null) return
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
        /** It was given the place, whether or not it still has it. */
        val large = holds

        /** Whether it has told what it holds. */
        private var told = false

        /**
         * What it has read holds [bytes] together in the heap. Large once is large from then on, however small it is now.
         * When that is not [all] that it reads, it may be large, and is never small.
         */
        fun sized(
            bytes: Long,
            all: Boolean = true,
        ) {
            val isSmall = bytes <= smallBytes
            if (isSmall && !all) return
            synchronized(this@LargePlace) {
                told = true
                if (!isSmall) seen[what] = true else seen.putIfAbsent(what, false)
            }
            if (isSmall) end()
        }

        /** On every way out; more than once does no harm. */
        fun end() {
            synchronized(this@LargePlace) {
                // Refused, out of time or broken before anything was known of it: it may be large by now.
                if (!told) seen.remove(what, false)
                if (!holds) return
                holds = false
                holder = null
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
