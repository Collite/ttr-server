// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import org.tatrman.automation.EndOfMemory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import org.tatrman.automation.databaseError
import org.tatrman.automation.onePass
import org.tatrman.automation.pause
import org.tatrman.automation.rest
import java.time.Duration

/**
 * The service's periodic work, each [tasks] entry by its name: runs left open are marked abandoned, runs that wait
 * for a decision nobody can make fail, staged outputs are swept and old history is purged. A task that fails is reported and holds up no other; the next pass tries it again.
 * Every replica runs it: each task takes its rows under the run's lock.
 */
class Upkeep(
    private val every: Duration,
    private val tasks: Map<String, suspend () -> Unit>,
) {
    init {
        require(every > Duration.ZERO) { "the upkeep needs a positive interval" }
    }

    internal fun start(
        scope: CoroutineScope,
        wait: suspend (Long) -> Unit = ::rest,
    ): Job =
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                onePass { pass() }
                pause(every.toMillis(), wait)
            }
        }

    suspend fun pass() {
        for ((name, task) in tasks) {
            try {
                task()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                EndOfMemory.tell(e)
                // An Error too: it would end the upkeep until the next start. There may be no memory to report it, and what
                // the report ends with, which can be this same error, is let go.
                try {
                    log.warn("automation: upkeep failed: {}; the next pass tries again{}", name, e.databaseError(), e)
                } catch (_: Throwable) {
                    // Not runCatching: it needs memory itself, for its result.
                }
            }
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(Upkeep::class.java)
    }
}
