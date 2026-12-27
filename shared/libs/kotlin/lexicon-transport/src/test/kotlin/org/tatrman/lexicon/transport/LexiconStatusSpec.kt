// SPDX-License-Identifier: Apache-2.0
package org.tatrman.lexicon.transport

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.time.Instant

class LexiconStatusSpec :
    StringSpec({
        var now = Instant.parse("2026-12-27T10:00:00Z")

        fun tick(): Instant = now.plusSeconds(60).also { now = it }

        "nothing configured" {
            LexiconStatus().state shouldBe "not_configured"
        }

        "a primary that fails keeps the time it began, and takes the further archives with it until it loads" {
            val board = LexiconStatusBoard(listOf("a", "b")) { now }
            board.status.state shouldBe "not_loaded"
            val began = tick()
            board.primaryFailed("a", "absent")
            tick()
            board.primaryFailed("a", "unreadable")
            board.status.failing shouldBe listOf(LexiconStatus.Problem("a", "unreadable", began))
            board.status.skipped.map { it.archive } shouldBe listOf("b")
            board.status.loaded shouldBe false

            val loaded = tick()
            board.read(listOf("a", "b"), emptyList(), emptyList())
            board.status shouldBe LexiconStatus(listOf("a", "b"), loaded, listOf("a", "b"))
            board.status.state shouldBe "loaded"
        }

        "a later failure keeps what is served; a problem that ends and comes back begins again" {
            val board = LexiconStatusBoard(listOf("a", "b")) { now }
            val loaded = tick()
            board.read(listOf("a"), listOf("b" to "absent"), emptyList())
            board.status.state shouldBe "partial"
            val failed = tick()
            board.primaryFailed("a", "absent")
            board.status.loadedAt shouldBe loaded
            board.status.served shouldBe listOf("a")
            board.status.failing
                .single()
                .since shouldBe failed
            tick()
            board.read(listOf("a", "b"), emptyList(), emptyList())
            val again = tick()
            board.read(listOf("a", "b"), emptyList(), listOf("b" to "unreadable"))
            board.status.state shouldBe "loaded"
            board.status.loadedAt shouldBe loaded // the first load, not the last read
            board.status.failing
                .single()
                .since shouldBe again
        }
    })
