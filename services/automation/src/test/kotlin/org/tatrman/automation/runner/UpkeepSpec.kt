// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveAtLeastSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import org.tatrman.automation.Loop
import org.tatrman.automation.Unreportable
import org.tatrman.automation.endsWithItsScope
import org.tatrman.automation.outlivesItsWait
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

class UpkeepSpec :
    StringSpec({
        "a task that fails holds up no other, and the next pass tries it again" {
            val done = CopyOnWriteArrayList<String>()
            val upkeep =
                Upkeep(
                    Duration.ofMillis(10),
                    linkedMapOf(
                        "first" to {
                            done += "first"
                            error("the database is away")
                        },
                        "second" to { done += "second" },
                    ),
                )
            upkeep.pass()
            done shouldBe listOf("first", "second")

            // An Error too: the loop would end with it, and nobody would be told.
            for (error in listOf(OutOfMemoryError("Java heap space"), StackOverflowError(), Unreportable())) {
                done.clear()
                Upkeep(
                    Duration.ofMillis(10),
                    linkedMapOf("first" to { throw error }, "second" to { done += "second" }),
                ).pass()
                done shouldBe listOf("second")
            }

            val job = upkeep.start(CoroutineScope(Dispatchers.Default))
            eventually(5.seconds) { done.filter { it == "first" } shouldHaveAtLeastSize 3 }
            job.cancelAndJoin()
            val ended = done.size
            kotlinx.coroutines.delay(100)
            done.size shouldBe ended
        }

        fun loop(every: Duration): Loop = { wait, pass -> Upkeep(every, mapOf("only" to { pass() })).start(this, wait) }

        "a wait that fails does not end the upkeep" { outlivesItsWait(loop(Duration.ofMillis(5))) }

        "the end of the service ends the upkeep at once" { endsWithItsScope(loop(Duration.ofHours(1))) }

        "a pass that cannot even begin does not end the upkeep" {
            val passes = AtomicInteger()
            val real = mapOf<String, suspend () -> Unit>("only" to { passes.incrementAndGet() })
            val tasks =
                object : Map<String, suspend () -> Unit> by real {
                    private var looked = false

                    override val entries: Set<Map.Entry<String, suspend () -> Unit>>
                        get() {
                            if (looked) return real.entries
                            looked = true
                            throw OutOfMemoryError("Java heap space")
                        }
                }
            val job = Upkeep(Duration.ofMillis(5), tasks).start(CoroutineScope(Dispatchers.Default))
            eventually(5.seconds) { passes.get() shouldBeGreaterThan 2 }
            job.cancelAndJoin()
        }
    })
