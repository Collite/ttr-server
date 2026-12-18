// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.retrieval

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.store.corpus.SpanRecord

class CitationFactoriesSpec :
    StringSpec({
        "the chunk citation uses the span unit and code-point offsets in its source reference" {
            val chunk =
                ResolvedChunk(
                    chunkId = 27,
                    unitId = 11,
                    sourceId = 3,
                    span = SpanRecord(unitId = 19, start = 2, end = 7),
                    text = "📄 text",
                    producer = "fixture",
                )

            val expected =
                Citation(
                    sourceId = 3,
                    unitId = 11,
                    pageId = null,
                    title = "Příručka",
                    locator = "¶12",
                    sourceRef = "docwh://nb1/3/19#c2-7",
                )

            val citation = Citations.citationFor(chunk, "Příručka", unitIdx = 12, notebookId = "nb1")
            citation shouldBe expected
            citation.partId shouldBe 11L
        }

        "the page citation uses the page identifier instead of a source or unit identifier" {
            val expected =
                Citation(
                    sourceId = 0,
                    unitId = 0,
                    pageId = 42,
                    title = "Příručka",
                    locator = "page",
                    sourceRef = "docwh://nb1/page/42",
                )

            val citation = Citations.citationForPage(42, "Příručka", "nb1")
            citation shouldBe expected
            citation.partId shouldBe 0L
        }

        "Store citation factories return the retrieval citation type" {
            val resultTypes =
                Citations::class.java.declaredMethods
                    .map { it.returnType }
                    .toSet()
            resultTypes shouldBe setOf(Citation::class.java)
        }
    })
