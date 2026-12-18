// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.adapters.fulltext.FullTextQuery
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.corpus.UnitRecord
import org.tatrman.docwh.store.corpus.WordLemmaAlignment
import org.tatrman.docwh.store.corpus.WordLemmaSlot
import org.tatrman.docwh.store.model.MetadataSingle

class WordLemmaStoreSpec :
    FunSpec({
        test("the service writer stores exact known and unknown slots, keeps replays idempotent, and hides its data") {
            val corpus = TestCorpus()
            val unit = corpus.sections("😤 Psům 4,2.").single()
            val alignment =
                WordLemmaAlignment(
                    1,
                    unit.contentHash,
                    listOf(WordLemmaSlot(2, 6, "pes"), WordLemmaSlot(7, 8), WordLemmaSlot(9, 10)),
                )
            val input = unit.lemmaPayload("pes 4,2 .", alignment)
            app(corpus) {
                val body = lemmaLoad("r1", input, input)
                client.load(body, bearer = null).status shouldBe HttpStatusCode.Unauthorized
                client.load(body, bearer = "wrong").status shouldBe HttpStatusCode.Unauthorized
                client.load(body).bodyAsText() shouldBe """{"updated":1,"skipped":1}"""
                client.load(lemmaLoad("r1", unit.lemmaPayload("old worker retry"))).bodyAsText() shouldBe
                    """{"skipped":1}"""

                val stored = corpus.relational.getUnit(unit.id)!!
                stored.wordLemmaAlignment shouldBe alignment
                stored.contentLemmas shouldBe "pes 4,2 ."
                val public =
                    Json
                        .parseToJsonElement(client.get("/units/${unit.id}") { bearerAuth(TOKEN) }.bodyAsText())
                        .jsonObject
                        .getValue("unit")
                        .jsonObject
                public.getValue("contentLemmas").jsonPrimitive.content shouldBe stored.contentLemmas
                public["wordLemmaAlignment"] shouldBe null
                public.getValue("metadata").jsonObject.keys shouldBe setOf("label", "lang", "lemmaRunId")
                corpus.fullText.search(FullTextQuery(text = "pes"), null).map { it.partId } shouldBe listOf(unit.id)
                val filter = mapOf("wordLemmaAlignment" to MetadataSingle(stored.storedWordLemmaAlignment!!.toJson()))
                corpus.fullText.search(FullTextQuery(text = "pes", metadataFilter = filter), null) shouldBe emptyList()

                val unchanged = lemmaLoad("r2", unit.lemmaPayload("pes 4,2 ."))
                client.load(unchanged).bodyAsText() shouldBe """{"updated":1}"""
                corpus.relational.getUnit(unit.id)!!.wordLemmaAlignment shouldBe alignment
                val changed = lemmaLoad("r3", unit.lemmaPayload("jiný"))
                client.load(changed).bodyAsText() shouldBe """{"updated":1}"""
                corpus.relational.getUnit(unit.id)!!.wordLemmaAlignment shouldBe null
            }
        }

        test("bad v1 bounds, hash, or lemma leave the entire batch and its search index untouched") {
            val corpus = TestCorpus()
            val (first, second) = corpus.sections("Psům.", "𐐀abc 𝟡.")
            val firstAlignment = WordLemmaAlignment(1, first.contentHash, listOf(WordLemmaSlot(0, 4, "pes")))
            val secondAlignment =
                WordLemmaAlignment(
                    1,
                    second.contentHash,
                    listOf(WordLemmaSlot(0, 4, "𐐀abc"), WordLemmaSlot(5, 6, "𝟡")),
                )
            app(corpus) {
                val valid = first.lemmaPayload("pes .", firstAlignment)
                val badCompanions =
                    listOf(
                        secondAlignment.copy(contentHash = first.contentHash),
                        secondAlignment.copy(slots = secondAlignment.slots.reversed()),
                        secondAlignment.copy(slots = listOf(WordLemmaSlot(0, 5, "𐐀abc"), WordLemmaSlot(6, 8, "𝟡"))),
                        secondAlignment.copy(slots = listOf(WordLemmaSlot(0, 4, "bad lemma"), WordLemmaSlot(5, 6))),
                        secondAlignment.copy(slots = emptyList()),
                    )
                for (bad in badCompanions) {
                    val response = client.load(lemmaLoad("r", valid, second.lemmaPayload("𐐀abc 𝟡 .", bad)))
                    response.status shouldBe HttpStatusCode.UnprocessableEntity
                    Json
                        .parseToJsonElement(
                            response.bodyAsText(),
                        ).jsonObject
                        .getValue("error")
                        .jsonPrimitive.content shouldBe
                        "lemmas/alignment"
                    corpus.relational.getUnit(first.id) shouldBe first
                    corpus.relational.getUnit(second.id) shouldBe second
                    corpus.fullText.search(FullTextQuery(text = "pes"), null) shouldBe emptyList()
                }
                val body = lemmaLoad("r", valid, second.lemmaPayload("𐐀abc 𝟡 .", secondAlignment))
                client.load(body).bodyAsText() shouldBe """{"updated":2}"""
                corpus.relational.getUnit(second.id)!!.wordLemmaAlignment shouldBe secondAlignment
            }
        }

        test("legacy rows and future formats stay usable, including a present empty alignment for wordless text") {
            val corpus = TestCorpus()
            val (legacy, wordless) = corpus.sections("Psům.", "😤…")
            val alignment = WordLemmaAlignment(1, wordless.contentHash)
            app(corpus) {
                val legacyInput = legacy.lemmaPayload("pes .")
                client.load(lemmaLoad("old", legacyInput)).status shouldBe HttpStatusCode.OK
                val newInput = wordless.lemmaPayload("😤 …", alignment)
                client.load(lemmaLoad("new", newInput)).status shouldBe HttpStatusCode.OK
                corpus.relational.getUnit(legacy.id)!!.wordLemmaAlignment shouldBe null
                val stored = corpus.relational.getUnit(wordless.id)!!
                stored.wordLemmaAlignment shouldBe alignment
                stored.copy(contentLemmas = "changed").wordLemmaAlignment shouldBe null
                stored.copy(contentText = "??").wordLemmaAlignment shouldBe null
                val unknownVersion = stored.storedWordLemmaAlignment!!.copy(alignment = alignment.copy(version = 2))
                stored.copy(storedWordLemmaAlignment = unknownVersion).wordLemmaAlignment shouldBe null
                val future = legacy.lemmaPayload("pes znovu .", WordLemmaAlignment(2, "future"))
                client.load(lemmaLoad("future", future)).status shouldBe HttpStatusCode.OK
                corpus.relational.getUnit(legacy.id)!!.contentLemmas shouldBe "pes znovu ."
                corpus.relational.getUnit(legacy.id)!!.wordLemmaAlignment shouldBe null
            }
        }
    })

