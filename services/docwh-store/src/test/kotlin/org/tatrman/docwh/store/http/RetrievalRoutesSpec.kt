// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import io.kotest.core.spec.style.FunSpec
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.adapters.vector.NodeVectorRecord
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.embeddings.EmbedResult
import org.tatrman.docwh.store.embeddings.EmbeddingsPort
import org.tatrman.docwh.store.service.AnnotationInput
import org.tatrman.docwh.store.service.ContextService
import org.tatrman.docwh.store.service.DocumentQueryService
import org.tatrman.docwh.store.service.LemmaService
import org.tatrman.docwh.store.service.NotebookService
import org.tatrman.docwh.store.service.VectorLoadService
import org.tatrman.dx.protocol.RunVisibility
import kotlin.time.Duration.Companion.seconds

/**
 * The retrieval surface in-process on the memory profile: `/getContext` v2 (concepts, the call's profile,
 * the chunk fields; a bad profile 400, an unregistered reranker 422), `/findSimilar`'s node kinds, a mart's
 * `retrievalProfile`, `POST /load/vectors` (the service identity's and its checks) and
 * `POST /admin/backfillLemmas` (the service identity's; 409 without nlp).
 */
class RetrievalRoutesSpec :
    FunSpec({
        val token = "svc-token-for-tests"
        val three =
            object : EmbeddingsPort {
                override suspend fun embed(texts: List<String>) =
                    EmbedResult(texts.map { floatArrayOf(1f, 0f, 0f) }, "m", "1", 3)
            }

        fun app(
            c: TestCorpus,
            configured: String = token,
            context: ContextService = c.contextOf(three),
            block: suspend ApplicationTestBuilder.() -> Unit,
        ) = testApplication {
            application {
                install(ContentNegotiation) { json() }
                routing {
                    searchRoutes(
                        DocumentQueryService(c.relational, c.fullText, c.notebooks, c.tx),
                        context,
                    )
                    notebookRoutes(NotebookService(c.notebooks, c.tx), CallerIdentity(configured))
                    vectorRoutes(
                        VectorLoadService(c.relational, c.annotations, c.vector, c.tx, 3),
                        CallerIdentity(configured),
                    )
                    lemmaAdminRoutes(
                        LemmaService(c.relational, c.notebooks, c.ingestion, c.tx, null, 10.seconds),
                        CallerIdentity(configured),
                    )
                }
            }
            block()
        }

        suspend fun HttpClient.send(
            method: String,
            path: String,
            body: String,
            bearer: String? = token,
        ): HttpResponse {
            val build: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
                contentType(ContentType.Application.Json)
                bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") }
                setBody(body)
            }
            return if (method == "PUT") put(path, build) else post(path, build)
        }

        suspend fun HttpResponse.obj(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

        /** Mart A with one section, its whole-section chunk (ACTIVE) and a Mention of cn.Item; (unit, chunk, mention). */
        fun seed(c: TestCorpus): Triple<Long, Long, Long> {
            c.notebook("A")
            c.mirror("cn.Item")
            val text = "The lamp is bright."
            val unit =
                c.ingestion
                    .loadTree(
                        "A",
                        NewSource(title = "Sheet"),
                        listOf(NewUnit(-1, null, 0, UnitKind.DOCUMENT, ""), NewUnit(-2, -1, 0, UnitKind.SECTION, text)),
                    ).units
                    .single { it.kind == UnitKind.SECTION }
            val chunk =
                c.annotationLoad
                    .load(
                        "chunk/A",
                        RunVisibility.ACTIVE,
                        listOf(
                            AnnotationInput(
                                NewAnnotation(
                                    unit.id,
                                    listOf(SpanRecord(unit.id, 0, text.length)),
                                    "Chunk",
                                    """{"ordinal":0,"strategy":"s"}""",
                                    "chunk-recursive",
                                ),
                            ),
                        ),
                    ).ids
                    .single()
            val mention =
                c.annotationLoad
                    .load(
                        "mention/A",
                        RunVisibility.ACTIVE,
                        listOf(
                            AnnotationInput(
                                NewAnnotation(
                                    unit.id,
                                    listOf(SpanRecord(unit.id, 4, 8)),
                                    "Mention",
                                    """{"concept":"cn.Item","surface":"lamp"}""",
                                    "m",
                                ),
                            ),
                        ),
                    ).ids
                    .single()
            return Triple(unit.id, chunk, mention)
        }

        test(
            "/getContext v2: a concept signal and the call's profile in, chunks with unit, chunk, span, mentions and a #c citation out",
        ) {
            val c = TestCorpus()
            val (unit, chunk, mention) = seed(c)
            app(c) {
                val r =
                    client.send(
                        "POST",
                        "/getContext",
                        """{"notebookId":"A","query":"nothing matches","conceptSignal":{"nodes":[{"kind":"unit","id":$unit,"score":1.0,"distance":1}]},"profile":{"k":1,"mmr":"off"},"vectorBoost":false}""",
                    )
                r.status shouldBe HttpStatusCode.OK
                val hit =
                    r
                        .obj()["chunks"]!!
                        .jsonArray
                        .single()
                        .jsonObject
                hit["unitId"]!!.jsonPrimitive.long shouldBe unit
                hit["partId"]!!.jsonPrimitive.long shouldBe unit
                hit["chunkId"]!!.jsonPrimitive.long shouldBe chunk
                hit["lead"]!!.jsonPrimitive.content shouldBe "GRAPH"
                hit["span"]!!.jsonObject.let {
                    it["unitId"]!!.jsonPrimitive.long shouldBe unit
                    it["end"]!!.jsonPrimitive.content shouldBe "19"
                }
                hit["mentionIds"]!!.jsonArray.map { it.jsonPrimitive.long } shouldBe listOf(mention)
                hit["citation"]!!.jsonObject["sourceRef"]!!.jsonPrimitive.content shouldContain "/$unit#c0-19"
            }
        }

        test(
            "/getContext accepts explicit signals, refuses malformed or oversized signals, " +
                "and warns when the request only supplies concept IDs",
        ) {
            val c = TestCorpus()
            val (unit, _, _) = seed(c)
            val base =
                """"notebookId":"A","query":"nothing matches","profile":{"k":1,"mmr":"off"},"vectorBoost":false"""
            app(c) {
                val signal = """{"nodes":[{"kind":"unit","id":$unit,"score":1.0,"distance":1}],"corroboration":[]}"""
                val bySignal = client.send("POST", "/getContext", """{$base,"conceptSignal":$signal}""")
                bySignal.status shouldBe HttpStatusCode.OK
                bySignal
                    .obj()["chunks"]!!
                    .jsonArray
                    .single()
                    .jsonObject["lead"]!!
                    .jsonPrimitive.content shouldBe
                    "GRAPH"
                // an answer without messages carries no `messages` key: an older client reads the bytes it read before
                bySignal.obj().containsKey("messages") shouldBe false

                // the default cap, 2000 nodes: 2001 is refused before anything is read
                val many = (1..2001).joinToString(",") { """{"kind":"unit","id":$it,"score":0.1,"distance":1}""" }
                client.send("POST", "/getContext", """{$base,"conceptSignal":{"nodes":[$many]}}""").let {
                    it.status shouldBe HttpStatusCode.BadRequest
                    it.obj()["error"]!!.jsonPrimitive.content shouldBe "retrieval/concept-signal-too-large"
                }
                client
                    .send(
                        "POST",
                        "/getContext",
                        """{$base,"conceptSignal":{"nodes":[{"kind":"unit","id":$unit,"score":1.0,"distance":0}]}}""",
                    ).let {
                        it.status shouldBe HttpStatusCode.BadRequest
                        it.obj()["error"]!!.jsonPrimitive.content shouldBe "retrieval/concept-signal-invalid"
                    }

                // a proto-JSON printer omits proto3 zero values — an omitted score is 0.0 ...
                val zero = """{"kind":"unit","id":$unit,"score":0.0}"""
                val omitted = """{"kind":"unit","id":$unit}"""
                val withZero =
                    client.send("POST", "/getContext", """{$base,"conceptSignal":{"corroboration":[$zero]}}""")
                withZero.status shouldBe HttpStatusCode.OK
                client.send("POST", "/getContext", """{$base,"conceptSignal":{"corroboration":[$omitted]}}""").let {
                    it.status shouldBe HttpStatusCode.OK
                    it.bodyAsText() shouldBe withZero.bodyAsText()
                }
                // ... and an omitted distance reaches the store's check: the slug, not a bare 400
                client
                    .send(
                        "POST",
                        "/getContext",
                        """{$base,"conceptSignal":{"nodes":[{"kind":"unit","id":$unit,"score":0.5}]}}""",
                    ).let {
                        it.status shouldBe HttpStatusCode.BadRequest
                        it.obj()["error"]!!.jsonPrimitive.content shouldBe "retrieval/concept-signal-invalid"
                    }
            }
            app(c) {
                val r = client.send("POST", "/getContext", """{$base,"conceptIds":["cn.Item"]}""")
                r.status shouldBe HttpStatusCode.OK
                val body = r.obj()
                body["chunks"]!!.jsonArray.size shouldBe 0
                body["messages"]!!.jsonArray.single().jsonObject.let {
                    it["code"]!!.jsonPrimitive.content shouldBe "retrieval/concept-plane-off"
                    it["severity"]!!.jsonPrimitive.content shouldBe "WARNING"
                }
                // the answer, messages and all, is store.proto's ContextResponse (an unknown key fails the strict parser)
                org.tatrman.docwh.store.v1.ContextResponse
                    .newBuilder()
                    .also {
                        com.google.protobuf.util.JsonFormat
                            .parser()
                            .merge(r.bodyAsText(), it)
                    }.build()
                    .messagesList
                    .single()
                    .code shouldBe "retrieval/concept-plane-off"
            }
        }

        test("/getContext: a bad profile is 400, an unregistered reranker 422; v1's top-level k still counts") {
            val c = TestCorpus()
            seed(c)
            app(c) {
                client
                    .send(
                        "POST",
                        "/getContext",
                        """{"notebookId":"A","query":"lamp","profile":{"k":0}}""",
                    ).status shouldBe
                    HttpStatusCode.BadRequest
                client
                    .send(
                        "POST",
                        "/getContext",
                        """{"notebookId":"A","query":"lamp","profile":{"mmr":"maybe"}}""",
                    ).status shouldBe
                    HttpStatusCode.BadRequest
                client
                    .send(
                        "POST",
                        "/getContext",
                        """{"notebookId":"A","query":"lamp","profile":{"rerank":"cross"}}""",
                    ).let {
                        it.status shouldBe HttpStatusCode.UnprocessableEntity
                        it.obj()["error"]!!.jsonPrimitive.content shouldBe "retrieval/rerank-unavailable"
                    }
                client
                    .send(
                        "POST",
                        "/getContext",
                        """{"notebookId":"A","query":"lamp","k":1}""",
                    ).obj()["chunks"]!!
                    .jsonArray.size shouldBe
                    1
                client
                    .send(
                        "POST",
                        "/findSimilar",
                        """{"notebookId":"A","query":"lamp","nodeKinds":["unit"]}""",
                    ).status shouldBe
                    HttpStatusCode.BadRequest
            }
        }

        test(
            "a vector-recall failure: findSimilar answers 503 retrieval/vector-unavailable, never an " +
                "empty 200; getContext on the same store still answers, degraded to graph + keyword",
        ) {
            val c = TestCorpus()
            val (unit, _, _) = seed(c)
            val down =
                object : EmbeddingsPort {
                    override suspend fun embed(texts: List<String>): EmbedResult =
                        throw IllegalStateException("gateway 429: the gateway's body")
                }
            val meters = SimpleMeterRegistry()
            app(c, context = c.contextOf(down, meters = meters)) {
                client.send("POST", "/findSimilar", """{"notebookId":"A","query":"lamp"}""", bearer = null).let {
                    it.status shouldBe HttpStatusCode.ServiceUnavailable
                    val body = it.obj()
                    body["error"]!!.jsonPrimitive.content shouldBe "retrieval/vector-unavailable"
                    // the cause's class, not its message: that may carry the gateway's body
                    body["detail"]!!.jsonPrimitive.content shouldBe "vector recall failed (IllegalStateException)"
                }
                client.send("POST", "/getContext", """{"notebookId":"A","query":"lamp"}""", bearer = null).let {
                    it.status shouldBe HttpStatusCode.OK
                    it
                        .obj()["chunks"]!!
                        .jsonArray
                        .single()
                        .jsonObject["unitId"]!!
                        .jsonPrimitive.long shouldBe unit
                }
            }
            // both are counted: the refusal and the degradation
            meters.counter(ContextService.VECTOR_FAILURES, "reason", "IllegalStateException").count() shouldBe 2.0
        }

        test(
            "a mart's retrievalProfile: set at creation, read back as RetrievalProfileResponse (mmr a string), " +
                "replaced whole; a bad one 400, an unregistered reranker 422 at write time, an unknown mart 404",
        ) {
            val c = TestCorpus()
            app(c) {
                client
                    .send(
                        "POST",
                        "/notebooks",
                        """{"id":"M","displayName":"M","retrievalProfile":{"k":5,"weights":{"graph":0.4}}}""",
                    ).status shouldBe HttpStatusCode.Created
                client.get("/notebooks/M/retrievalProfile").obj() shouldBe
                    Json.parseToJsonElement("""{"profile":{"k":5,"weights":{"graph":0.4}}}""")
                client
                    .send(
                        "PUT",
                        "/notebooks/M/retrievalProfile",
                        """{"chunking":"chunk-sentence","mmr":0.5}""",
                    ).let {
                        it.status shouldBe HttpStatusCode.OK
                        // proto3 JSON of RetrievalProfileResponse: mmr is the proto's string
                        it.obj() shouldBe
                            Json.parseToJsonElement("""{"profile":{"chunking":"chunk-sentence","mmr":"0.5"}}""")
                    }
                client.get("/notebooks/M/retrievalProfile").obj() shouldBe
                    Json.parseToJsonElement("""{"profile":{"chunking":"chunk-sentence","mmr":"0.5"}}""")
                // a reranker nobody registered is refused when written, not on every getContext after
                client.send("PUT", "/notebooks/M/retrievalProfile", """{"rerank":"bge"}""").let {
                    it.status shouldBe HttpStatusCode.UnprocessableEntity
                    it.obj()["error"]!!.jsonPrimitive.content shouldBe "retrieval/rerank-unavailable"
                }
                client
                    .send("POST", "/notebooks", """{"id":"R","displayName":"R","retrievalProfile":{"rerank":"bge"}}""")
                    .status shouldBe HttpStatusCode.UnprocessableEntity
                client.send("PUT", "/notebooks/M/retrievalProfile", """{"rerank":"off","mmr":"off"}""").obj() shouldBe
                    Json.parseToJsonElement("""{"profile":{"mmr":"off","rerank":"off"}}""")
                client.send("PUT", "/notebooks/M/retrievalProfile", """{"k":99}""").status shouldBe
                    HttpStatusCode.BadRequest
                client.send("PUT", "/notebooks/ghost/retrievalProfile", """{"k":3}""").status shouldBe
                    HttpStatusCode.NotFound
            }
        }

        test("the mart writes are the service identity's; a create never replaces a mart") {
            val c = TestCorpus()
            app(c) {
                client
                    .send("POST", "/notebooks", """{"id":"M","displayName":"M","visibilityRoles":["r1"]}""")
                    .status shouldBe HttpStatusCode.Created
                for (bearer in listOf(null, "not-the-token")) {
                    client
                        .send("POST", "/notebooks", """{"id":"N","displayName":"N"}""", bearer = bearer)
                        .let {
                            it.status shouldBe HttpStatusCode.Unauthorized
                            it.obj()["error"]!!.jsonPrimitive.content shouldBe "service_identity_required"
                        }
                    client.send("PUT", "/notebooks/M/retrievalProfile", """{"k":3}""", bearer = bearer).let {
                        it.status shouldBe HttpStatusCode.Unauthorized
                        it.obj()["error"]!!.jsonPrimitive.content shouldBe "service_identity_required"
                    }
                }
                client.get("/notebooks/N").status shouldBe HttpStatusCode.NotFound
                // unchanged: proto3 JSON leaves the empty profile out
                client.get("/notebooks/M/retrievalProfile").obj() shouldBe Json.parseToJsonElement("{}")
                // the memory adapter replaced the mart, owner and roles with it; Postgres answered a 500
                client
                    .send(
                        "POST",
                        "/notebooks",
                        """{"id":"M","displayName":"taken","ownerUserId":"mallory","visibilityRoles":[]}""",
                    ).let {
                        it.status shouldBe HttpStatusCode.Conflict
                        it.obj()["error"]!!.jsonPrimitive.content shouldBe "notebook/exists"
                    }
                client.get("/notebooks/M").obj().let {
                    it["displayName"]!!.jsonPrimitive.content shouldBe "M"
                    it["visibilityRoles"]!!.jsonArray.map { r -> r.jsonPrimitive.content } shouldBe listOf("r1")
                }
            }
            // no token configured: nobody writes a mart
            app(c, configured = "") {
                client.send("POST", "/notebooks", """{"id":"O","displayName":"O"}""").status shouldBe
                    HttpStatusCode.Unauthorized
                client.send("PUT", "/notebooks/M/retrievalProfile", """{"k":3}""").status shouldBe
                    HttpStatusCode.Unauthorized
            }
        }

        test(
            "POST /load/vectors is the service identity's: no bearer, another one, or any bearer with no token configured is 401",
        ) {
            val c = TestCorpus()
            val body = """{"vectors":[]}"""
            app(c) {
                client.send("POST", "/load/vectors", body, bearer = null).status shouldBe HttpStatusCode.Unauthorized
                client.send("POST", "/load/vectors", body, bearer = "not-the-token").status shouldBe
                    HttpStatusCode.Unauthorized
                client.send("POST", "/load/vectors", body).status shouldBe HttpStatusCode.OK
            }
            app(c, configured = "") {
                client.send("POST", "/load/vectors", body).let {
                    it.status shouldBe HttpStatusCode.Unauthorized
                    it.obj()["error"]!!.jsonPrimitive.content shouldBe "service_identity_required"
                }
            }
        }

        test("POST /load/vectors checks dimension, node, model and run, then writes chunk and page vectors in one go") {
            val c = TestCorpus()
            val (_, chunk, _) = seed(c)
            val page =
                c.pageLoad
                    .loadPages(
                        "A",
                        listOf(
                            org.tatrman.docwh.store.service
                                .PageLoad(0, "SUMMARY", "P", "p", emptyList()),
                        ),
                        emptyList(),
                    ).single()
            c.annotationLoad.load("embed/1", RunVisibility.ACTIVE, emptyList())

            fun v(
                kind: String,
                id: Long,
                vector: String = "[1,0,0]",
                run: String = "embed/1",
                model: String = "m",
            ) =
                """{"nodeKind":"$kind","nodeId":$id,"vector":$vector,"modelId":"$model","modelVersion":"1","runId":"$run"}"""

            suspend fun ApplicationTestBuilder.refused(vector: String): String =
                client.send("POST", "/load/vectors", """{"vectors":[$vector]}""").let {
                    it.status shouldBe HttpStatusCode.UnprocessableEntity
                    it.obj()["error"]!!.jsonPrimitive.content
                }
            app(c) {
                refused(v("chunk", chunk, vector = "[1,0]")) shouldBe "vectors/dimension"
                refused(v("chunk", page)) shouldBe "vectors/node"
                refused(v("unit", chunk)) shouldBe "vectors/node"
                refused(v("chunk", chunk, run = "embed/unknown")) shouldBe "run/not-found"
                refused(v("chunk", chunk, model = "")) shouldBe "vectors/model"
                // one bad vector refuses the whole body
                refused("${v("page", page)},${v("chunk", chunk, vector = "[1]")}") shouldBe "vectors/dimension"
                c.vector.embedded(NodeVectorRecord.PAGE, listOf(page)).size shouldBe 0
                // two vectors for one key: refused before anything is written
                refused("${v("page", page)},${v("chunk", chunk)},${v("chunk", chunk, vector = "[0,1,0]")}") shouldBe
                    "vectors/duplicate"
                c.vector.embedded(NodeVectorRecord.PAGE, listOf(page)).size shouldBe 0
                // the same node under another model is another key
                client
                    .send("POST", "/load/vectors", """{"vectors":[${v("chunk", chunk, model = "m2")}]}""")
                    .status shouldBe HttpStatusCode.OK

                val ok =
                    client.send(
                        "POST",
                        "/load/vectors",
                        """{"vectors":[${v("chunk", chunk)},${v("page", page)}]}""",
                    )
                ok.status shouldBe HttpStatusCode.OK
                ok.obj()["upserted"]!!.jsonPrimitive.content shouldBe "2"
            }
            c.vector
                .knn(floatArrayOf(1f, 0f, 0f), "m", "1", 10, NodeVectorRecord.KINDS, null, null)
                .map { it.nodeKind to it.nodeId }
                .toSet() shouldBe setOf("chunk" to chunk, "page" to page)
        }

        test(
            "the page wire docproc's link reads, printed by the routes: findSimilar.json's page hit, then " +
                "page.json's concept page (its conceptRef is compile's)",
        ) {
            val dx = java.io.File(requireNotNull(System.getProperty("dx.fixtures")))

            fun fixture(name: String) = Json.parseToJsonElement(java.io.File(dx, name).readText()).jsonObject
            val similar = fixture("findSimilar.json")
            val read = fixture("page.json")
            val mart =
                similar
                    .getValue("request")
                    .jsonObject
                    .getValue("notebookId")
                    .jsonPrimitive.content
            val c = TestCorpus()
            c.notebook(mart)
            c.mirror("cn.Item")
            val unit =
                c.ingestion
                    .loadTree(
                        mart,
                        NewSource(title = "Sheet"),
                        listOf(
                            NewUnit(-1, null, 0, UnitKind.DOCUMENT, ""),
                            NewUnit(-2, -1, 0, UnitKind.SECTION, "The Aurora Desk Lamp is an item."),
                        ),
                    ).units
                    .single { it.kind == UnitKind.SECTION }
            val page =
                c.pageLoad
                    .loadPages(
                        mart,
                        listOf(
                            org.tatrman.docwh.store.service.PageLoad(
                                0,
                                "CONCEPT",
                                "Item",
                                "A product Hartland sells.",
                                listOf(unit.id),
                                org.tatrman.docwh.store.service
                                    .ConceptRefInput("concept", "cn.Item", "Item", "cn.Item"),
                            ),
                        ),
                        emptyList(),
                    ).single()
            // the sentence and the page at a realistic cosine, exact as a double (21/50), not 1: a
            // findSimilar score is the hit's own cosine, never normalized to the best hit's
            val query =
                similar
                    .getValue("request")
                    .jsonObject
                    .getValue("query")
                    .jsonPrimitive.content
            val vectors =
                mapOf(
                    query to floatArrayOf(1f, 0f, 0f, 0f),
                    "Item\n\nA product Hartland sells." to floatArrayOf(21f, 45f, 5f, 3f),
                )
            val fixed =
                object : EmbeddingsPort {
                    override suspend fun embed(texts: List<String>) =
                        EmbedResult(texts.map { vectors.getValue(it) }, "m", "1", 4)
                }
            kotlinx.coroutines.runBlocking {
                org.tatrman.docwh.store.service
                    .PageEmbeddingService(c.relational, c.annotations, c.vector, fixed, c.tx)
                    .backfillPages()
            }

            fun ids(text: String) =
                Json.parseToJsonElement(text.replace("9001", "$page").replace("[101]", "[${unit.id}]"))

            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    routing {
                        searchRoutes(
                            DocumentQueryService(c.relational, c.fullText, c.notebooks, c.tx),
                            c.contextOf(fixed),
                        )
                        browseRoutes(c.browse, CallerIdentity(token))
                    }
                }
                val hit = client.send("POST", "/findSimilar", similar.getValue("request").toString(), bearer = null)
                hit.status shouldBe HttpStatusCode.OK
                val pageRead =
                    client.get(
                        "/pages/$page?notebookId=" +
                            read
                                .getValue("request")
                                .jsonObject
                                .getValue("notebookId")
                                .jsonPrimitive.content,
                    )
                pageRead.status shouldBe HttpStatusCode.OK
                hit.obj() shouldBe ids(similar.getValue("response").toString())
                hit.obj().containsKey("messages") shouldBe false
                // the clock aside (the memory profile stamps no updatedAt; Postgres's has the fixture's form)
                JsonObject(pageRead.obj() - "updatedAt") shouldBe
                    JsonObject(ids(read.getValue("response").toString()).jsonObject - "updatedAt")
            }
        }

        test("POST /admin/backfillLemmas is the service identity's, and 409 lemmas/nlp-unavailable without nlp") {
            val c = TestCorpus()
            app(c) {
                client.send("POST", "/admin/backfillLemmas", "{}", bearer = null).status shouldBe
                    HttpStatusCode.Unauthorized
                client.send("POST", "/admin/backfillLemmas", """{"limit":10}""").let {
                    it.status shouldBe HttpStatusCode.Conflict
                    it.obj()["error"]!!.jsonPrimitive.content shouldBe "lemmas/nlp-unavailable"
                }
            }
        }
    })
