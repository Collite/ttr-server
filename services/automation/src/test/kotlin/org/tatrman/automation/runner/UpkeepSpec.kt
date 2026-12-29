// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveAtLeastSize
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import org.tatrman.automation.Unreportable
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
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
    })
