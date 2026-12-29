// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.cibseven.bpm.engine.impl.context.Context
import org.cibseven.bpm.engine.impl.persistence.entity.ExecutionEntity
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.journal.Entry
import org.tatrman.automation.journal.Journal
import org.tatrman.automation.journal.KnownSends
import org.tatrman.automation.journal.Row
import java.sql.SQLException
import java.time.Duration
import java.util.UUID

/** A step in which the memory runs out, on a journal that only notes what it is told. */
class StepOutOfMemorySpec :
    StringSpec({
        val run = UUID.randomUUID()
        val outcomes = mutableListOf<Any?>()
        val branches = mutableListOf<Any?>()
        val journal = mockk<Journal>()

        beforeEach {
            outcomes.clear()
            branches.clear()
            clearMocks(journal)
            every { journal.enter(run, "a", any(), any()) } returns Entry.Perform(1)
            every { journal.broke(any(), any(), any(), any()) } returns Unit
            every { journal.outOfMemory(any(), any(), any(), any(), any(), any(), any()) } returns
                Entry.Answered("failed")
            Context.setCommandContext(mockk { every { currentJob } returns null })
        }
        afterEach { Context.removeCommandContext() }

        fun enter(step: Step) {
            val workflows = mockk<Workflows> { every { step(run, "p", "a") } returns step }
            val internals = EngineInternals(mockk(), "replica-0", Duration.ofSeconds(30), Duration.ofSeconds(10))
            val execution =
                mockk<ExecutionEntity>(relaxed = true) {
                    every { currentActivityId } returns "a"
                    every { processBusinessKey } returns "$run"
                    every { processDefinition.key } returns "p"
                    every { processInstance.superExecution } returns null
                    every { processInstanceId } returns "i"
                    every { setVariable("ttr_a_outcome", any()) } answers { outcomes += secondArg<Any?>() }
                    every { setVariable("ttr_a_branch", any()) } answers { branches += secondArg<Any?>() }
                }
            internals.use { TtrStep(workflows, journal, it, LargePlace(it, 0)).execute(execution) }
        }

        "the step is told as failed, and the engine sees no error, so that it does not enter it again" {
            var entered = 0
            val step =
                Step("query", write = false) {
                    entered++
                    throw OutOfMemoryError("Java heap space")
                }
            enter(step)
            entered shouldBe 1
            outcomes shouldContainExactly listOf("failed")
            verify(exactly = 1) { journal.outOfMemory(run, "a", step, 1, 1, 1, came = false) }
            verify(exactly = 0) { journal.broke(any(), any(), any(), any()) }
        }

        "a step that had its answer when the memory ran out is told as one that had" {
            every { journal.finish(any(), any(), any(), any(), any()) } throws OutOfMemoryError("Java heap space")
            val step = Step("query", write = false) { StepAnswer.Done(null, null) }
            enter(step)
            verify(exactly = 1) { journal.outOfMemory(run, "a", step, 1, 1, 1, came = true) }
        }

        "an exception that a lack of memory caused is told as one, however deep the cause is" {
            val error = OutOfMemoryError("Java heap space")
            val driver = SQLException("Ran out of memory retrieving query results.", "53200", error)
            val deep = (1..200).fold<Int, Exception>(driver) { e, n -> IllegalStateException("$n", e) }
            for (e in listOf(driver, IllegalStateException("cannot be read", driver), deep)) {
                enter(Step("query", write = false) { throw e })
            }
            outcomes shouldContainExactly listOf("failed", "failed", "failed")
            verify(exactly = 0) { journal.broke(any(), any(), any(), any()) }
        }

        "an exception with another cause is not, and a ring of causes comes to an end" {
            val first = IllegalStateException("first")
            val second = IllegalStateException("second", first)
            first.initCause(second)
            for (e in listOf(SQLException("away", StackOverflowError()), second)) {
                shouldThrow<Exception> { enter(Step("query", write = false) { throw e }) } shouldBeSameInstanceAs e
            }
            verify(exactly = 2) { journal.broke(run, "a", any(), 1) }
            verify(exactly = 0) { journal.outOfMemory(any(), any(), any(), any(), any(), any(), any()) }
        }

        "a step that already has its end keeps it, with the branch that it took" {
            for (branch in listOf("else", "then")) {
                val output = JsonObject(mapOf(ValuePerformers.BRANCH to JsonPrimitive(branch)))
                every { journal.outOfMemory(any(), any(), any(), any(), any(), any(), any()) } returns
                    Entry.Answered("ok", output)
                enter(Step(WorkflowStep.BRANCHING.first(), write = false) { throw OutOfMemoryError("Java heap space") })
                branches.last() shouldBe branch
            }
            outcomes shouldContainExactly listOf("ok", "ok")
        }

        "a journal that has no memory for it either leaves the error to the engine" {
            val error = OutOfMemoryError("Java heap space")
            every { journal.outOfMemory(any(), any(), any(), any(), any(), any(), any()) } throws
                OutOfMemoryError("again")
            shouldThrow<OutOfMemoryError> { enter(Step("query", write = false) { throw error }) } shouldBeSameInstanceAs
                error
            outcomes shouldBe emptyList()

            // The virtual machine can throw the same one again.
            every { journal.outOfMemory(any(), any(), any(), any(), any(), any(), any()) } throws error
            shouldThrow<OutOfMemoryError> { enter(Step("query", write = false) { throw error }) } shouldBeSameInstanceAs
                error
        }

        "any other error goes to the engine and is not told, and an exception is told, as before" {
            shouldThrow<StackOverflowError> { enter(Step("query", write = false) { throw StackOverflowError() }) }
            verify(exactly = 0) { journal.broke(any(), any(), any(), any()) }
            shouldThrow<IllegalStateException> { enter(Step("query", write = false) { error("broken") }) }
            verify(exactly = 1) { journal.broke(run, "a", any(), 1) }
            verify(exactly = 0) { journal.outOfMemory(any(), any(), any(), any(), any(), any(), any()) }
            outcomes shouldBe emptyList()
        }

        fun row(
            attempt: Int,
            told: Map<Int, String?> = emptyMap(),
        ) = Row("call", null, "started", null, attempt, null, null, null, null, KnownSends(told))

        val failed = StepAnswer.Failed(FailureTexts.OUT_OF_MEMORY, FailureCode.OWN)

        "what writes nothing has failed" {
            row(3).outOfMemory(write = false, own = 3) shouldBe failed
        }

        "a write whose send may have run has failed and is not confirmed, whichever send it was" {
            // The first send that may have run says why: a process that ended with it, or an answer that did not come.
            for ((told, why) in listOf(
                mapOf(2 to "no_answer") to "restart",
                mapOf(1 to "no_answer", 2 to null) to "no_answer",
                mapOf(1 to null, 2 to "no_answer") to "no_answer",
                // This entry says what became of its own sends, so one that nobody spoke of is not its own.
                mapOf(1 to null) to "restart",
            )) {
                row(2, told).outOfMemory(write = true, own = 2) shouldBe
                    StepAnswer.Wrote("done_not_confirmed", Journal.why(why), failure = failed, own = 2)
            }
        }

        "a write that never left has failed, and there is no effect" {
            row(0).outOfMemory(write = true, own = 0) shouldBe StepAnswer.NotSent(failed.message, failed.code, own = 0)
            row(2, mapOf(1 to null, 2 to null)).outOfMemory(write = true, own = 2) shouldBe
                StepAnswer.NotSent(failed.message, failed.code, own = 2)
        }
    })
