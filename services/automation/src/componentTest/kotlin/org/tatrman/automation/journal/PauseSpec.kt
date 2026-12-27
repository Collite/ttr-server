// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.journal

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.tatrman.automation.LedgerTestDb

/** The operator's switch in the ledger, beside the installation's own. */
class PauseSpec :
    StringSpec({
        fun pause(static: Boolean = false) = Pause(LedgerTestDb.ready().getDataSource(), static)
        beforeEach { LedgerTestDb.reset() }

        "no row means not paused; a change is seen by every reader at once" {
            val (a, b) = pause() to pause()
            b.state() shouldBe PauseState(paused = false, static = false)
            b.holds() shouldBe false
            val on = a.set(true, "stocktaking", "maya")
            listOf(on.paused, on.reason, on.by, on.static) shouldBe listOf(true, "stocktaking", "maya", false)
            on.since.shouldNotBeNull()
            b.state() shouldBe on
            b.holds() shouldBe true
            a.set(false, null, "jan") shouldBe PauseState(paused = false, static = false)
            b.holds() shouldBe false
        }

        "a pause that is on takes a new reason and keeps its beginning; the next one begins anew" {
            val pause = pause()
            val first = pause.set(true, "stocktaking", "maya")
            pause.set(true, null, "jan") shouldBe first.copy(reason = null, by = "jan")
            pause.set(false, null, "jan")
            pause.set(true, "again", "maya").since!! shouldBeGreaterThan first.since!!
        }

        "the row keeps who switched the pause off" {
            val pause = pause()
            pause.set(true, "stocktaking", "maya")
            pause.set(false, "done", "jan")
            LedgerTestDb.ready().getDataSource().readCommitted { c ->
                c.query(
                    "SELECT concat_ws(' ', name, value, reason, set_by) FROM automation.switches",
                ) { it.getString(1) }
            } shouldContainExactly listOf("paused f done jan")
        }

        "the installation's own switch holds alone, and the operator cannot end it" {
            val pause = pause(static = true)
            pause.holds() shouldBe true
            pause.state() shouldBe PauseState(paused = true, static = true)
            pause.set(true, "stocktaking", "maya").by shouldBe "maya"
            pause.set(false, null, "maya") shouldBe PauseState(paused = true, static = true)
        }
    })
