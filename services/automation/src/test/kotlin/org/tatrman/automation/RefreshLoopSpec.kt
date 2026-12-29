// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode

/** One round of the poll of the bundle repository. */
class RefreshLoopSpec :
    StringSpec({
        "whatever a refresh ends with is reported, and the poll goes on" {
            for (thrown in listOf(
                IllegalStateException("away"),
                OutOfMemoryError("Java heap space"),
                StackOverflowError(),
            )) {
                Logged().use { logged ->
                    refreshQuietly { throw thrown }
                    logged.errors() shouldBe listOf("automation: refresh failed; the poll goes on")
                }
            }
        }

        "a refresh whose error cannot be reported ends the poll no more than another" {
            refreshQuietly { throw Unreportable() }
        }

        "the end of the service ends the poll" {
            shouldThrow<CancellationException> { refreshQuietly { throw CancellationException("stopped") } }
            endsWithItsScope { wait, pass -> launchPoll(3600, {}, { pass() }, wait) }
        }

        "a wait that fails does not end the poll" {
            outlivesItsWait { wait, pass -> launchPoll(1, {}, { pass() }, wait) }
        }

        "a refusal that cannot be reported does not end the poll, at the start or later" {
            val unreportable =
                object : AutomationException(ErrorCode.BUNDLE_UNKNOWN, "") {
                    override val message: String get() = throw OutOfMemoryError("Java heap space")
                }
            var refreshes = 0
            outlivesItsWait { wait, pass ->
                launchPoll(
                    1,
                    { throw unreportable },
                    {
                        pass()
                        if (++refreshes == 1) throw unreportable
                    },
                    wait,
                )
            }
        }
    })
