// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.clients

import com.google.protobuf.util.JsonFormat
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.docwh.pipeline.compile.ConceptRefDraft
import org.tatrman.docwh.pipeline.compile.EdgeDraft
import org.tatrman.docwh.store.v1.EdgeKind
import org.tatrman.docwh.pipeline.compile.PageDraft
import org.tatrman.docwh.store.v1.PageKind
import org.tatrman.docwh.pipeline.resolve.ResolveOutcome
import org.tatrman.docwh.pipeline.resolve.ResolvedPage
import org.tatrman.docwh.store.v1.LoadPagesRequest

/**
 * The page write's wire: store.proto's `LoadPagesRequest` (the strict parser takes it: no
 * hand-rolled key beside the message), int64s as numbers (the DX rule), the load key (the compile step) that makes
 * the write idempotent and a cross-document link's `toPageId`. docwh-store's `UnitRoutesSpec` posts this shape to
 * `/load/pages`.
 */
class CorpusPageWriterSpec :
    StringSpec({
        "the body is LoadPagesRequest: the load key, the pages, a link to an existing page by toPageId" {
            var sent = ""
            val http =
                HttpClient(
                    MockEngine { request ->
                        sent = (request.body as TextContent).text
                        respond(
                            """{"pageIds":[901]}""",
                            HttpStatusCode.Created,
                            headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    },
                ) { install(ContentNegotiation) { json() } }
            val page =
                ResolvedPage(
                    PageDraft(
                        0,
                        PageKind.ENTITY,
                        "Kaufland",
                        "# K",
                        listOf(5),
                        ConceptRefDraft("customer", "wiki:k", "K", "cn.Kaufland"),
                    ),
                    ResolveOutcome.NEW,
                )
            val ids =
                runBlocking {
                    HttpCorpusPageWriter(http, "http://docwh-store:7261", "svc").writePages(
                        "hartland-public",
                        42,
                        listOf(page),
                        listOf(EdgeDraft(0, 0, EdgeKind.CONTRADICTS, toPageId = 700)),
                        "p-1.compile.doc",
                    )
                }
            ids shouldBe listOf(901L)
            val req = LoadPagesRequest.newBuilder().also { JsonFormat.parser().merge(sent, it) }.build()
            req.loadKey shouldBe "p-1.compile.doc"
            req.sourceId shouldBe 42
            req.pagesList
                .single()
                .conceptRef.metadataQname shouldBe "cn.Kaufland"
            req.linksList.single().let {
                it.hasToPageId() shouldBe true
                it.toPageId shouldBe 700
            }
            // int64s as JSON numbers, the DX rule (and what docwh-store's v1 DTO read)
            val json = Json.parseToJsonElement(sent).jsonObject
            json.getValue("sourceId").jsonPrimitive.isString shouldBe false
            json
                .getValue("links")
                .jsonArray
                .single()
                .jsonObject
                .getValue("toPageId")
                .jsonPrimitive.isString shouldBe false
        }

        "no pages with a load key still asks the store (its first load answers); without, nothing" {
            var calls = 0
            val http =
                HttpClient(
                    MockEngine {
                        calls++
                        respond(
                            """{"pageIds":[901,902]}""",
                            HttpStatusCode.Created,
                            headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    },
                ) { install(ContentNegotiation) { json() } }
            val writer = HttpCorpusPageWriter(http, "http://docwh-store:7261", "svc")
            runBlocking {
                writer.writePages(
                    "hartland-public",
                    42,
                    emptyList(),
                    emptyList(),
                    "p-1.compile.doc",
                )
            } shouldBe
                listOf(901L, 902L)
            runBlocking { writer.writePages("hartland-public", 42, emptyList(), emptyList(), "") } shouldBe emptyList()
            calls shouldBe 1
        }
    })
