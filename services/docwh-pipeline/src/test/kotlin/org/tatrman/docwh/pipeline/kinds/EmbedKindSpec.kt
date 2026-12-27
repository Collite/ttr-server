// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.kinds

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.tatrman.docwh.pipeline.catalog.AssetRecord
import org.tatrman.docwh.pipeline.catalog.CatalogDocument
import org.tatrman.docwh.pipeline.catalog.InMemoryAssetCatalog
import org.tatrman.docwh.pipeline.clients.HttpEmbeddingsClient
import org.tatrman.docwh.pipeline.clients.HttpStoreClient
import org.tatrman.docwh.pipeline.manifest.PackLoader
import org.tatrman.docwh.pipeline.manifest.TestPack
import org.tatrman.docwh.pipeline.v1.SourceDocument
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.dx.protocol.InputSelector
import org.tatrman.dx.protocol.RunVisibility
import org.tatrman.dx.protocol.WorkItem

/**
 * The `embed` kind on the wire: docwh-store and the LLM gateway are WireMock, the clients the real
 * [HttpStoreClient] and [HttpEmbeddingsClient]. The chunks of the producer the manifest names, sliced by code points
 * from the unit's NFC text, rendered through the template, batched, embedded, and sent as one `POST /load/vectors`
 * under the step's run, with the model the gateway names.
 */
