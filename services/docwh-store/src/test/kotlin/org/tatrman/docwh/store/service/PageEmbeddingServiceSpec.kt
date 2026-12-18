// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.tatrman.docwh.store.corpus.RunState
import org.tatrman.docwh.store.embeddings.EmbedResult
import org.tatrman.docwh.store.embeddings.EmbeddingRequestFailed
import org.tatrman.docwh.store.embeddings.EmbeddingsPort

/**
 * The legacy page embed of the non-atomic embedding edge (a page refused alone is
 * skipped). Chunk vectors are the pipeline's: the specs write them with [TestCorpus.embedChunks],
 * and `VectorRecallV2Spec` reads them back.
 */
class PageEmbeddingServiceSpec :
    StringSpec({
        // A fake embeddings egress: returns a fixed 3-dim vector per text, or throws.
        class FakeEmbeddings(
            val failing: Boolean = false,
        ) : EmbeddingsPort {
            override suspend fun embed(texts: List<String>): EmbedResult {
                if (failing) throw RuntimeException("llm-gateway down")
                return EmbedResult(texts.map { floatArrayOf(1f, 0f, 0f) }, "bge-m3", "1", 3)
            }
        }

        fun service(
            c: TestCorpus,
            embeddings: EmbeddingsPort = FakeEmbeddings(),
        ) = PageEmbeddingService(c.relational, c.annotations, c.vector, embeddings, c.tx)

        "backfillPages embeds each page without a vector once, under the active legacy page run" {
            val c = TestCorpus()
            c.notebook("nb1")
            val pages =
                c.pageLoad.loadPages(
                    "nb1",
                    listOf(
                        PageLoad(0, "SUMMARY", "A", "alpha", emptyList()),
                        PageLoad(1, "SUMMARY", "B", "beta", emptyList()),
                    ),
                    emptyList(),
                )
            runBlocking { service(c).backfillPages() } shouldBe PageBackfill(2, 0)
            runBlocking { service(c).backfillPages() } shouldBe PageBackfill(0, 0)
            c.annotations.runState(PageEmbeddingService.PAGE_RUN) shouldBe RunState.ACTIVE
            c.vector
                .knn(floatArrayOf(1f, 0f, 0f), "bge-m3", "1", 10, setOf("page"), null, null)
                .map { it.pageId }
                .toSet() shouldBe pages.toSet()
            // a failing gateway embeds nothing and is not an error
            c.pageLoad.loadPages("nb1", listOf(PageLoad(0, "SUMMARY", "C", "gamma", emptyList())), emptyList())
            runBlocking { service(c, FakeEmbeddings(failing = true)).backfillPages() } shouldBe PageBackfill(0, 0)
        }

        "a page the gateway refuses alone (a 4xx) is skipped; the pages after it are embedded in the same call" {
            val c = TestCorpus()
            c.notebook("nb1")
            val pages =
                c.pageLoad.loadPages(
                    "nb1",
                    listOf("alpha", "far too long", "gamma").mapIndexed { i, body ->
                        PageLoad(i, "SUMMARY", "P$i", body, emptyList())
                    },
                    emptyList(),
                )
            val calls = mutableListOf<Int>()
            val refusing =
                object : EmbeddingsPort {
                    override suspend fun embed(texts: List<String>): EmbedResult {
                        calls += texts.size
                        if (texts.any { "far too long" in it }) throw EmbeddingRequestFailed(400)
                        return EmbedResult(texts.map { floatArrayOf(1f, 0f, 0f) }, "bge-m3", "1", 3)
                    }
                }
            runBlocking { service(c, refusing).backfillPages() } shouldBe PageBackfill(embedded = 2, skipped = 1)
            calls shouldBe listOf(3, 1, 1, 1) // the batch, then each page alone
            c.vector
                .knn(floatArrayOf(1f, 0f, 0f), "bge-m3", "1", 10, setOf("page"), null, null)
                .map { it.pageId }
                .toSet() shouldBe setOf(pages[0], pages[2])
        }

        "a 429 on the one-page retry stops the backfill: nothing skipped, the pages wait" {
            val c = TestCorpus()
            c.notebook("nb1")
            c.pageLoad.loadPages(
                "nb1",
                listOf("alpha", "beta", "gamma").mapIndexed {
                    i,
                    body,
                    ->
                    PageLoad(i, "SUMMARY", "P$i", body, emptyList())
                },
                emptyList(),
            )
            var calls = 0
            val limited =
                object : EmbeddingsPort {
                    override suspend fun embed(texts: List<String>): EmbedResult {
                        calls++
                        throw EmbeddingRequestFailed(429)
                    }
                }
            runBlocking { service(c, limited).backfillPages() } shouldBe PageBackfill(embedded = 0, skipped = 0)
            calls shouldBe 2 // the batch and one retry, never one call per page
        }

        "a page the pipeline's compile wrote (a keyed load) is its embed step's, never the backfill's" {
            val c = TestCorpus()
            c.notebook("nb1")
            // docwh-pipeline keys every page load by its compile step; its embed step embeds the page, maybe as a
            // CANDIDATE first — a vector the backfill must not answer with an ACTIVE one of its own
            c.pageLoad.loadPages(
                "nb1",
                listOf(PageLoad(0, "SUMMARY", "Pipeline", "compiled", emptyList())),
                emptyList(),
                loadKey = "p-1.compile.doc",
            )
            c.pageLoad.loadPages("nb1", listOf(PageLoad(0, "SUMMARY", "Legacy", "v1", emptyList())), emptyList())
            val asked = mutableListOf<String>()
            val recording =
                object : EmbeddingsPort {
                    override suspend fun embed(texts: List<String>): EmbedResult {
                        asked += texts
                        return FakeEmbeddings().embed(texts)
                    }
                }
            runBlocking { service(c, recording).backfillPages() } shouldBe PageBackfill(1, 0)
            asked shouldBe listOf("Legacy\n\nv1")
        }

        "a call resumes after the pages that have a vector; a page left without one holds the mark" {
            val c = TestCorpus()
            c.notebook("nb1")
            val pages =
                c.pageLoad.loadPages(
                    "nb1",
                    listOf("alpha", "refused once", "gamma").mapIndexed { i, body ->
                        PageLoad(i, "SUMMARY", "P$i", body, emptyList())
                    },
                    emptyList(),
                )
            val after = mutableListOf<Long?>()
            val counting =
                object : RelationalPort by c.relational {
                    override fun legacyPageIdsAfter(
                        afterId: Long?,
                        limit: Int,
                    ): List<Long> = c.relational.legacyPageIdsAfter(afterId, limit).also { after += afterId }
                }
            var refuse = true
            val once =
                object : EmbeddingsPort {
                    override suspend fun embed(texts: List<String>): EmbedResult {
                        if (refuse && texts.any { "refused once" in it }) throw EmbeddingRequestFailed(400)
                        return FakeEmbeddings().embed(texts)
                    }
                }
            val service = PageEmbeddingService(counting, c.annotations, c.vector, once, c.tx)
            runBlocking { service.backfillPages() } shouldBe PageBackfill(embedded = 2, skipped = 1)
            refuse = false
            runBlocking { service.backfillPages() } shouldBe PageBackfill(embedded = 1, skipped = 0)
            runBlocking { service.backfillPages() } shouldBe PageBackfill(embedded = 0, skipped = 0)
            // call 1 scans from the start and leaves the mark at P0 (P1 was skipped); call 2 resumes after P0 and
            // settles every page; call 3 resumes after the last one and scans nothing
            after shouldBe listOf(null, pages[2], pages[0], pages[2], pages[2])
        }

        "a page left without a vector holds the mark across batches" {
            val c = TestCorpus()
            c.notebook("nb1")
            // 70 pages: more than one 64-page batch, fewer than the 100 a call embeds
            val pages =
                c.pageLoad.loadPages(
                    "nb1",
                    (0 until 70).map { i ->
                        val text = if (i == 1) "refused once" else "body $i"
                        PageLoad(i, "SUMMARY", "P$i", text, emptyList())
                    },
                    emptyList(),
                )
            val after = mutableListOf<Long?>()
            val counting =
                object : RelationalPort by c.relational {
                    override fun legacyPageIdsAfter(
                        afterId: Long?,
                        limit: Int,
                    ): List<Long> = c.relational.legacyPageIdsAfter(afterId, limit).also { after += afterId }
                }
            var refuse = true
            val once =
                object : EmbeddingsPort {
                    override suspend fun embed(texts: List<String>): EmbedResult {
                        if (refuse && texts.any { "refused once" in it }) throw EmbeddingRequestFailed(400)
                        return FakeEmbeddings().embed(texts)
                    }
                }
            val service = PageEmbeddingService(counting, c.annotations, c.vector, once, c.tx)
            runBlocking { service.backfillPages() } shouldBe PageBackfill(embedded = 69, skipped = 1)
            after shouldBe listOf(null, pages[63], pages[69])
            // the second batch's pages all got a vector, but P1 in the first did not: the mark stays at P0
            after.clear()
            refuse = false
            runBlocking { service.backfillPages() } shouldBe PageBackfill(embedded = 1, skipped = 0)
            after.first() shouldBe pages[0]
        }
    })
