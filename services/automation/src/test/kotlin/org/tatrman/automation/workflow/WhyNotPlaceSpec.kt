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

/** One question over kept rows is answered at a time, "why not" or a golden case, and nobody waits for it on a thread. */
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
            val rows = KeptRows { error("nobody knows of many rows yet") }
            val why = WhyNot(db, { null }, mockk(), Duration.ofSeconds(20), mockk(), rows)
            val cases = RunCases(db, mockk(), 1_000, rows)

            fun ask() = why.of(UUID.randomUUID(), "verdict", "{}")
            val first = CompletableFuture.supplyAsync { shouldThrow<SQLException> { ask() } }
            asked.await(20, TimeUnit.SECONDS) shouldBe true
            shouldThrow<RequestRefused> { ask() }.code shouldBe RequestErrorCode.WHY_BUSY
            shouldThrow<RequestRefused> { cases.of(UUID.randomUUID()) }.code shouldBe RequestErrorCode.WHY_BUSY
            answer.countDown()
            first.get(20, TimeUnit.SECONDS)
            // Not refused any more.
            shouldThrow<SQLException> { ask() }
            shouldThrow<SQLException> { cases.of(UUID.randomUUID()) }
            shouldThrow<SQLException> { ask() }
        }

        "many rows take the place of a large evaluation too, and give both back after any end" {
            val asked = mutableListOf<String>()
            var free = true
            var given = 0
            val rows =
                KeptRows {
                    asked += it
                    if (free) AutoCloseable { given++ } else null
                }
            rows.alone { it.over(KeptRows.SMALL, "few") }
            asked shouldBe emptyList()
            rows.alone {
                it.over(KeptRows.SMALL + 1, "many")
                given shouldBe 0
                "answered"
            } shouldBe "answered"
            asked shouldBe listOf("many")
            given shouldBe 1
            shouldThrow<IllegalStateException> {
                rows.alone {
                    it.over(KeptRows.SMALL + 1, "broken")
                    error("the answer breaks")
                }
            }
            given shouldBe 2
            free = false
            shouldThrow<RequestRefused> { rows.alone { it.over(KeptRows.SMALL + 1, "refused") } }.code shouldBe
                RequestErrorCode.WHY_BUSY
            given shouldBe 2
            // The first place is free again after the refusal.
            rows.alone { "answered" } shouldBe "answered"
        }
    })