class EmbedKindSpec :
    StringSpec({
        val store = WireMockServer(options().bindAddress("127.0.0.1").dynamicPort())
        val gateway = WireMockServer(options().bindAddress("127.0.0.1").dynamicPort())
        val http = HttpClient(CIO)
        beforeSpec {
            store.start()
            gateway.start()
        }
        afterSpec {
            http.close()
            store.stop()
            gateway.stop()
        }
        beforeTest {
            store.resetAll()
            gateway.resetAll()
        }

        val section = 501L
        // "Příliš žluťoučký kůň" — code points ≠ UTF-16 units once the 😀 (two units) comes first
        val text = "😀 Příliš žluťoučký kůň úpěl ďábelské ódy."

        fun stubStore(chunks: String) {
            store.stubFor(post(urlPathEqualTo("/load/annotations")).willReturn(json("""{"ids":[]}""", 201)))
            store.stubFor(get(urlPathEqualTo("/annotations")).willReturn(json("""{"annotations":$chunks}""")))
            store.stubFor(
                get(urlPathEqualTo("/units/$section"))
                    .willReturn(
                        json("""{"unit":{"id":$section,"sourceId":500,"kind":"SECTION","contentText":"$text"}}"""),
                    ),
            )
            store.stubFor(post(urlPathEqualTo("/load/vectors")).willReturn(json("""{"upserted":2}""")))
            store.stubFor(
                get(urlPathEqualTo("/pages/9001"))
                    .willReturn(
                        json("""{"id":9001,"title":"Kůň","contentMd":"O koni.","derivedFromParts":[$section,502]}"""),
                    ),
            )
        }

        fun stubGateway(dims: Int = 4) {
            gateway.stubFor(
                post(urlPathEqualTo("/v1/embeddings")).willReturn(
                    aResponse()
                        .withHeader(
                            "Content-Type",
                            "application/json",
                        ).withTransformers("response-template")
                        .withBody(
                            // one vector per input, back to front by index — the client restores the order
                            """{"model":"text-embedding-3-small",""" +
                                """"usage":{"prompt_tokens":17,"total_tokens":17},"data":[""" +
                                """{{#each (jsonPath request.body '$.input') as |t|}}{{#if @index}},{{/if}}""" +
                                """{"index":{{@index}},"embedding":[${(1..dims).joinToString(
                                    ",",
                                ) { "0.$it" }}]}{{/each}}]}""",
                        ),
                ),
            )
        }

        val chunks =
            """[{"id":7001,"unitId":$section,"spans":[{"unitId":$section,"start":2,"end":8}],"type":"Chunk",""" +
                """"producer":"chunk-recursive","runId":"live/1",""" +
                """"payloadJson":"{\"strategy\":\"recursive\",\"ordinal\":0,""" +
                """\"context\":{\"prefix\":\"Hartland › Kůň\"}}"},""" +
                """{"id":7002,"unitId":$section,"spans":[{"unitId":$section,"start":9,"end":19}],"type":"Chunk",""" +
                """"producer":"chunk-recursive","runId":"live/1","payloadJson":"{\"strategy\":\"recursive\",\"ordinal\":1}"}]"""

        val item =
            WorkItem(
                stepId = "p-1.embed-chunks.s$section",
                attempt = 1,
                runId = "p-1.embed-chunks.s$section/1",
                family = "embed-chunks",
                versionHash = "sha256:e",
                kind = "embed",
                documentId = "sheet:HL-1001:en",
                version = "1",
                planId = "p-1",
                generation = "g0",
                unitIds = listOf(section),
                consume = InputSelector(listOf("Chunk[chunk-recursive]"), "active"),
                visibility = RunVisibility.ACTIVE,
                priority = "hi",
                deadlineAt = "2026-10-31T10:01:30Z",
            )
        val def = TestPack.pack.processors.getValue("embed-chunks")

        fun kind(
            dims: Int = 4,
            catalog: InMemoryAssetCatalog = InMemoryAssetCatalog(),
        ) = EmbedKind(
            HttpStoreClient(http, store.baseUrl(), "svc-token"),
            catalog,
            HttpEmbeddingsClient(http, gateway.baseUrl(), "ttrk-pipeline"),
            dims,
            "1",
        )

        fun sent(): List<String> =
            gateway.allServeEvents
                .reversed() // newest first
                .flatMap { e -> Json.parseToJsonElement(e.request.bodyAsString).jsonObject["input"]!!.jsonArray }
                .map { it.jsonPrimitive.content }

        "chunks of the named producer, sliced by code points, through the template, into one /load/vectors" {
            stubStore(chunks)
            stubGateway()
            val r = kind().run(item, def)
            r.completion.status shouldBe CompletionStatus.SUCCEEDED
            r.completion.annotationIds shouldBe emptyList()
            r.completion.usage.tokensIn shouldBe 17
            r.completion.usage.llmCalls shouldBe 1
            r.completion.usage.modelEcho shouldBe "text-embedding-3-small"
            // the run is recorded before any vector, at its generation — the live g0 too
            store.verify(
                postRequestedFor(urlPathEqualTo("/load/annotations"))
                    .withHeader("Authorization", equalTo("Bearer svc-token"))
                    .withRequestBody(matchingJsonPath("$.runId", equalTo(item.runId)))
                    .withRequestBody(matchingJsonPath("$.visibility", equalTo("ACTIVE")))
                    .withRequestBody(matchingJsonPath("$.generation", equalTo("g0"))),
            )
            store.verify(
                getRequestedFor(urlPathEqualTo("/annotations"))
                    .withQueryParam("unitId", equalTo("$section"))
                    .withQueryParam("types", equalTo("Chunk"))
                    .withQueryParam("producers", equalTo("chunk-recursive")),
            )
            // a live read is active only: g0 would add the superseded g0 runs too
            store.allServeEvents
                .filter { it.request.url.startsWith("/annotations") }
                .map { it.request.queryParameter("generation").isPresent } shouldBe listOf(false)
            // code points 2..8 and 9..19 of the NFC text; the prefix on its own line, none for the second
            sent() shouldBe listOf("Hartland › Kůň\nPříliš", "žluťoučký ")
            gateway.verify(
                postRequestedFor(urlPathEqualTo("/v1/embeddings"))
                    .withHeader("Authorization", equalTo("Bearer ttrk-pipeline"))
                    .withRequestBody(matchingJsonPath("$.model", equalTo("embedding")))
                    .withoutHeader("X-Gateway-Cache"),
            )
            val body =
                Json
                    .parseToJsonElement(
                        store.allServeEvents
                            .single { it.request.url == "/load/vectors" }
                            .request.bodyAsString,
                    ).jsonObject
            val vectors = body.getValue("vectors").jsonArray.map { it.jsonObject }
            vectors.map { it.getValue("nodeId").jsonPrimitive.long } shouldBe listOf(7001L, 7002L)
            vectors.map { it.getValue("nodeKind").jsonPrimitive.content }.toSet() shouldBe setOf("chunk")
            vectors.map { it.getValue("modelId").jsonPrimitive.content }.toSet() shouldBe
                setOf("text-embedding-3-small")
            vectors.map { it.getValue("runId").jsonPrimitive.content }.toSet() shouldBe setOf(item.runId)
            vectors.map { it.getValue("modelVersion").jsonPrimitive.content }.toSet() shouldBe setOf("1")
        }

        "batches of engine.batch: 3 chunks at batch 2 are two gateway calls" {
            val three =
                chunks.dropLast(1) + "," +
                    """{"id":7003,"unitId":$section,"spans":[{"unitId":$section,"start":0,"end":1}],"type":"Chunk",""" +
                    """"producer":"chunk-recursive","payloadJson":"{\"strategy\":\"recursive\",\"ordinal\":2}"}]"""
            stubStore(three)
            stubGateway()
            val batched =
                PackLoader.load(TestPack.with("processors/embed-chunks.yaml") { it.replace("batch: 64", "batch: 2") })
            val r = kind().run(item, batched.processors.getValue("embed-chunks"))
            r.completion.usage.llmCalls shouldBe 2
            sent() shouldBe listOf("Hartland › Kůň\nPříliš", "žluťoučký ", "😀")
        }

        "a candidate run reads its generation, the re-run families' live output left out" {
            stubStore(chunks)
            stubGateway()
            val candidate =
                item.copy(
                    generation = "g3",
                    visibility = RunVisibility.CANDIDATE,
                    priority = "lo",
                    consume =
                        InputSelector(
                            listOf("Chunk[chunk-recursive]"),
                            "active+generation",
                            listOf("chunk-recursive", "embed-chunks"),
                        ),
                )
            kind().run(candidate, def)
            store.verify(
                getRequestedFor(urlPathEqualTo("/annotations"))
                    .withQueryParam("generation", equalTo("g3"))
                    .withQueryParam("generationProducers", equalTo("chunk-recursive,embed-chunks")),
            )
            store.verify(
                postRequestedFor(urlPathEqualTo("/load/annotations"))
                    .withRequestBody(matchingJsonPath("$.visibility", equalTo("CANDIDATE")))
                    .withRequestBody(matchingJsonPath("$.generation", equalTo("g3"))),
            )
        }

        "a span past the unit's text is clamped as docwh-store's ChunkResolver.slice clamps it" {
            // 41 code points: a span ending past them keeps to the end; one starting past them slices to nothing,
            // which is not embedded (the gateway refuses an empty input)
            val past =
                """[{"id":7004,"unitId":$section,"spans":[{"unitId":$section,"start":24,"end":999}],"type":"Chunk",""" +
                    """"producer":"chunk-recursive","payloadJson":"{\"strategy\":\"recursive\",\"ordinal\":0}"},""" +
                    """{"id":7005,"unitId":$section,"spans":[{"unitId":$section,"start":500,"end":600}],""" +
                    """"type":"Chunk",""" +
                    """"producer":"chunk-recursive","payloadJson":"{\"strategy\":\"recursive\",\"ordinal\":1}"}]"""
            stubStore(past)
            stubGateway()
            kind().run(item, def).completion.status shouldBe CompletionStatus.SUCCEEDED
            sent() shouldBe listOf("pěl ďábelské ódy.")
            Json
                .parseToJsonElement(
                    store.allServeEvents
                        .single { it.request.url == "/load/vectors" }
                        .request.bodyAsString,
                ).jsonObject
                .getValue("vectors")
                .jsonArray
                .map {
                    it.jsonObject
                        .getValue("nodeId")
                        .jsonPrimitive.long
                } shouldBe listOf(7004L)
        }

        "a dimension mismatch fails the step and posts nothing" {
            stubStore(chunks)
            stubGateway(dims = 3)
            val e = shouldThrow<KindRefusedException> { kind(dims = 4).run(item, def) }
            e.slug shouldBe "embed/dimension"
            store.allServeEvents.none { it.request.url == "/load/vectors" } shouldBe true
        }

        "pages: the document's compiled pages, each by the section of its first derived unit, as title + content" {
            stubStore("[]")
            stubGateway()
            val catalog = InMemoryAssetCatalog()
            catalog.register(
                AssetRecord("a-1", "mini-rag/a-1", "mini-rag", "text/html", "sheet-001.en.html"),
                CatalogDocument(
                    SourceDocument
                        .newBuilder()
                        .setDocumentId(item.documentId)
                        .setVersion("1")
                        .build(),
                    "a-1",
                    "x",
                ),
            )
            catalog.recordPages("a-1", listOf(9001))
            kind(catalog = catalog).run(item, def)
            sent() shouldBe listOf("Kůň\n\nO koni.")
            store.allServeEvents
                .single { it.request.url == "/load/vectors" }
                .request.bodyAsString
                .let {
                    Json
                        .parseToJsonElement(it)
                        .jsonObject["vectors"]!!
                        .jsonArray
                        .single()
                        .jsonObject
                }.let {
                    it.getValue("nodeKind").jsonPrimitive.content shouldBe "page"
                    it.getValue("nodeId").jsonPrimitive.long shouldBe 9001
                }
            // the page's other section does not embed it again
            gateway.resetRequests()
            store.resetRequests()
            kind(catalog = catalog).run(item.copy(unitIds = listOf(502)), def)
            sent() shouldBe emptyList()
        }

        "the template: an absent prefix leaves no blank line" {
            EmbedKind.render("{context.prefix}\n{text}", null, "a") shouldBe "a"
            EmbedKind.render("{context.prefix}\n{text}", "", "a") shouldBe "a"
            EmbedKind.render("{context.prefix}\n{text}", "P", "a") shouldBe "P\na"
            EmbedKind.render("{text}", "P", "$1 {x}") shouldBe "$1 {x}"
        }
    })

private fun json(
    body: String,
    status: Int = 200,
) = aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body)
