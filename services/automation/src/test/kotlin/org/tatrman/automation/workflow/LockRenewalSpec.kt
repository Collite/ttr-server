// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.turbo.TurboFilter
import ch.qos.logback.core.spi.FilterReply
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.cibseven.bpm.engine.OptimisticLockingException
import org.slf4j.LoggerFactory
import org.slf4j.Marker
import org.tatrman.automation.Logged
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

/** The renewal of the locks of the steps in flight, on a database that only counts. */
class LockRenewalSpec :
    StringSpec({
        val renewals = AtomicInteger()
        val statements = CopyOnWriteArrayList<String>()
        var ours = 1
        // What the next renewal throws, once.
        val broken = AtomicReference<Throwable?>()

        fun internals(block: (EngineInternals) -> Unit) {
            val statement = mockk<PreparedStatement>(relaxed = true)
            every { statement.executeUpdate() } answers {
                renewals.incrementAndGet()
                broken.getAndSet(null)?.let { throw it }
                ours
            }
            val connection =
                mockk<Connection>(relaxed = true) {
                    every { prepareStatement(any()) } answers
                        { statement.also { statements += firstArg<String>() } }
                }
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

        "a job that goes back is not freed while an earlier entry into its step still works under the lock" {
            ours = 1
            statements.clear()

            fun freed() = statements.count { "lock_owner_ = NULL" in it }
            internals {
                it.hold("job") {
                    it.hold("job") {}
                    it.waits("job", Duration.ofSeconds(5))
                    freed() shouldBe 0
                }
                it.waits("job", Duration.ofSeconds(5))
                freed() shouldBe 1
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

        for (error in listOf(SQLException("away"), OutOfMemoryError("Java heap space"), StackOverflowError())) {
            "a renewal that ends with ${error.javaClass.simpleName} is reported, and the next ones happen" {
                ours = 1
                val lines =
                    Logged().use { logged ->
                        internals {
                            it.hold("job") {
                                broken.set(error)
                                Thread.sleep(100)
                                broken.get() shouldBe null
                                val before = renewals.get()
                                Thread.sleep(300)
                                renewals.get() shouldBeGreaterThan before + 3
                            }
                        }
                        logged.of(EngineInternals::class.java)
                    }
                lines.count { "could not be renewed: ${error.javaClass.simpleName}" in it } shouldBe 1
            }
        }

        "a renewal that the database's error ends is reported with the database's code" {
            ours = 1
            val lines =
                Logged().use { logged ->
                    internals {
                        it.hold("job") {
                            broken.set(SQLException("away", "08006"))
                            Thread.sleep(100)
                        }
                    }
                    logged.of(EngineInternals::class.java)
                }
            lines shouldBe listOf("the lock of job job could not be renewed: SQLException sqlstate=08006")
        }

        "a job that cannot be freed or offered again is reported with the database's code" {
            val lines =
                Logged().use { logged ->
                    internals {
                        broken.set(SQLException("away", "08006"))
                        it.waits("job", Duration.ofSeconds(5))
                        broken.set(SQLException("away", "08006"))
                        it.wake("job") shouldBe Woken.UNKNOWN
                    }
                    logged.of(EngineInternals::class.java)
                }
            lines shouldBe
                listOf(
                    "the job job could not be freed: SQLException sqlstate=08006",
                    "the job job could not be offered again: SQLException sqlstate=08006",
                )
        }

        "a failed renewal whose report fails too, with the same error, does not end the next ones" {
            ours = 1
            val error = OutOfMemoryError("Java heap space")
            val reports = AtomicInteger()
            val silent =
                object : TurboFilter() {
                    override fun decide(
                        marker: Marker?,
                        logger: Logger,
                        level: Level,
                        format: String?,
                        params: Array<out Any?>?,
                        t: Throwable?,
                    ): FilterReply {
                        if (logger.name != EngineInternals::class.java.name) return FilterReply.NEUTRAL
                        reports.incrementAndGet()
                        throw error
                    }
                }
            val logs = LoggerFactory.getILoggerFactory() as LoggerContext
            logs.addTurboFilter(silent)
            try {
                internals {
                    it.hold("job") {
                        broken.set(error)
                        Thread.sleep(100)
                        reports.get() shouldBe 1
                        val before = renewals.get()
                        Thread.sleep(300)
                        renewals.get() shouldBeGreaterThan before + 3
                    }
                }
            } finally {
                logs.turboFilterList.remove(silent)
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