private const val TOKEN = "store-for-tests"

private fun TestCorpus.sections(vararg texts: String): List<UnitRecord> {
    notebook("test")
    val metadata = mapOf("label" to MetadataSingle("visible"))
    val tree =
        listOf(NewUnit(-1, null, 0, UnitKind.DOCUMENT, "")) +
            texts.mapIndexed { i, text -> NewUnit(-2L - i, -1, i, UnitKind.SECTION, text, metadata) }
    return ingestion.loadTree("test", NewSource(title = "sample"), tree).units.drop(1)
}

private fun UnitRecord.lemmaPayload(
    raw: String,
    alignment: WordLemmaAlignment? = null,
) = buildJsonObject {
    put("unitId", id)
    put("contentLemmas", raw)
    put("lang", "cs")
    alignment?.let { put("wordLemmaAlignment", Json.encodeToJsonElement(WordLemmaAlignment.serializer(), it)) }
}

private fun lemmaLoad(
    runId: String,
    vararg payloads: JsonObject,
) = """{"runId":"$runId","lemmas":[${payloads.joinToString(",")}]}"""

private suspend fun HttpClient.load(
    body: String,
    bearer: String? = TOKEN,
) = post("/load/lemmas") {
    bearer?.let { bearerAuth(it) }
    setBody(body)
}

private fun app(
    corpus: TestCorpus,
    test: suspend ApplicationTestBuilder.() -> Unit,
) = testApplication {
    application {
        install(ContentNegotiation) { json() }
        routing {
            val identity = CallerIdentity(TOKEN)
            dxLoadRoutes(corpus.annotationLoad, corpus.ingestion, identity)
            unitRoutes(corpus.reads, identity)
        }
    }
    test()
}
