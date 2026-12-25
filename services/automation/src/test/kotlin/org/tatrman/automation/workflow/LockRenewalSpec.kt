// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.cibseven.bpm.engine.OptimisticLockingException
import org.tatrman.automation.Logged
import java.sql.Connection
import java.sql.PreparedStatement
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/** The renewal of the locks of the steps in flight, on a database that only counts. */
class LockRenewalSpec :
    StringSpec({
        val renewals = AtomicInteger()
        var ours = 1

        fun internals(block: (EngineInternals) -> Unit) {
            val statement = mockk<PreparedStatement>(relaxed = true)
            every { statement.executeUpdate() } answers {
                renewals.incrementAndGet()
                ours
            }
            val connection = mockk<Connection>(relaxed = true) { every { prepareStatement(any()) } returns statement }
            val locks = mockk<DataSource> { every { this@mockk.connection } returns connection }
            EngineInternals(locks, "replica-0", Duration.ofSeconds(30), Duration.ofMillis(20)).use {
                it.start()
                block(it)
            }
        }

        "a step entered again by the same replica leaves the first call's lock renewed" {
            ours = 1
            internals {
                it.hold("job") {
                    it.hold("job") {}
                    val before = renewals.get()
                    Thread.sleep(300)
                    renewals.get() shouldBeGreaterThan before + 3
                }
                Thread.sleep(50)
                val after = renewals.get()
                Thread.sleep(200)
                renewals.get() shouldBe after
            }
        }

        "a step whose job was taken before the stop and that has not begun does not begin after it" {
            ours = 1
            internals {
                it.handBack()
                var begun = false
                shouldThrow<OptimisticLockingException> { it.hold("job") { begun = true } }
                begun shouldBe false
            }
        }

        "a lock that is no longer ours is reported once, and again when it was ours in between" {
            val lines =
                Logged().use { logged ->
                    ours = 1
                    internals {
                        it.hold("job") {
                            for (state in listOf(0, 1, 0)) {
                                ours = state
                                Thread.sleep(200)
                            }
                        }
                    }
                    logged.of(EngineInternals::class.java)
                }
            lines.count { "no longer ours" in it } shouldBe 2
        }
    })
