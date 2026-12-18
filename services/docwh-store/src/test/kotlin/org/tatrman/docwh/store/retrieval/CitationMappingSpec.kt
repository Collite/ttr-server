// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.retrieval

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.store.http.CitationDto
import org.tatrman.docwh.store.http.toDto

class CitationMappingSpec :
    StringSpec({
        val citation =
            Citation(
                sourceId = 3,
                unitId = 11,
                pageId = null,
                title = "Kaufland",
                locator = "¶12",
                sourceRef = "docwh://nb1/3/11",
            )

        "the citation response preserves the source reference and display fields" {
            val dto = citation.toDto()
            dto.sourceRef shouldBe "docwh://nb1/3/11"
            dto.title shouldBe "Kaufland"
            dto.locator shouldBe "¶12"
        }

        "a chunk response retains both unit identifiers and has no page identifier" {
            val dto = citation.toDto()
            dto.sourceId shouldBe 3L
            dto.unitId shouldBe 11L
            dto.partId shouldBe 11L
            dto.pageId shouldBe null
        }

        "an optional page identifier survives citation response mapping" {
            val dto = citation.copy(pageId = 42).toDto()
            dto.pageId shouldBe 42L
            dto.unitId shouldBe 11L
            dto.partId shouldBe 11L
        }

        "a page factory citation preserves its reference and zero unit aliases in the response" {
            val expected =
                CitationDto(
                    sourceId = 0,
                    partId = 0,
                    pageId = 42,
                    title = "Příručka",
                    locator = "page",
                    sourceRef = "docwh://nb1/page/42",
                    unitId = 0,
                )

            Citations.citationForPage(42, "Příručka", "nb1").toDto() shouldBe expected
        }
    })
