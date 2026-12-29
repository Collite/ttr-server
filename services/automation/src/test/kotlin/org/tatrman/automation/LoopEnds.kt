// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.matchers.ints.shouldBeGreaterThan
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/** What a loop of the service's periodic work is started with: how it waits, and what a pass of it does. */
internal typealias Loop = CoroutineScope.(wait: suspend (Long) -> Unit, pass: () -> Unit) -> Job

/** The first wait ends with an error, as it does when there is no memory for it; the passes go on. */
internal suspend fun outlivesItsWait(loop: Loop) {
    val waits = AtomicInteger()
    val passes = AtomicInteger()
    val job =
        CoroutineScope(Dispatchers.Default).loop(
            { if (waits.incrementAndGet() == 1) throw OutOfMemoryError("Java heap space") else delay(5) },
            { passes.incrementAndGet() },
        )
    try {
        eventually(5.seconds) { passes.get() shouldBeGreaterThan 3 }
    } finally {
        job.cancelAndJoin()
    }
}

/** The stop of the service does not wait: a wait that is cancelled ends the loop, sooner than one that failed goes on. */
internal suspend fun endsWithItsScope(loop: Loop) {
    val waits = AtomicInteger()
    val job =
        CoroutineScope(Dispatchers.Default).loop(
            {
                waits.incrementAndGet()
                rest(it)
            },
            {},
        )
    eventually(5.seconds) { waits.get() shouldBeGreaterThan 0 }
    withTimeout(900) { job.cancelAndJoin() }
}
