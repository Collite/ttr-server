// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.bench

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.store.corpus.WordLemmaAlignment
import org.tatrman.docwh.store.corpus.WordLemmaSlot
import org.tatrman.docwh.store.retrieval.ProfileOverrides
import org.tatrman.docwh.store.retrieval.RetrievedChunk
import org.tatrman.docwh.store.service.ContextQuery
import org.tatrman.docwh.store.service.ContextService
import org.tatrman.docwh.store.service.LegacyConceptWalk
import org.tatrman.docwh.store.service.LemmaInput
import java.util.Locale

class ContextReferenceSpec :
    FunSpec({
        test("the frozen hartland-mini queries keep their ranked IDs and scores with the external concept plane") {
            val (corpus, _) = HartlandMini.load("graph")
            val context = corpus.contextOf(HartlandMini.embeddings)
            val reference = LegacyConceptWalk(corpus)
            val rows =
                buildList {
                    for (floor in listOf(ContextService.DEFAULT_CONCEPT_FLOOR, 0.0)) {
                        for (profile in listOf(null, ProfileOverrides(parentReturn = true, k = 8))) {
                            for (q in HartlandMini.queries) {
                                val query = ContextQuery(q.mart, q.text, q.concepts, profile = profile)
                                val answer =
                                    context.getContext(
                                        query.copy(conceptSignal = reference.signal(query, floor)),
                                    )
                                val hits = answer.chunks.joinToString(" ", transform = ::rankedHit)
                                add("$floor ${profile?.k ?: "mart"} ${q.id} $hits".trimEnd())
                            }
                        }
                    }
                }
            rows.size shouldBe 48
            // Captured from the historical built-in walk before it was retired. Each row is
            // floor, profile, query ID and ranked unit/chunk/page IDs, lead and scores at 12 decimal places.
            val expected =
                checkNotNull(
                    javaClass.getResource("/fixtures/legacy-context-ranks.txt"),
                ).readText()
                    .lineSequence()
                    .filter {
                        it.isNotEmpty()
                    }.toList()
            rows shouldBe expected
        }

        test("the memory profile keeps the same GetContext answers when a unit gains a companion") {
            val (corpus, ids) = HartlandMini.load("graph")
            val unit = corpus.relational.getUnit(ids.entries.single { it.value == "g:review-002.cs:s1" }.key)!!
            val raw = LemmaInput(unit.id, "ventilátor Breeze .", "cs")
            corpus.ingestion.loadLemmas("word-lemmas/legacy", listOf(raw)) shouldBe (1 to 0)
            val context = corpus.contextOf(HartlandMini.embeddings, lemmatizer = { "ventilátor" })
            val reference = LegacyConceptWalk(corpus)
            val queries =
                HartlandMini.queries.map {
                    val query = ContextQuery(it.mart, it.text, it.concepts)
                    query.copy(conceptSignal = reference.signal(query, ContextService.DEFAULT_CONCEPT_FLOOR))
                }
            val before = queries.map { context.getContext(it) }
            before.any { result -> result.chunks.any { it.unitId == unit.id } } shouldBe true

            val text = unit.contentText
            val slots =
                Regex("[\\p{L}\\p{Nd}]+")
                    .findAll(text)
                    .map { word ->
                        WordLemmaSlot(
                            text.codePointCount(0, word.range.first),
                            text.codePointCount(0, word.range.last + 1),
                            "ventilátor".takeIf { word.value == "ventilátoru" },
                        )
                    }.toList()
            val alignment = WordLemmaAlignment(1, unit.contentHash, slots)
            corpus.ingestion.loadLemmas(
                "word-lemmas/aligned",
                listOf(raw.copy(wordLemmaAlignment = alignment)),
            ) shouldBe
                (1 to 0)
            val loaded = corpus.relational.getUnit(unit.id)!!
            loaded.contentLemmas shouldBe raw.contentLemmas
            loaded.wordLemmaAlignment shouldBe alignment
            queries.map { context.getContext(it) } shouldBe before
        }
    })

private fun rankedHit(hit: RetrievedChunk): String {
    val score = String.format(Locale.ROOT, "%.12f", hit.score)
    return "${hit.unitId}/${hit.chunkId}/${hit.pageId}/${hit.lead}/$score"
}
