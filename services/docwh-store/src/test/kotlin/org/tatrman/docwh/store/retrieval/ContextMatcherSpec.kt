// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.retrieval

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.store.corpus.StoredWordLemmaAlignment
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.corpus.UnitRecord
import org.tatrman.docwh.store.corpus.WordLemmaAlignment
import org.tatrman.docwh.store.corpus.WordLemmaSlot
import org.tatrman.docwh.store.corpus.contentHashOf

class ContextMatcherSpec :
    FunSpec({
        val unit = UnitRecord(11, 7, null, 0, UnitKind.SECTION, "😀 Psům Café", contentLemmas = "pes café")
        val aligned =
            unit.copy(
                storedWordLemmaAlignment =
                    StoredWordLemmaAlignment(
                        WordLemmaAlignment(
                            1,
                            unit.contentHash,
                            listOf(WordLemmaSlot(2, 6, "pes"), WordLemmaSlot(7, 11)),
                        ),
                        contentHashOf(unit.contentLemmas),
                    ),
            )

        test("uses exact NFC slots on both sides and returns the query spelling as entered") {
            val term = "Cafe\u0301"
            val query = "PSY $term"
            val queryAlignment =
                WordLemmaAlignment(
                    1,
                    contentHashOf("PSY Café"),
                    listOf(WordLemmaSlot(0, 3, "pes"), WordLemmaSlot(4, 8)),
                )
            ContextMatcher(query, queryAlignment).matches(aligned) shouldBe
                listOf(ContextMatch(11, 2, 6, "PSY"), ContextMatch(11, 7, 11, term))
            ContextMatcher(query, queryAlignment.copy(contentHash = unit.contentHash)).matches(aligned) shouldBe
                listOf(ContextMatch(11, 7, 11, term))
            ContextMatcher(
                query,
                queryAlignment.copy(slots = listOf(WordLemmaSlot(0, 3, "pes"))),
            ).matches(aligned) shouldBe
                listOf(ContextMatch(11, 7, 11, term))
        }

        test("prefers the literal query word to a lemma match for the same unit token") {
            val query = "PSY Psům"
            val queryAlignment =
                WordLemmaAlignment(
                    1,
                    contentHashOf(query),
                    listOf(WordLemmaSlot(0, 3, "pes"), WordLemmaSlot(4, 8, "pes")),
                )
            ContextMatcher(query, queryAlignment).matches(aligned) shouldBe listOf(ContextMatch(11, 2, 6, "Psům"))
        }

        test("retains the code points that contributed to a composed word after canonical reordering") {
            val cafe = unit.copy(contentText = "Café", contentHash = contentHashOf("Café"))
            ContextMatcher("CAFE\u0315\u0301", null).matches(cafe) shouldBe
                listOf(ContextMatch(11, 0, 4, "CAFE\u0301"))
        }
    })
