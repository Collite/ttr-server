// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.compile

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.tatrman.docwh.store.v1.EdgeKind
import org.tatrman.docwh.store.v1.PageKind
import org.tatrman.docwh.pipeline.clients.LlmGatewayClient
import org.tatrman.docwh.pipeline.resolve.ResolveOutcome
import org.tatrman.docwh.pipeline.resolve.ResolvedPage

/**
 * The contradiction-flag pass. Pages asserting conflicting
 * facts about one entity produce a `CONTRADICTS` edge; a malformed/failed
 * detection yields none (parse-safe).
 */
class ContradictionDetectorSpec :
    StringSpec({
        fun page(
            localId: Int,
            content: String,
        ) = ResolvedPage(PageDraft(localId, PageKind.ENTITY, "Kaufland", content, listOf(1)), ResolveOutcome.NEW)

        fun client(reply: String) =
            object : LlmGatewayClient {
                override suspend fun complete(
                    systemPrompt: String,
                    userPrompt: String,
                ): String = reply
            }

        val pages = listOf(page(0, "Kaufland is German."), page(1, "Kaufland is French."))

        "conflicting pages produce a CONTRADICTS edge" {
            val detection = runBlocking { ContradictionDetector(client("""[{"from":0,"to":1}]""")).detect(pages) }
            detection.failed shouldBe false
            val edges = detection.edges
            edges.size shouldBe 1
            edges.first().kind shouldBe EdgeKind.CONTRADICTS
            edges.first().fromLocalId shouldBe 0
            edges.first().toLocalId shouldBe 1
        }

        "no contradictions → no edges, and the call did not fail" {
            runBlocking { ContradictionDetector(client("[]")).detect(pages) }.let {
                it.edges.size shouldBe 0
                it.called shouldBe true
                it.failed shouldBe false
            }
        }

        "a malformed detection response yields no edges (parse-safe), and says it failed" {
            runBlocking { ContradictionDetector(client("garbage")).detect(pages) }.let {
                it.edges.size shouldBe 0
                it.failed shouldBe true
            }
        }

        "an answer whose every pair is unknown or a self-pair is failed; one valid pair is ok" {
            runBlocking { ContradictionDetector(client("""[{"from":5,"to":7},{"from":1,"to":1}]""")).detect(pages) }
                .let {
                    it.edges.size shouldBe 0
                    it.failed shouldBe true
                }
            runBlocking { ContradictionDetector(client("""[{"from":0,"to":1},{"from":0,"to":9}]""")).detect(pages) }
                .let {
                    it.edges.map { e -> e.fromLocalId to e.toLocalId } shouldBe listOf(0 to 1)
                    it.failed shouldBe false
                }
        }

        "a call that throws yields no edges and says it failed; one page is not a call" {
            val down =
                object : LlmGatewayClient {
                    override suspend fun complete(
                        systemPrompt: String,
                        userPrompt: String,
                    ): String = error("Request timeout has expired")
                }
            runBlocking { ContradictionDetector(down).detect(pages) }.let {
                it.edges.size shouldBe 0
                it.called shouldBe true
                it.failed shouldBe true
            }
            runBlocking { ContradictionDetector(down).detect(pages.take(1)) }.let {
                it.called shouldBe false
                it.failed shouldBe false
            }
        }
    })
