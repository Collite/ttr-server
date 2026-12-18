// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import org.tatrman.docwh.store.adapters.vector.NodeVectorRecord
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.store.adapters.vector.InMemoryVectorAdapter
import org.tatrman.docwh.store.corpus.RunState

/**
 * The vector port contract on the in-memory adapter: idempotent
 * upsert keyed by `(node, model, version, run)` (V9), cosine KNN order, mart-scope filter.
 * Real pgvector recall is the integration suite.
 */
class VectorAdapterSpec :
    StringSpec({
        fun vec(
            partId: Long,
            sourceId: Long,
            v: FloatArray,
            version: String = "1",
        ) = NodeVectorRecord(
            nodeKind = NodeVectorRecord.CHUNK,
            nodeId = 1000 + partId,
            vector = v,
            modelId = "bge-m3",
            modelVersion = version,
            runId = "r1",
            unitId = partId,
            sourceId = sourceId,
        )

        "upsert is idempotent by (node, model, version)" {
            val a = InMemoryVectorAdapter()
            a.upsert(listOf(vec(1, 10, floatArrayOf(1f, 0f, 0f))))
            a.upsert(listOf(vec(1, 10, floatArrayOf(0f, 1f, 0f)))) // overwrites same key
            val hits = a.knn(floatArrayOf(0f, 1f, 0f), "bge-m3", "1", 10, CHUNKS, null, null)
            hits.size shouldBe 1
            hits.first().unitId shouldBe 1L
        }

        "a new model version coexists with the old vector, and KNN keeps to the query's own" {
            val a = InMemoryVectorAdapter()
            a.upsert(listOf(vec(1, 10, floatArrayOf(1f, 0f, 0f), version = "1")))
            a.upsert(listOf(vec(1, 10, floatArrayOf(0f, 1f, 0f), version = "2")))
            a.knn(floatArrayOf(1f, 0f, 0f), "bge-m3", "1", 10, CHUNKS, null, null).single().score shouldBe 1.0
            a.knn(floatArrayOf(1f, 0f, 0f), "bge-m3", "2", 10, CHUNKS, null, null).single().score shouldBe 0.0
        }

        "KNN never recalls another model's vectors (two spaces never mix)" {
            val a = InMemoryVectorAdapter()
            a.upsert(listOf(vec(1, 10, floatArrayOf(1f, 0f, 0f))))
            a.knn(floatArrayOf(1f, 0f, 0f), "text-embedding-3-small", "1", 10, CHUNKS, null, null).size shouldBe 0
        }

        "KNN ranks by cosine similarity, closest first" {
            val a = InMemoryVectorAdapter()
            a.upsert(
                listOf(
                    vec(1, 10, floatArrayOf(1f, 0f, 0f)),
                    vec(2, 20, floatArrayOf(0f, 1f, 0f)),
                    vec(3, 30, floatArrayOf(0.9f, 0.1f, 0f)),
                ),
            )
            val hits = a.knn(floatArrayOf(1f, 0f, 0f), "bge-m3", "1", 2, CHUNKS, null, null)
            hits.map { it.unitId } shouldContainExactly listOf(1L, 3L)
        }

        "KNN filters to the mart's member sources" {
            val a = InMemoryVectorAdapter()
            a.upsert(
                listOf(
                    vec(1, 10, floatArrayOf(1f, 0f, 0f)),
                    vec(2, 20, floatArrayOf(1f, 0f, 0f)),
                ),
            )
            a
                .knn(
                    floatArrayOf(1f, 0f, 0f),
                    "bge-m3",
                    "1",
                    10,
                    CHUNKS,
                    setOf(20L),
                    null,
                ).map { it.sourceId } shouldContainExactly
                listOf(20L)
        }

        "a candidate run's vector of a live node sits beside it; the live one is read until promotion" {
            val runs = mutableMapOf("live" to RunState.ACTIVE, "next" to RunState.CANDIDATE)
            val port =
                io.mockk.mockk<org.tatrman.docwh.store.adapters.annotation.AnnotationPort>(relaxed = true) {
                    io.mockk.every { runState(any()) } answers { runs[firstArg<String>()] }
                }
            val a = InMemoryVectorAdapter(port)
            val page = { run: String, v: FloatArray ->
                NodeVectorRecord(NodeVectorRecord.PAGE, 7, v, "bge-m3", "1", run, pageId = 7)
            }
            a.upsert(listOf(page("live", floatArrayOf(1f, 0f, 0f))))
            a.upsert(listOf(page("next", floatArrayOf(0f, 1f, 0f))))
            val pages = setOf(NodeVectorRecord.PAGE)
            a.knn(floatArrayOf(1f, 0f, 0f), "bge-m3", "1", 10, pages, null, null).single().score shouldBe 1.0
            a.vectorsOf(NodeVectorRecord.PAGE, listOf(7), "bge-m3", "1").getValue(7)[0] shouldBe 1f
            a.vectorsOf(NodeVectorRecord.PAGE, listOf(7), "bge-m3", "1", "next").getValue(7)[1] shouldBe 1f
            a.embedded(NodeVectorRecord.PAGE, listOf(7)) shouldBe setOf(7L)
            // the promotion: the candidate ACTIVE, the live run SUPERSEDED
            runs["live"] = RunState.SUPERSEDED
            runs["next"] = RunState.ACTIVE
            a.knn(floatArrayOf(1f, 0f, 0f), "bge-m3", "1", 10, pages, null, null).single().score shouldBe 0.0
            a.vectorsOf(NodeVectorRecord.PAGE, listOf(7), "bge-m3", "1").getValue(7)[1] shouldBe 1f
            // a candidate's vector alone does not count as embedded (the page backfill still embeds the live node)
            runs["next"] = RunState.CANDIDATE
            a.embedded(NodeVectorRecord.PAGE, listOf(7)).shouldBeEmpty()
        }
    })

private val CHUNKS = setOf(NodeVectorRecord.CHUNK)
