// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import com.google.protobuf.util.JsonFormat
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLParameter
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.adapters.relational.NewPage
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.PageKey
import org.tatrman.docwh.store.adapters.relational.SourceKey
import org.tatrman.docwh.store.corpus.NodeKind
import org.tatrman.docwh.store.v1.ListPagesResponse
import org.tatrman.docwh.store.v1.ListSourcesResponse
import org.tatrman.dx.protocol.CanonicalJson

private const val NOTEBOOK = "fixture-clockwork-gallery"
private const val LIMIT = 1

/** Replay independently authored examples with fresh in-memory IDs and no clock or external fixture inputs. */
class SyntheticLibraryFixturesSpec :
    FunSpec({
        test("the synthetic page example replays byte-for-byte and its cursor resumes at the next page") {
            val strict = JsonFormat.parser()
            val (first, last) =
                repeatListing("/pages") {
                    notebook(NOTEBOOK)
                    // Insert in reverse title order so the first cursor follows the sort key and not insertion order.
                    val pages =
                        relational.insertPages(
                            listOf(
                                NewPage("ENTITY", "Mosaic Pendulum", "Invented display note"),
                                NewPage("ENTITY", "Cobalt Zephyr", "Invented display note"),
                            ),
                        )
                    pages.forEach { notebooks.addMember(NOTEBOOK, NodeKind.PAGE, it.id) }
                }
            val firstPage = ListPagesResponse.newBuilder().also { strict.merge(first.decodeToString(), it) }.build()
            val lastPage = ListPagesResponse.newBuilder().also { strict.merge(last.decodeToString(), it) }.build()
            firstPage.pagesList.map { it.title to it.id } shouldBe listOf("Cobalt Zephyr" to 2L)
            lastPage.pagesList.map { it.title to it.id } shouldBe listOf("Mosaic Pendulum" to 1L)
            val key = PageKey("ENTITY", "Cobalt Zephyr", 2)
            PageTokens.pageKey(firstPage.nextPageToken) shouldBe key
            PageTokens.ofPage(key) shouldBe firstPage.nextPageToken
            shouldThrow<IllegalArgumentException> { PageTokens.sourceKey(firstPage.nextPageToken) }
            lastPage.nextPageToken shouldBe ""
            checkFixture("listPages.json", first)
        }

        test("the synthetic source example replays byte-for-byte and its cursor resumes at the next source") {
            val strict = JsonFormat.parser()
            val (first, last) =
                repeatListing("/sources") {
                    notebook(NOTEBOOK)
                    listOf("Ultraviolet Window", "Copper Gleam").forEach { title ->
                        val source = relational.insertSource(NewSource(mimeType = "text/plain", title = title))
                        notebooks.addMember(NOTEBOOK, NodeKind.SOURCE, source.id)
                    }
                }
            val firstPage = ListSourcesResponse.newBuilder().also { strict.merge(first.decodeToString(), it) }.build()
            val lastPage = ListSourcesResponse.newBuilder().also { strict.merge(last.decodeToString(), it) }.build()
            firstPage.sourcesList.map { it.title to it.id } shouldBe listOf("Copper Gleam" to 2L)
            firstPage.sourcesList.single().notebookId shouldBe NOTEBOOK
            lastPage.sourcesList.map { it.title to it.id } shouldBe listOf("Ultraviolet Window" to 1L)
            val key = SourceKey("Copper Gleam", 2)
            PageTokens.sourceKey(firstPage.nextPageToken) shouldBe key
            PageTokens.ofSource(key) shouldBe firstPage.nextPageToken
            shouldThrow<IllegalArgumentException> { PageTokens.pageKey(firstPage.nextPageToken) }
            lastPage.nextPageToken shouldBe ""
            checkFixture("listSources.mart.json", first)
        }
    })

private fun repeatListing(
    route: String,
    seed: TestCorpus.() -> Unit,
): Pair<ByteArray, ByteArray> {
    val (first, last) = listResponses(route, TestCorpus().apply(seed))
    val (replayedFirst, replayedLast) = listResponses(route, TestCorpus().apply(seed))
    first shouldBe replayedFirst
    last shouldBe replayedLast
    return first to last
}

private fun listResponses(
    route: String,
    corpus: TestCorpus,
): Pair<ByteArray, ByteArray> {
    lateinit var first: ByteArray
    lateinit var last: ByteArray
    testApplication {
        application {
            install(ContentNegotiation) { json() }
            routing {
                val identity = CallerIdentity("fixture-service")
                browseRoutes(corpus.browse, identity)
                unitRoutes(corpus.reads, identity)
            }
        }
        val url = "$route?notebookId=$NOTEBOOK&limit=$LIMIT"
        val initial = client.get(url)
        initial.status shouldBe HttpStatusCode.OK
        first = initial.body()
        val cursor =
            Json
                .parseToJsonElement(first.decodeToString())
                .jsonObject
                .getValue("nextPageToken")
                .jsonPrimitive.content
        val resumed = client.get("$url&pageToken=${cursor.encodeURLParameter()}")
        resumed.status shouldBe HttpStatusCode.OK
        last = resumed.body()
    }
    return first to last
}

private fun checkFixture(
    file: String,
    response: ByteArray,
) {
    val fixture =
        CanonicalJson.print(
            buildJsonObject {
                put(
                    "request",
                    buildJsonObject {
                        put("notebookId", NOTEBOOK)
                        put("limit", LIMIT)
                    },
                )
                put("response", Json.parseToJsonElement(response.decodeToString()))
            },
        )
    val resource =
        checkNotNull(SyntheticLibraryFixturesSpec::class.java.getResource("/fixtures/synthetic-library/$file"))
    fixture.encodeToByteArray() shouldBe resource.readBytes()
}
