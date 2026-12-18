// SPDX-License-Identifier: Apache-2.0
package shared.ktor.mcp

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.utils.io.ConnectionClosedException
import java.io.IOException
import java.util.concurrent.CancellationException

/** The filter must hold for the cancellation however many copies coroutine stack-trace recovery has wrapped it in. */
class PeerDisconnectCancellationSpec :
    StringSpec({
        val closed = ConnectionClosedException("Connection was closed")

        "a cancellation caused directly by the disconnect is a peer disconnect" {
            CancellationException("Call context was cancelled")
                .apply { initCause(closed) }
                .isPeerDisconnectCancellation() shouldBe true
        }

        "a recovered copy of that cancellation is still a peer disconnect" {
            val original = CancellationException("Call context was cancelled").apply { initCause(closed) }
            val recovered = CancellationException("Call context was cancelled").apply { initCause(original) }
            recovered.isPeerDisconnectCancellation() shouldBe true
        }

        "a cancellation without the disconnect underneath is not" {
            CancellationException("stopped").isPeerDisconnectCancellation() shouldBe false
            CancellationException("stopped")
                .apply { initCause(IOException("x")) }
                .isPeerDisconnectCancellation() shouldBe false
        }

        "a non-cancellation caused by the disconnect is not" {
            IllegalStateException("boom", closed).isPeerDisconnectCancellation() shouldBe false
        }

        "a cyclic cause chain terminates" {
            val a = CancellationException("a")
            val b = RuntimeException("b", a)
            a.initCause(b)
            a.isPeerDisconnectCancellation() shouldBe false
        }
    })
