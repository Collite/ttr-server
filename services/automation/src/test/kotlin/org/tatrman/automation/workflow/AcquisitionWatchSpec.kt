// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.cibseven.bpm.engine.impl.ProcessEngineImpl
import org.tatrman.automation.Logged
import java.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Whether the engine still takes up jobs, asked of the executor that has the thread for it. */
class AcquisitionWatchSpec :
    StringSpec({
        val ended =
            "the workflow engine takes up no job any more: its thread for it has ended; " +
                "the service has to be started again"

        /** An engine whose jobs cannot be asked for: the thread ends with [error]. */
        fun broken(error: Throwable) =
            mockk<ProcessEngineImpl> {
                every { name } returns "automation"
                every { processEngineConfiguration } returns
                    mockk {
                        every { isJobExecutorActivate } returns false
                        every { commandExecutorTxRequired } throws error
                    }
            }

        "before the start, while it takes up jobs and after the stop there is nothing to report" {
            Logged().use { logged ->
                val executor = DrainingJobExecutor()
                executor.acquires() shouldBe true
                executor.start()
                executor.acquires() shouldBe true
                executor.stopAcquiring()
                executor.acquires() shouldBe true
                executor.awaitSteps(Duration.ofSeconds(5)) shouldBe true
                executor.acquires() shouldBe true
                logged.of(DrainingJobExecutor::class.java).shouldBeEmpty()
            }
        }

        for (error in listOf(OutOfMemoryError("Java heap space"), StackOverflowError())) {
            "a thread that ended with ${error.javaClass.simpleName} is reported, in the log once, until the stop" {
                Logged().use { logged ->
                    val executor = DrainingJobExecutor()
                    executor.registerProcessEngine(broken(error))
                    executor.start()
                    eventually(5.seconds) { executor.acquires() shouldBe false }
                    executor.acquires() shouldBe false
                    logged.of(DrainingJobExecutor::class.java) shouldContainExactly listOf(ended)
                    executor.stopAcquiring()
                    executor.acquires() shouldBe true
                }
            }
        }

        "an exception does not end it" {
            val executor = DrainingJobExecutor()
            executor.registerProcessEngine(broken(IllegalStateException("the database is away")))
            executor.start()
            Thread.sleep(500)
            executor.acquires() shouldBe true
            executor.stopAcquiring()
        }
    })
