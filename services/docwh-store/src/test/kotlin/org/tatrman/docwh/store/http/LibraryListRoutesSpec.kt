// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import com.google.protobuf.util.JsonFormat
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLParameter
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.adapters.relational.NewPage
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.corpus.NodeKind
import org.tatrman.docwh.store.insertSections
import org.tatrman.docwh.store.model.MetadataSingle
import org.tatrman.docwh.store.v1.ListPagesResponse
import org.tatrman.docwh.store.v1.ListSourcesResponse

/**
 * The Library's two list doors: `GET /pages?notebookId=&kind=&pageToken=&limit=` and the mart
 * form of `GET /sources?notebookId=&pageToken=&limit=`. Each answer parses STRICTLY as its proto message
 * (`ListPagesResponse`, `ListSourcesResponse`); both lists page with a token until it is empty, default `limit` to
 * 100 and clamp it to 200; a list is always one mart's — another mart's page or source never shows, an unknown mart
 * is the store's `notebook_not_found`, and no mart is a 400 for every caller, the service identity's too.
 */
class LibraryListRoutesSpec :
    FunSpec({
        val token = "svc-lists"
        val strict = JsonFormat.parser() // an unknown key fails

        fun app(
            c: TestCorpus,
            block: suspend ApplicationTestBuilder.() -> Unit,
        ) = testApplication {
            application {
                install(ContentNegotiation) { json() }
                routing {
                    browseRoutes(c.browse, CallerIdentity(token))
                    unitRoutes(c.reads, CallerIdentity(token))
                }
            }
            block()
        }

        fun TestCorpus.page(
            mart: String,
            kind: String,
            title: String,
            conceptRef: String? = null,
        ): Long {
            val p = relational.insertPages(listOf(NewPage(kind, title, "# $title body", conceptRef))).single()
            notebooks.addMember(mart, NodeKind.PAGE, p.id)
            return p.id
        }

        fun TestCorpus.source(
            mart: String,
            title: String,
        ): Long {
            val s =
                relational.insertSource(
                    NewSource(
                        title = title,
                        mimeType = "text/plain",
                        metadata =
                            mapOf(
                                "documentId" to MetadataSingle("d-$title"),
                            ),
                    ),
                )
            relational.insertSections(s.id, "Text of $title.")
            notebooks.addMember(mart, NodeKind.SOURCE, s.id)
            return s.id
        }

        suspend fun HttpResponse.slug() =
            Json
                .parseToJsonElement(bodyAsText())
                .jsonObject["error"]!!
                .jsonPrimitive.content

        suspend fun HttpResponse.pages(): ListPagesResponse {
            status shouldBe HttpStatusCode.OK
            return ListPagesResponse.newBuilder().also { strict.merge(bodyAsText(), it) }.build()
        }

        suspend fun HttpResponse.sources(): ListSourcesResponse {
            status shouldBe HttpStatusCode.OK
            return ListSourcesResponse.newBuilder().also { strict.merge(bodyAsText(), it) }.build()
        }

        /** Every page of a list, following its token until it is empty; the requests made. */
        suspend fun HttpClient.walk(
            path: String,
            next: suspend HttpResponse.() -> Pair<List<Long>, String>,
        ): Pair<List<Long>, Int> {
            val ids = mutableListOf<Long>()
            var tok = ""
            var calls = 0
            do {
                val sep = if ('?' in path) "&" else "?"
                val (got, t) =
                    get(
                        path + (if (tok.isEmpty()) "" else "${sep}pageToken=${tok.encodeURLParameter()}"),
                    ).next()
                ids += got
                tok = t
                calls++
            } while (tok.isNotEmpty() && calls < 1000)
            return ids to calls
        }

        test(
            "GET /pages: the mart's pages kind · title · id, with kind, title, conceptRef and updatedAt — no content",
        ) {
            val c = TestCorpus()
            c.notebook("A")
            c.notebook("B")
            val ref =
                """{"entityType":"concept","entityId":"cn.Item","displayLabel":"Item","metadataQname":"cn.Item"}"""
            val overview = c.page("A", "OVERVIEW", "Přehled")
            val concept = c.page("A", "CONCEPT", "Item", ref)
            val lamp = c.page("A", "ENTITY", "Lamp")
            val fan = c.page("A", "ENTITY", "Fan")
            val summary = c.page("A", "SUMMARY", "Shrnutí")
            c.page("B", "ENTITY", "Alpha")
            app(c) {
                val res = client.get("/pages?notebookId=A")
                res.bodyAsText().let {
                    it shouldNotContain "contentMd"
                    it shouldNotContain "body"
                    it shouldNotContain "nextPageToken" // one page: the token is absent
                }
                val pages = res.pages()
                pages.pagesList.map { it.id } shouldContainExactly listOf(fan, lamp, concept, summary, overview)
                pages.pagesList.first { it.id == concept }.let {
                    it.kind.name shouldBe "CONCEPT"
                    it.title shouldBe "Item"
                    it.conceptRef.metadataQname shouldBe "cn.Item"
                    it.hasConceptRef() shouldBe true
                }
                pages.pagesList.first { it.id == lamp }.hasConceptRef() shouldBe false
                pages.nextPageToken shouldBe ""

                client
                    .get("/pages?notebookId=A&kind=ENTITY")
                    .pages()
                    .pagesList
                    .map { it.id } shouldContainExactly
                    listOf(fan, lamp)
                client
                    .get("/pages?notebookId=B")
                    .pages()
                    .pagesList
                    .map { it.title } shouldContainExactly
                    listOf("Alpha")
            }
        }

        test("GET /pages: pages with a token until it is empty; limit defaults to 100 and is clamped to 200") {
            val c = TestCorpus()
            c.notebook("A")
            val ids = (1..205).map { c.page("A", "ENTITY", "Page %03d".format(it)) }
            app(c) {
                client.get("/pages?notebookId=A").pages().let {
                    it.pagesCount shouldBe 100
                    (it.nextPageToken.isNotEmpty()) shouldBe true
                }
                client.get("/pages?notebookId=A&limit=500").pages().pagesCount shouldBe 200
                client.get("/pages?notebookId=A&limit=0").pages().pagesCount shouldBe 100

                val (all, calls) =
                    client.walk("/pages?notebookId=A&limit=7") {
                        pages().let { r -> r.pagesList.map { it.id } to r.nextPageToken }
                    }
                all shouldContainExactly ids
                calls shouldBe 30 // 205 = 29 × 7 + 2: the last page has no token, no empty page after it
                // exactly a page's worth: the last full page carries no token
                client.get("/pages?notebookId=A&limit=200").pages().nextPageToken.let { t ->
                    client.get("/pages?notebookId=A&limit=200&pageToken=${t.encodeURLParameter()}").pages().let {
                        it.pagesCount shouldBe 5
                        it.nextPageToken shouldBe ""
                    }
                }
            }
        }

        test("GET /pages: an unknown kind, a bad limit or a token the store never issued is a 400") {
            val c = TestCorpus()
            c.notebook("A")
            c.page("A", "ENTITY", "Lamp")
            c.source("A", "Doc")
            app(c) {
                client.get("/pages?notebookId=A&kind=PERSON").let {
                    it.status shouldBe HttpStatusCode.BadRequest
                    it.slug() shouldBe "invalid kind"
                }
                client.get("/pages?notebookId=A&kind=PAGE_KIND_UNSPECIFIED").status shouldBe HttpStatusCode.BadRequest
                client.get("/pages?notebookId=A&limit=-1").slug() shouldBe "invalid limit"
                client.get("/pages?notebookId=A&limit=ten").slug() shouldBe "invalid limit"
                client.get("/pages?notebookId=A&pageToken=eyJ4IjoxfQ").slug() shouldBe "page_token invalid" // {"x":1}
                client.get("/pages?notebookId=A&pageToken=@@@").slug() shouldBe "page_token invalid"
                // a sources token or an annotations token is not a pages token
                val sourcesToken =
                    PageTokens.ofSource(
                        org.tatrman.docwh.store.adapters.relational
                            .SourceKey("Doc", 1),
                    )
                client.get("/pages?notebookId=A&pageToken=$sourcesToken").slug() shouldBe "page_token invalid"
                client.get("/pages?notebookId=A&pageToken=${PageTokens.of(5)}").slug() shouldBe "page_token invalid"
                val pagesToken =
                    PageTokens.ofPage(
                        org.tatrman.docwh.store.adapters.relational
                            .PageKey("ENTITY", "Lamp", 1),
                    )
                client.get("/sources?notebookId=A&pageToken=$pagesToken").slug() shouldBe "page_token invalid"
                client.get("/sources?notebookId=A&limit=x").slug() shouldBe "invalid limit"
            }
        }

        test("a list is one mart's: no mart is a 400 for any caller, an unknown mart the store's notebook_not_found") {
            val c = TestCorpus()
            c.notebook("A")
            c.page("A", "ENTITY", "Lamp")
            app(c) {
                for (path in listOf("/pages", "/pages?kind=ENTITY", "/sources")) {
                    client.get(path).status shouldBe HttpStatusCode.BadRequest
                    client.get(path) { header(HttpHeaders.Authorization, "Bearer $token") }.status shouldBe
                        HttpStatusCode.BadRequest
                }
                client.get("/pages").slug() shouldBe "notebook_id required"
                client.get("/pages?notebookId=Z").let {
                    it.status shouldBe HttpStatusCode.NotFound
                    it.slug() shouldBe "notebook_not_found"
                }
                client.get("/sources?notebookId=Z").let {
                    it.status shouldBe HttpStatusCode.NotFound
                    it.slug() shouldBe "notebook_not_found"
                }
                // the service identity names its mart like anyone and reads only it
                client
                    .get("/pages?notebookId=A") { header(HttpHeaders.Authorization, "Bearer $token") }
                    .pages()
                    .pagesList
                    .map { it.title } shouldContainExactly listOf("Lamp")
            }
        }

        test("GET /sources?notebookId=: the mart's sources title · id with their mart, without units; paged") {
            val c = TestCorpus()
            c.notebook("A")
            c.notebook("B")
            val z = c.source("A", "Zápis")
            val r = c.source("A", "Recenze")
            val k = c.source("A", "Čaj")
            c.source("B", "Alpha")
            app(c) {
                val res = client.get("/sources?notebookId=A")
                res.bodyAsText().let {
                    it shouldNotContain "units"
                    it shouldNotContain "Text of"
                }
                val sources = res.sources()
                sources.sourcesList.map { it.id } shouldContainExactly listOf(r, z, k) // Č (U+010C) after Z
                sources.sourcesList.map { it.notebookId }.toSet() shouldBe setOf("A")
                sources.sourcesList.first { it.id == z }.let {
                    it.title shouldBe "Zápis"
                    it.mimeType shouldBe "text/plain"
                    it.metadataMap.getValue("documentId").single shouldBe "d-Zápis"
                }
                sources.nextPageToken shouldBe ""

                val (all, calls) =
                    client.walk("/sources?notebookId=A&limit=1") {
                        sources().let { s -> s.sourcesList.map { it.id } to s.nextPageToken }
                    }
                all shouldContainExactly listOf(r, z, k)
                calls shouldBe 3
                client
                    .get("/sources?notebookId=B")
                    .sources()
                    .sourcesList
                    .map { it.title } shouldContainExactly
                    listOf("Alpha")
            }
        }

        test("GET /sources?documentId= answers as before: the document's versions, unpaged") {
            val c = TestCorpus()
            c.notebook("A")
            val s = c.source("A", "Doc")
            app(c) {
                val res = client.get("/sources?documentId=d-Doc&notebookId=A&limit=1&pageToken=garbage")
                val sources = res.sources()
                sources.sourcesList.map { it.id } shouldContainExactly listOf(s)
                sources.nextPageToken shouldBe ""
                client.get("/sources").slug() shouldBe "documentId required"
            }
        }
    })
