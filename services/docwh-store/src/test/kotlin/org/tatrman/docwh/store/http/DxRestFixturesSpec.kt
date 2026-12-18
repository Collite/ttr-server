// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.tatrman.docwh.store.adapters.relational.PageKey
import org.tatrman.docwh.store.adapters.relational.SourceKey
import org.tatrman.dx.protocol.CanonicalJson
import org.tatrman.dx.protocol.DxJson
import java.io.File

/**
 * The REST DTOs of the DX routes print the shared fixtures' JSON (`shared/proto/fixtures/dx/`, the JSON
 * DxFixturesSpec holds to the proto): each half decodes STRICTLY through the route's DTO and re-encodes with `DxJson`
 * to the same canonical bytes — so the routes speak the proto JSON (camelCase, int64 numbers, defaults absent).
 */
class DxRestFixturesSpec :
    FunSpec({
        val dir = File(requireNotNull(System.getProperty("dx.fixtures")))

        fun fixture(name: String): String {
            if (!name.startsWith("library/")) return File(dir, name).readText()
            val libraryRoot = System.getProperty("dx.library.fixtures")
            return if (libraryRoot == null) {
                checkNotNull(javaClass.getResource("/fixtures/$name")) { "Missing bundled fixture $name" }.readText()
            } else {
                File(libraryRoot, name.removePrefix("library/")).readText()
            }
        }

        fun <T> through(
            serializer: KSerializer<T>,
            half: JsonElement,
        ): JsonElement = DxJson.encodeToJsonElement(serializer, DxJson.decodeFromJsonElement(serializer, half))

        fun <T> fixtureHalf(
            name: String,
            half: String,
            serializer: KSerializer<T>,
        ): T {
            val value = Json.parseToJsonElement(fixture(name)).jsonObject.getValue(half)
            return DxJson.decodeFromJsonElement(serializer, value)
        }

        fun pair(
            name: String,
            request: KSerializer<*>?,
            response: KSerializer<*>,
        ) {
            test("$name round-trips byte-equal through the route DTOs") {
                val text = fixture(name)
                val o = Json.parseToJsonElement(text).jsonObject

                @Suppress("UNCHECKED_CAST")
                val back =
                    JsonObject(
                        mapOf(
                            "request" to
                                (
                                    request?.let { through(it as KSerializer<Any?>, o.getValue("request")) }
                                        ?: o.getValue("request")
                                ),
                            "response" to through(response as KSerializer<Any?>, o.getValue("response")),
                        ),
                    )
                CanonicalJson.print(back) shouldBe text
            }
        }

        // listAnnotations' request half is GET query parameters, not a body
        pair("listAnnotations.json", null, ListAnnotationsResponseDto.serializer())
        pair("loadAnnotations.json", LoadAnnotationsRequestDto.serializer(), LoadAnnotationsResponseDto.serializer())
        pair("loadSource.json", LoadSourceV2Dto.serializer(), LoadSourceV2ResponseDto.serializer())
        pair("unitTree.json", null, SourceTreeDto.serializer())
        pair("loadLemmas.json", LoadLemmasRequestDto.serializer(), LoadLemmasResponseDto.serializer())
        pair("loadVectors.json", LoadVectorsRequestDto.serializer(), LoadVectorsResponseDto.serializer())
        // the request half is GET query parameters
        pair("listSources.json", null, SourcesDto.serializer())
        pair("page.json", null, PageDto.serializer())
        // SC K-3 — the Library's list doors (request halves are query parameters)
        pair("library/listPages.json", null, ListPagesResponseDto.serializer())
        pair("library/listSources.mart.json", null, SourcesDto.serializer())
        pair("library/getContext.matches.json", ContextRequestDto.serializer(), ContextResponseDto.serializer())

        test("the list fixtures' tokens are the keyset the store issues and resumes from") {
            val pages = fixtureHalf("library/listPages.json", "response", ListPagesResponseDto.serializer())
            val lastPage = pages.pages.last()
            val pageKey = PageKey("CONCEPT", "Sable Orrery", 43102)
            PageKey(lastPage.kind, lastPage.title, lastPage.id) shouldBe pageKey
            PageTokens.pageKey(pages.nextPageToken) shouldBe pageKey
            PageTokens.ofPage(pageKey) shouldBe pages.nextPageToken

            val sources = fixtureHalf("library/listSources.mart.json", "response", SourcesDto.serializer())
            val lastSource = sources.sources.last()
            val sourceKey = SourceKey("Violet Gear Ledger", 43202)
            SourceKey(lastSource.title, lastSource.id) shouldBe sourceKey
            PageTokens.sourceKey(sources.nextPageToken) shouldBe sourceKey
            PageTokens.ofSource(sourceKey) shouldBe sources.nextPageToken

            shouldThrow<IllegalArgumentException> { PageTokens.sourceKey(pages.nextPageToken) }
            shouldThrow<IllegalArgumentException> { PageTokens.pageKey(sources.nextPageToken) }
            shouldThrow<IllegalArgumentException> { PageTokens.afterId(pages.nextPageToken) }
        }

        test("the synthetic Library context ties code-point matches to the cited unit") {
            val request = fixtureHalf("library/getContext.matches.json", "request", ContextRequestDto.serializer())
            val response = fixtureHalf("library/getContext.matches.json", "response", ContextResponseDto.serializer())
            val chunk = response.chunks.single()
            val span = checkNotNull(chunk.span)
            val match = checkNotNull(chunk.matches).single()

            request.includePages shouldBe false
            response.grounded shouldBe true
            chunk.lead shouldBe "KEYWORD"
            chunk.matchKind shouldBe "keyword"
            span.start shouldBe 0
            span.end shouldBe chunk.text.codePointCount(0, chunk.text.length)
            match.start shouldBe 2
            match.end shouldBe 7
            val start = chunk.text.offsetByCodePoints(0, match.start)
            val end = chunk.text.offsetByCodePoints(0, match.end)
            chunk.text.substring(start, end) shouldBe match.term
            match.term shouldBe request.query

            match.unitId shouldBe span.unitId
            span.unitId shouldBe chunk.partId
            chunk.citation.partId shouldBe chunk.partId
            chunk.citation.sourceId shouldBe chunk.sourceId
            chunk.citation.sourceRef shouldBe
                "docwh://${request.notebookId}/${chunk.sourceId}/${span.unitId}#c${span.start}-${span.end}"
        }

        test("unit.json is the proto Unit the routes print") {
            val text = File(dir, "unit.json").readText()
            CanonicalJson.print(through(UnitDto.serializer(), Json.parseToJsonElement(text))) shouldBe text
        }

        test("the fixture's page token is the one the store issues: base64url of {\"after\": <last id>}") {
            PageTokens.afterId("eyJhZnRlciI6NTAwMn0") shouldBe 5002L
            PageTokens.of(5002) shouldBe "eyJhZnRlciI6NTAwMn0"
            PageTokens.of(null) shouldBe ""
            shouldThrow<IllegalArgumentException> { PageTokens.afterId("eyJ4IjoxfQ") } // {"x":1}
        }

        test("the strict decode refuses a key the proto does not have") {
            shouldThrow<SerializationException> {
                DxJson.decodeFromString(AnnotationDto.serializer(), """{"unitId":1,"payload":{}}""")
            }
        }
    })
