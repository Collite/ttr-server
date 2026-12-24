// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.*
import kotlinx.coroutines.*
import org.tatrman.automation.ledger.StagingRetention
import org.tatrman.automation.staging.StagingStore
import org.tatrman.automation.staging.StagingSweeper
import java.util.UUID

class StagingSweeperSpec :
    StringSpec({
        "fence commits before deletion and index release" {
            val id = UUID.randomUUID()
            val events = mutableListOf<String>()
            val ledger = mockk<StagingRetention>()
            val store = mockk<StagingStore>()
            every { ledger.candidates(any()) } returns listOf(id)
            every { ledger.fence(id) } answers {
                events.add("fence")
                true
            }
            every { ledger.sweep(id, any()) } answers {
                secondArg<(UUID) -> Unit>().invoke(id)
                events.add("index")
            }
            every { store.deleteRun(id) } answers {
                events.add("delete")
                Unit
            }
            StagingSweeper(ledger, store).sweep()
            events shouldBe listOf("fence", "delete", "index")
        }

        "failed cleanup leaves deletion retryable without blocking other candidates" {
            val failed = UUID.randomUUID()
            val good = UUID.randomUUID()
            val ledger = mockk<StagingRetention>()
            val store = mockk<StagingStore>()
            every { ledger.candidates(any()) } returns listOf(failed, good)
            every { ledger.fence(any()) } returns true
            var fail = true
            every { ledger.sweep(any(), any()) } answers {
                if (firstArg<UUID>() == failed && fail) error("the store is away")
            }
            val sweeper = StagingSweeper(ledger, store)
            sweeper.sweep()
            verify(exactly = 1) { ledger.sweep(failed, any()) }
            verify(exactly = 1) { ledger.sweep(good, any()) }
            fail = false
            sweeper.sweep()
            verify(exactly = 2) { ledger.sweep(failed, any()) }
        }

        "shutdown cancellation joins a fenced cleanup before stopping the pass" {
            val id = UUID.randomUUID()
            val later = UUID.randomUUID()
            val ledger = mockk<StagingRetention>()
            val store = mockk<StagingStore>()
            every { ledger.candidates(any()) } returns listOf(id, later)
            every { ledger.fence(any()) } returns true
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            every { ledger.sweep(any(), any()) } answers {
                entered.complete(Unit)
                runBlocking { finish.await() }
            }
            val task =
                launch {
                    StagingSweeper(ledger, store).sweep()
                }
            withTimeout(5000) { entered.await() }
            task.cancel()
            task.isCompleted shouldBe false
            finish.complete(Unit)
            withTimeout(5000) { task.join() }
            verify(exactly = 1) { ledger.sweep(id, any()) }
            verify(exactly = 0) { ledger.fence(later) }
        }

        "a candidate which no longer qualifies is not cleaned" {
            val id = UUID.randomUUID()
            val ledger = mockk<StagingRetention>()
            val store = mockk<StagingStore>()
            every { ledger.candidates(any()) } returns listOf(id)
            every { ledger.fence(id) } returns false
            StagingSweeper(ledger, store).sweep()
            verify(exactly = 0) { ledger.sweep(any(), any()) }
        }
    })
