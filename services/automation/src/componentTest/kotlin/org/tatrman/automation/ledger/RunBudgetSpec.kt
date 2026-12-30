// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.MutableClock
import java.time.Duration
import java.time.Instant

class RunBudgetSpec :
    StringSpec({
        LedgerTestDb.ready()
        val t0 = Instant.parse("2026-10-23T12:00:00Z")
        val clock = MutableClock(t0)
        val budget = Duration.ofSeconds(10)
        val ledger = Ledger(budget, clock)
        beforeEach {
            LedgerTestDb.reset()
            clock.now = t0
        }

        "a claim returns exactly the persisted microsecond timestamp, independently of user asOf" {
            clock.now = t0.plusNanos(123456789)
            val claimed = ledger.claimRun(RunOpen("release_order", asOf = t0.minusSeconds(100000))) as Claim.Claimed
            claimed.startedAt shouldBe t0.plusNanos(123456000)
            transaction { Runs.selectAll().single()[Runs.startedAt].toInstant() } shouldBe claimed.startedAt
        }

        "lost-owner recovery waits for budget plus grace without reassigning execution" {
            val original = RunOpen("release_order", idempotencyKey = "lost-owner")
            val id = ledger.claimRun(original).runId
            clock.now = t0 + budget
            ledger.claimRun(original) shouldBe Claim.Running(id, RunStatus.OPEN, dryRun = false)
            ledger.abandonExpiredRuns() shouldBe emptyList()
            clock.now = t0 + budget + IdempotencyPolicy.GRACE + Duration.ofNanos(1000)
            val successor = ledger.claimRun(original) as Claim.Claimed
            successor.abandoned shouldBe id
            runStatus(id) shouldBe RunStatus.ABANDONED
        }
    })
