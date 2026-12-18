// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.retrieval

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.relational.NewPage
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.vector.NodeVectorRecord
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.embeddings.EmbedResult
import org.tatrman.docwh.store.embeddings.EmbeddingsPort
import org.tatrman.docwh.store.insertSections
import org.tatrman.docwh.store.service.AnnotationInput
import org.tatrman.dx.protocol.RunVisibility

/**
 * Vector recall over `node_kind ∈ {chunk, page}`: a vector answers while its run is ACTIVE and,
 * for a chunk, while its `Chunk` is unsuperseded and of an ACTIVE run of an asked family; chunks keep to the mart's
 * sources and pages to its pages. The memory adapter reads run visibility as the postgres adapter joins it.
 */
class VectorRecallV2Spec :
    FunSpec({
        val q = floatArrayOf(1f, 0f)
        val embeddings =
            object : EmbeddingsPort {
                override suspend fun embed(texts: List<String>) = EmbedResult(texts.map { q }, "m", "1", 2)
            }

        class Fx {
            val c = TestCorpus()
            val src = c.relational.insertSource(NewSource(title = "S"))
            val other = c.relational.insertSource(NewSource(title = "T"))
            val unit = c.relational.insertSections(src.id, "Alpha beta.").single()
            val otherUnit = c.relational.insertSections(other.id, "Gamma.").single()
            val page =
                c.relational
                    .insertPages(
                        listOf(NewPage(kind = "SUMMARY", title = "P", contentMd = "p")),
                    ).single()

            fun chunk(
                run: String,
                visibility: RunVisibility,
                producer: String = "chunk-recursive",
                unitId: Long = unit.id,
            ): Long =
                c.annotationLoad
                    .load(
                        run,
                        visibility,
                        listOf(
                            AnnotationInput(
                                NewAnnotation(
                                    unitId,
                                    listOf(SpanRecord(unitId, 0, 5)),
                                    "Chunk",
                                    """{"ordinal":0,"strategy":"s"}""",
                                    producer,
                                ),
                            ),
                        ),
                    ).ids
                    .single()

            fun vec(
                kind: String,
                id: Long,
                run: String,
                sourceId: Long? = src.id,
            ) = c.vector.upsert(
                listOf(
                    NodeVectorRecord(
                        kind,
                        id,
                        q,
                        "m",
                        "1",
                        run,
                        unitId = if (kind == NodeVectorRecord.CHUNK) c.annotations.get(id)?.unitId else null,
                        sourceId = if (kind == NodeVectorRecord.CHUNK) sourceId else null,
                        pageId = if (kind == NodeVectorRecord.PAGE) id else null,
                    ),
                ),
            )

            fun recall(
                kinds: Set<String> = NodeVectorRecord.KINDS,
                sources: Set<Long>? = null,
                pages: Set<Long>? = null,
                producers: Set<String>? = null,
            ) = runBlocking {
                VectorRecall(
                    c.vector,
                    embeddings,
                    c.tx,
                ).recall("x", 10, kinds, sources, pages, producers)
            }.hits
                .map { it.nodeKind to it.nodeId }
        }

        test("chunks and pages answer by kind; the result names the model that embedded the query") {
            val f = Fx()
            val active = f.chunk("chunks/a", RunVisibility.ACTIVE)
            f.c.annotationLoad.load("embed/pages", RunVisibility.ACTIVE, emptyList())
            f.vec(NodeVectorRecord.CHUNK, active, "chunks/a")
            f.vec(NodeVectorRecord.PAGE, f.page.id, "embed/pages")

            f.recall().toSet() shouldBe setOf("chunk" to active, "page" to f.page.id)
            f.recall(setOf(NodeVectorRecord.PAGE)) shouldContainExactly listOf("page" to f.page.id)
            f.recall(setOf(NodeVectorRecord.CHUNK)) shouldContainExactly listOf("chunk" to active)
            runBlocking {
                VectorRecall(
                    f.c.vector,
                    embeddings,
                    f.c.tx,
                ).recall("x", 3, NodeVectorRecord.KINDS, null, null, null)
            }.let {
                it.modelId shouldBe "m"
                it.modelVersion shouldBe "1"
            }
        }

        test(
            "a CANDIDATE chunk run's vectors, a CANDIDATE embed run's vectors and a superseded chunk's are invisible",
        ) {
            val f = Fx()
            val old = f.chunk("chunks/old", RunVisibility.ACTIVE)
            val candidate = f.chunk("chunks/new", RunVisibility.CANDIDATE)
            f.vec(NodeVectorRecord.CHUNK, old, "chunks/old")
            f.vec(NodeVectorRecord.CHUNK, candidate, "chunks/new")
            f.recall() shouldContainExactly listOf("chunk" to old)

            // an ACTIVE chunk re-embedded by a candidate embed run: its live vector stays read beside the candidate's
            // (the candidate's used to take the row over and leave the chunk dark), and after
            // the promotion the node is still one hit
            f.c.annotationLoad.load("embed/next", RunVisibility.CANDIDATE, emptyList())
            f.vec(NodeVectorRecord.CHUNK, old, "embed/next")
            f.recall() shouldContainExactly listOf("chunk" to old)
            f.c.annotationLoad.supersede(null, "embed/next")
            f.recall() shouldContainExactly listOf("chunk" to old)

            // a candidate chunk embedded under an ACTIVE embed run: the chunk's own run keeps it out
            f.vec(NodeVectorRecord.CHUNK, candidate, "embed/next")
            f.recall() shouldContainExactly listOf("chunk" to old)

            // the re-chunk promoted: the old chunk is superseded, the new one answers once embedded under an active run
            f.c.annotationLoad.supersede("chunks/old", "chunks/new")
            f.recall() shouldContainExactly listOf("chunk" to candidate)
        }

        test(
            "the vectors the embed family writes through /load/vectors (TestCorpus.embedChunks) answer under its run",
        ) {
            val f = Fx()
            val live = f.chunk("chunks/a", RunVisibility.ACTIVE)
            f.chunk("chunks/s", RunVisibility.ACTIVE, producer = "chunk-sentence") // a family no embed step embeds
            runBlocking { f.c.embedChunks(embeddings, "embed/a") } shouldBe 1
            f.c.vector
                .embedded(NodeVectorRecord.CHUNK, listOf(live))
                .single() shouldBe live
            f.recall(setOf(NodeVectorRecord.CHUNK)) shouldContainExactly listOf("chunk" to live)
        }

        test("chunks keep to the mart's sources and the asked families; pages to the mart's pages") {
            val f = Fx()
            val mine = f.chunk("chunks/a", RunVisibility.ACTIVE)
            val theirs = f.chunk("chunks/b", RunVisibility.ACTIVE, unitId = f.otherUnit.id)
            val sentence = f.chunk("chunks/s", RunVisibility.ACTIVE, producer = "chunk-sentence")
            f.c.annotationLoad.load("embed/pages", RunVisibility.ACTIVE, emptyList())
            f.vec(NodeVectorRecord.CHUNK, mine, "chunks/a")
            f.vec(NodeVectorRecord.CHUNK, theirs, "chunks/b", sourceId = f.other.id)
            f.vec(NodeVectorRecord.CHUNK, sentence, "chunks/s")
            f.vec(NodeVectorRecord.PAGE, f.page.id, "embed/pages")

            f.recall(
                sources = setOf(f.src.id),
                pages = emptySet(),
                producers = setOf("chunk-recursive"),
            ) shouldContainExactly
                listOf("chunk" to mine)
            f.recall(sources = emptySet(), pages = setOf(f.page.id)) shouldContainExactly listOf("page" to f.page.id)
            f.recall(sources = setOf(f.src.id), pages = setOf(f.page.id + 1)).map { it.second }.toSet() shouldBe
                setOf(mine, sentence)
        }
    })
