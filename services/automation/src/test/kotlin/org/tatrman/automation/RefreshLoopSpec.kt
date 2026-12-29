// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException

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
        }
    })
