// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import org.tatrman.docwh.store.adapters.annotation.AnnotationPort
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.adapters.vector.NodeVectorRecord
import org.tatrman.docwh.store.adapters.vector.VectorPort
import org.tatrman.docwh.store.corpus.PageRecord
import org.tatrman.docwh.store.corpus.RunState
import org.tatrman.docwh.store.embeddings.EmbedResult
import org.tatrman.docwh.store.embeddings.EmbeddingRequestFailed
import org.tatrman.docwh.store.embeddings.EmbeddingsPort
import org.tatrman.docwh.store.tx.Transactor

/** What a page backfill did: pages embedded, and pages the gateway refused on their own (a 4xx), left for later. */
data class PageBackfill(
    val embedded: Int,
    val skipped: Int,
)

/**
 * The legacy page embed (`/admin/backfillEmbeddings`): the compiled pages that have no vector yet, under the one ACTIVE
 * run [PAGE_RUN] — the pages no docwh-pipeline compile wrote. A page the pipeline wrote (recorded in `page_loads`) is
 * its `embed` step's alone, so it gets no second writer here: a backfill run while that step's vector
 * is CANDIDATE would add one that stays ACTIVE for good.
 *
 * The store embeds no chunks: from 0.11.11 docwh-pipeline's
 * `embed-chunks` family is the only writer of chunk vectors, through `POST /load/vectors`, under its own run,
 * promoted with the chunks it embeds. Before the pipeline took this over, this service embedded every ACTIVE chunk run's sources a second time
 * (`/admin/embedSource`, now 410 `embed/retired`). The chunks loaded before 0.11.11 (v1 `legacy-load`, V5 `migration`,
 * chunk runs outside the pipeline's catalogue) keep the vectors they have, and retrieval reads them while they match the
 * query's `(model, version)`; a model change leaves them dark until their documents are registered through the pipeline
 *.
 *
 * The embed call is OUTSIDE the transaction (no HTTP under a held tx); only the vector upsert is transactional. A failed
 * embed leaves the page without a vector for a later backfill — never a hard error.
 */
class PageEmbeddingService(
    private val relational: RelationalPort,
    private val annotations: AnnotationPort,
    private val vector: VectorPort,
    private val embeddings: EmbeddingsPort,
    private val transactor: Transactor,
) {
    private val log = LoggerFactory.getLogger(PageEmbeddingService::class.java)

    /**
     * Every legacy page up to this id has a vector, so a call resumes after it instead of scanning every
     * page id again. Page ids only grow and a page vector is never deleted, so the mark only moves forward; it stops
     * below the first page a call leaves without one (skipped, failed, or past its limit). Per pod: a restart scans once.
     */
    @Volatile
    private var settled: Long? = null

    /**
     * Embed up to [limit] compiled pages that have no vector yet (title + body), under the ACTIVE run [PAGE_RUN]. A page
     * embedded under any model counts: a model change is a deliberate re-embed, not this backfill's.
     *
     * A batch the gateway fails is retried one page at a time, so one page it refuses cannot hold back the pages after
     * it. A page refused on its own with a 4xx other than 429 is skipped for this call — a WARN with its
     * id, counted in [PageBackfill.skipped]; the next backfill asks again. A 429, a 5xx, a network error or a reply that
     * does not fit stops the call there, as a failed batch did before: an outage must not cost one call per page.
     */
    suspend fun backfillPages(limit: Int = DEFAULT_BACKFILL): PageBackfill {
        var embedded = 0
        var skipped = 0
        var after: Long? = settled
        var frontier: Long? = settled
        var gap = false
        try {
            while (embedded < limit) {
                val (ids, pages, have) =
                    transactor.inTransaction {
                        val ids = relational.legacyPageIdsAfter(after, PAGE_BATCH)
                        val have = vector.embedded(NodeVectorRecord.PAGE, ids)
                        Triple(ids, relational.pagesByIds(ids.filter { it !in have }), have)
                    }
                if (ids.isEmpty()) break
                after = ids.last()
                val todo = pages.take(limit - embedded)
                val done = HashSet<Long>()
                try {
                    if (todo.isNotEmpty()) {
                        try {
                            writePages(todo, embedPages(todo))
                            embedded += todo.size
                            todo.mapTo(done) { it.id }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            log.warn(
                                "a batch of {} pages failed to embed — retrying them one at a time: {}",
                                todo.size,
                                e.message,
                            )
                            for (page in todo) {
                                try {
                                    writePages(listOf(page), embedPages(listOf(page)))
                                    embedded++
                                    done += page.id
                                } catch (one: CancellationException) {
                                    throw one
                                } catch (one: EmbeddingRequestFailed) {
                                    if (!one.refusesTexts) return stopped(PageBackfill(embedded, skipped), one)
                                    log.warn(
                                        "page {} refused by the gateway (HTTP {}) — skipped this backfill",
                                        page.id,
                                        one.status,
                                    )
                                    skipped++
                                } catch (one: Exception) {
                                    return stopped(PageBackfill(embedded, skipped), one)
                                }
                            }
                        }
                    }
                } finally {
                    // the mark moves over this batch's leading pages that have a vector now, up to the first without
                    if (!gap) {
                        for (id in ids) {
                            if (id in have || id in done) frontier = id else gap = true
                            if (gap) break
                        }
                    }
                }
            }
            return PageBackfill(embedded, skipped)
        } finally {
            settled = frontier
        }
    }

    private fun stopped(
        done: PageBackfill,
        e: Exception,
    ): PageBackfill {
        log.warn("page embed failed — the remaining pages wait for the next backfill: {}", e.message)
        return done
    }

    private suspend fun embedPages(pages: List<PageRecord>): EmbedResult {
        val result = embeddings.embed(pages.map { "${it.title}\n\n${it.contentMd}" })
        require(result.vectors.size == pages.size) {
            "embeddings returned ${result.vectors.size} vectors for ${pages.size} pages"
        }
        return result
    }

    private fun writePages(
        pages: List<PageRecord>,
        result: EmbedResult,
    ) = transactor.inTransaction {
        annotations.load(PAGE_RUN, RunState.ACTIVE, emptyList())
        vector.upsert(
            pages.mapIndexed { i, p ->
                NodeVectorRecord(
                    nodeKind = NodeVectorRecord.PAGE,
                    nodeId = p.id,
                    vector = result.vectors[i],
                    modelId = result.modelId,
                    modelVersion = result.modelVersion,
                    runId = PAGE_RUN,
                    pageId = p.id,
                )
            },
        )
    }

    companion object {
        const val DEFAULT_BACKFILL = 100

        /** The run every legacy page vector is written under — ACTIVE, recorded on the first page embed. */
        const val PAGE_RUN = "legacy-embed-pages"
        private const val PAGE_BATCH = 64
    }
}
