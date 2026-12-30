// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.JsonObject
import org.cibseven.bpm.engine.impl.context.Context
import org.cibseven.bpm.engine.impl.persistence.entity.ExecutionEntity
import org.tatrman.automation.journal.Entry
import org.tatrman.automation.journal.Journal
import java.sql.Connection
import java.sql.PreparedStatement
import javax.sql.DataSource
import ch.qos.logback.classic.Level
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.cibseven.bpm.engine.OptimisticLockingException
import org.cibseven.bpm.engine.impl.jobexecutor.ExecuteJobHelper
import org.tatrman.automation.Logged
import java.time.Duration
import java.util.UUID

/** Who gets the place of a large evaluation, and when, with jobs that only note what they are told. */
class LargePlaceSpec :
    StringSpec({
        val pause = Duration.ofSeconds(5)

        class Jobs : WaitingJobs {
            val freed = mutableListOf<String>()
            val woken = mutableListOf<String>()
            val answers = mutableMapOf<String, Woken>()
            var meanwhile: () -> Unit = {}

            override fun waits(
                job: String,
                pause: Duration,
            ) {
                freed += job
                meanwhile()
            }

            override fun wake(job: String) = (answers[job] ?: Woken.YES).also { woken += job }
        }

        var time = 0L
        val jobs = Jobs()

        fun place(maxSeen: Int = 10): LargePlace {
            time = 0
            jobs.freed.clear()
            jobs.woken.clear()
            jobs.answers.clear()
            jobs.meanwhile = {}
            return LargePlace(jobs, 1_000, pause, { time }, maxSeen)
        }

        fun of(
            recipe: String,
            keyed: Boolean = false,
            model: String = "m1",
            who: String = "ada",
            world: String = "hero",
        ) = Evaluated(recipe, listOf("f1", model), keyed, Evaluated.Reader(world, who))

        fun LargePlace.refused(
            job: String,
            what: Evaluated = of(job),
        ) {
            shouldThrow<PlaceTaken> { enter(job, RUN, what) }
            left(job)
        }

        "one at a time, in the order of the first asking, and the next is offered as soon as the place is free" {
            val place = place()
            val a = place.enter("a", RUN, of("a"))
            place.refused("b")
            place.refused("c")
            place.refused("b")
            jobs.freed shouldContainExactly listOf("b", "c", "b")
            jobs.woken.shouldBeEmpty()

            a.end()
            jobs.woken shouldContainExactly listOf("b")
            // c comes by itself just before b.
            place.refused("c")
            val b = place.enter("b", RUN, of("b"))
            place.refused("d")
            b.end()
            jobs.woken.last() shouldBe "c"
            place.enter("c", RUN, of("c")).end()
            jobs.woken.last() shouldBe "d"
            place.enter("d", RUN, of("d")).end()
        }

        "a recipe that is given the set of another step may be large, whatever it was with the first one" {
            val place = place()

            fun given(set: String) = of("lines").copy(given = listOf(set))
            place.enter("a", RUN, given("missing=first/lines")).run {
                sized(10)
                end()
            }
            // Small the last time, it takes no place; the other one is not known yet.
            val small = place.enter("b", RUN, given("missing=first/lines"))
            val unknown = place.enter("c", RUN, given("missing=second/lines"))
            place.refused("d", given("missing=third/lines"))
            small.end()
            unknown.end()
        }

        "the place is given back once, however often its end is told" {
            val place = place()
            val a = place.enter("a", RUN, of("a"))
            a.end()
            val b = place.enter("b", RUN, of("b"))
            a.end()
            a.sized(1)
            place.refused("c")
            b.end()
            place.enter("c", RUN, of("c"))
        }

        "a request gets the place at once or not at all, and leaves nothing behind" {
            val place = place()
            val asked = checkNotNull(place.tryEnter("a case"))
            place.tryEnter("another") shouldBe null
            jobs.woken.shouldBeEmpty()
            // The job waits, and is offered as soon as the request has its answer; the second close changes nothing.
            place.refused("b")
            asked.close()
            jobs.woken shouldContainExactly listOf("b")
            asked.close()
            jobs.woken shouldContainExactly listOf("b")
            // It waits still, so the place is its own.
            place.tryEnter("a case") shouldBe null
            val b = place.enter("b", RUN, of("b"))
            place.tryEnter("a case") shouldBe null
            b.end()
            checkNotNull(place.tryEnter("a case")).close()
        }

        "a request does not wait for a job that has gone, and says nothing of what is small" {
            val place = place()
            place.enter("a", RUN, of("lines")).sized(10)
            val held = place.enter("l", RUN, of("orders"))
            place.refused("gone")
            held.end()
            place.tryEnter("a case") shouldBe null
            time = pause.multipliedBy(7).toNanos()
            checkNotNull(place.tryEnter("a case")).use {
                // One seen small goes beside it, and stays small.
                place.enter("c", RUN, of("lines")).sized(10)
                place.refused("d", of("orders"))
            }
            jobs.woken.last() shouldBe "d"
        }

        "one seen small goes beside a large one, and gives the place back as soon as it is seen" {
            val place = place()
            val first = place.enter("a", RUN, of("lines"))
            place.refused("b", of("lines"))
            first.sized(1_000)
            // Its evaluation still goes on.
            jobs.woken shouldContainExactly listOf("b")
            // It has waited, so it goes before a new one.
            place.refused("l", of("orders"))
            place.enter("b", RUN, of("lines")).sized(1_000)
            val large = place.enter("l", RUN, of("orders"))
            place.enter("c", RUN, of("lines"))
            large.sized(1_001)
            place.refused("d", of("orders"))
        }

        "small is known for the recipe at its fingerprints, and with a key apart from without one" {
            val place = place()
            place.enter("a", RUN, of("lines", keyed = true)).sized(10)
            place.enter("l", RUN, of("orders"))
            place.enter("b", RUN, of("lines", keyed = true))
            place.refused("c", of("lines", keyed = false))
            place.refused("d", of("lines", keyed = true, model = "m2"))
            place.refused("e", of("other", keyed = true))
        }

        "small is known for who reads, and in which world" {
            val place = place()
            place.enter("a", RUN, of("lines")).sized(10)
            place.enter("l", RUN, of("orders"))
            place.enter("b", RUN, of("lines"))
            place.refused("c", of("lines", who = "bob"))
            place.refused("d", of("lines", world = "other"))
        }

        "one that was large once needs the place from then on, however small it is later" {
            val place = place()
            place.enter("a", RUN, of("lines")).run {
                sized(5_000)
                end()
            }
            place.enter("b", RUN, of("lines")).run {
                large shouldBe true
                sized(10)
                end()
            }
            place.enter("c", RUN, of("lines")).run {
                large shouldBe true
                // Nor does one take the mark away that ends before its size is known.
                end()
            }
            place.enter("d", RUN, of("lines")).run {
                sized(10)
                end()
            }
            place.enter("l", RUN, of("orders"))
            place.refused("e", of("lines"))
        }

        "so many are remembered, and the one that was not asked for the longest is forgotten: it needs the place" {
            val place = place(maxSeen = 2)
            for (recipe in listOf("one", "two")) place.enter(recipe, RUN, of(recipe)).sized(10)
            place.enter("again", RUN, of("one"))
            place.enter("three", RUN, of("three")).sized(10)
            place.enter("l", RUN, of("orders"))
            place.enter("a", RUN, of("one"))
            place.enter("b", RUN, of("three"))
            place.refused("c", of("two"))
        }

        "one that was small and is large now ends its work, and needs the place from then on" {
            val place = place()
            place.enter("a", RUN, of("lines")).sized(10)
            val large = place.enter("l", RUN, of("orders"))
            val grown = place.enter("b", RUN, of("lines"))
            grown.sized(5_000)
            place.refused("c", of("lines"))
            grown.end()
            // It never had the place, so it gives none back.
            place.refused("d", of("lines"))
            large.end()
            place.enter("c", RUN, of("lines")).end()
        }

        "one known as small that ends before its size is known needs the place the next time" {
            val place = place()
            val first = place.enter("a", RUN, of("lines"))
            first.sized(10)
            first.end()
            val large = place.enter("l", RUN, of("orders"))
            // The end of the one before did not take the mark away; the end of this one does.
            place.enter("b", RUN, of("lines")).end()
            place.refused("c", of("lines"))
            large.end()
            place.enter("c", RUN, of("lines")).end()
        }

        "one that ends when not all of it was read is large by what it held, and never small" {
            val place = place()
            place.enter("a", RUN, of("lines")).run {
                sized(10, all = false)
                end()
            }
            place.enter("b", RUN, of("lines")).run {
                large shouldBe true
                sized(5_000, all = false)
                end()
            }
            place.enter("c", RUN, of("lines")).run {
                sized(10)
                end()
            }
            place.enter("d", RUN, of("lines")).large shouldBe true
        }

        "the place is held until the journal has the end of the step" {
            val place = place()
            val journal = mockk<Journal>()
            var waited = false
            every { journal.enter(RUN, "a", any(), any()) } returns Entry.Perform(1)
            every { journal.finish(RUN, "a", any(), any(), any()) } answers {
                place.refused("other")
                waited = true
                "ok"
            }
            val statement = mockk<PreparedStatement>(relaxed = true) { every { executeUpdate() } returns 1 }
            val connection = mockk<Connection>(relaxed = true) { every { prepareStatement(any()) } returns statement }
            val locks = mockk<DataSource> { every { this@mockk.connection } returns connection }
            val step =
                Step("decide", write = false, evaluates = of("lines")) { StepAnswer.Done(JsonObject(emptyMap())) }
            val execution =
                mockk<ExecutionEntity>(relaxed = true) {
                    every { currentActivityId } returns "a"
                    every { processBusinessKey } returns "$RUN"
                    every { processDefinition.key } returns "p"
                    every { processInstance.superExecution } returns null
                    every { processInstanceId } returns "i"
                }
            Context.setCommandContext(mockk { every { currentJob } returns mockk { every { id } returns "job" } })
            try {
                EngineInternals(locks, "replica-0", Duration.ofSeconds(30), Duration.ofSeconds(10)).use {
                    TtrStep(mockk { every { step(RUN, "p", "a") } returns step }, journal, it, place).execute(execution)
                }
            } finally {
                Context.removeCommandContext()
            }
            waited shouldBe true
            place.enter("other", RUN, of("other")).end()
        }

        "the first in the queue is cancelled, or another replica has it: the next one is offered" {
            val place = place()
            val a = place.enter("a", RUN, of("a"))
            listOf("b", "c", "d").forEach { place.refused(it) }
            jobs.answers["b"] = Woken.GONE
            jobs.answers["c"] = Woken.OURS
            a.end()
            jobs.woken shouldContainExactly listOf("b", "c", "d")
            // c is with a thread of ours and stands before d; b has lost its turn.
            place.enter("c", RUN, of("c"))
            place.refused("d")
            place.refused("b")
        }

        "the one that was offered in the place of another gets the place" {
            val place = place()
            val a = place.enter("a", RUN, of("a"))
            listOf("b", "c").forEach { place.refused(it) }
            jobs.answers["b"] = Woken.OURS
            a.end()
            place.enter("c", RUN, of("c"))
        }

        "the database is away when the place comes free: nobody loses the turn, and the pause brings the first" {
            val place = place()
            val a = place.enter("a", RUN, of("a"))
            listOf("b", "c").forEach { place.refused(it) }
            jobs.answers["b"] = Woken.UNKNOWN
            a.end()
            jobs.woken shouldContainExactly listOf("b")
            time += pause.toNanos()
            jobs.answers.clear()
            place.refused("c")
            place.enter("b", RUN, of("b"))
        }

        "a job is freed when the engine has finished with it, and not before" {
            val place = place()
            val a = place.enter("a", RUN, of("a"))
            shouldThrow<PlaceTaken> { place.enter("b", RUN, of("b")) }
            jobs.freed.shouldBeEmpty()
            // The place comes free before that: nothing can offer the job yet, and nothing else goes before it.
            a.end()
            jobs.woken.shouldBeEmpty()
            place.refused("c")
            jobs.freed shouldContainExactly listOf("c")
            jobs.woken.shouldBeEmpty()
            place.left("b")
            jobs.freed shouldContainExactly listOf("c", "b")
            jobs.woken shouldContainExactly listOf("b")
            place.enter("b", RUN, of("b"))
        }

        "the place comes free while a job is being freed: it is offered again at once" {
            val place = place()
            val a = place.enter("a", RUN, of("a"))
            jobs.meanwhile = { a.end() }
            place.refused("b")
            jobs.woken shouldContainExactly listOf("b")
            place.enter("b", RUN, of("b"))
        }

        "a job with another end is not freed" {
            val place = place()
            val a = place.enter("a", RUN, of("a"))
            place.left("a")
            place.left("z")
            a.end()
            place.left("a")
            jobs.freed.shouldBeEmpty()
        }

        "one whose step is over goes on without the place, and only one that would go back is asked" {
            val place = place()
            var asked = 0
            val over = { true.also { asked++ } }
            val a = place.enter("a", RUN, of("a"), over)
            asked shouldBe 0
            place.refused("b")
            place.refused("c")
            place.enter("b", RUN, of("b"), over).end()
            asked shouldBe 1
            // It stands before nobody any more, and has not given back a place that it never had.
            place.refused("d")
            a.end()
            jobs.woken shouldContainExactly listOf("c")
        }

        "one that does not ask any more holds up nobody" {
            val place = place()
            val a = place.enter("a", RUN, of("a"))
            place.refused("b")
            place.refused("c")
            // The engine has it, and never offers it.
            a.end()
            repeat(6) {
                time += pause.toNanos()
                place.refused("c")
            }
            time += 1
            place.enter("c", RUN, of("c"))
        }

        "a job that begins to wait is told once, with whom it waits for and how many wait" {
            val place = place()
            place.enter("a", RUN, of("orders"))
            val lines =
                Logged(Level.INFO).use { logged ->
                    repeat(3) { place.refused("b", of("lines")) }
                    place.refused("c", of("prices"))
                    logged.of(LargePlace::class.java)
                }
            lines.size shouldBe 2
            lines[0] shouldContain
                "the recipe lines in the run $RUN waits for the large one of the recipe orders in the run $RUN"
            lines[0] shouldContain "1 wait(s)"
            lines[1] shouldContain "the recipe prices in the run $RUN waits for the large one of the recipe orders"
            lines[1] shouldContain "2 wait(s)"
        }

        "an expression over whole sets is known by its step, and is told apart from a recipe" {
            fun expression(step: String) = of("").copy(step = step)
            val place = place()
            place.enter("a", RUN, expression("total")).sized(10)
            // The same step is known as small; another one of the same workflow, and a recipe, are not.
            val large = place.enter("l", RUN, expression("largest"))
            place.enter("b", RUN, expression("total")).sized(10)
            val lines =
                Logged(Level.INFO).use { logged ->
                    place.refused("c", expression("asks"))
                    place.refused("d", of(""))
                    logged.of(LargePlace::class.java)
                }
            lines.first() shouldContain "the expression of the step asks in the run $RUN waits for the large one of " +
                "the expression of the step largest in the run $RUN"
            shouldThrow<PlaceTaken> { place.enter("c", RUN, expression("asks")) }.message shouldBe
                "the expression of the step asks waits for the place of a large evaluation"
            large.end()
        }

        "the engine's warning is kept out for a job that waits, and told for every other conflict" {
            val told = mutableListOf<Throwable?>()
            val handler = HandBacks(ExecuteJobHelper.ExceptionLoggingHandler { _, e -> told += e })
            val conflict = OptimisticLockingException("the lock of job j was lost before its step began")
            val wrapped = IllegalStateException("a delegate failed", PlaceTaken("waits"))
            val memory = OutOfMemoryError("Java heap space")
            listOf(PlaceTaken("waits"), wrapped, conflict, memory, null).forEach {
                handler.exceptionWhileExecutingJob("j", it)
            }
            told shouldContainExactly listOf(conflict, memory, null)
        }
    })

private val RUN = UUID.fromString("00000000-0000-0000-0000-000000000312")
