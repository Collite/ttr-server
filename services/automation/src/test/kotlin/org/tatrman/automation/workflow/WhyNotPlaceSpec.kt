// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import java.sql.SQLException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** One "why not" is answered at a time, and nobody waits for it on a thread. */
class WhyNotPlaceSpec :
    StringSpec({
        "a second question is refused while the first is answered, and the place is free after any end" {
            val asked = CountDownLatch(1)
            val answer = CountDownLatch(1)
            val db =
                mockk<DataSource> {
                    every { connection } answers {
                        asked.countDown()
                        answer.await(20, TimeUnit.SECONDS)
                        throw SQLException("the ledger is away")
                    }
                }
            val why = WhyNot(db, { null }, mockk(), Duration.ofSeconds(20), mockk())

            fun ask() = why.of(UUID.randomUUID(), "verdict", "{}")
            val first = CompletableFuture.supplyAsync { shouldThrow<SQLException> { ask() } }
            asked.await(20, TimeUnit.SECONDS) shouldBe true
            shouldThrow<RequestRefused> { ask() }.code shouldBe RequestErrorCode.WHY_BUSY
            answer.countDown()
            first.get(20, TimeUnit.SECONDS)
            // Not refused any more.
            shouldThrow<SQLException> { ask() }
        }
    })
