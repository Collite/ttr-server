// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import com.google.protobuf.util.JsonFormat
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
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
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.corpus.RunState
import org.tatrman.docwh.store.embeddings.EmbedResult
import org.tatrman.docwh.store.embeddings.EmbeddingsPort
import org.tatrman.docwh.store.service.PageEmbeddingService
import org.tatrman.docwh.store.service.PageLoad
import org.tatrman.docwh.store.v1.BackfillEmbeddingsResponse
import org.tatrman.docwh.store.v1.SupersedeRunResponse
import org.tatrman.docwh.store.v1.UnitSummary
import org.tatrman.dx.protocol.DxJson
import java.io.File

/**
 * The load surface v2 and the read surface in-process on the memory profile: the v2 tree load
 * and its local ids, the v1 bodies 410, `/load/annotations` +
 * `/annotations` paged and filtered, `/load/supersede`, `/load/lemmas`, `/load/types`; mart scope (outside = 404, an
 * OBO caller without a mart = 400, the service identity across marts); the DX writes are the service identity's
 *, so every write here sends its bearer unless a case says otherwise.
 */
class UnitRoutesSpec :
    FunSpec({
        val dx = File(requireNotNull(System.getProperty("dx.fixtures")))
        val pack = File(requireNotNull(System.getProperty("dx.pack.dir")))
        val serviceToken = "svc-token-for-tests"

        fun app(
            c: TestCorpus,
            token: String = serviceToken,
            embeddings: EmbeddingsPort = oneHot,
            block: suspend ApplicationTestBuilder.() -> Unit,
        ) = testApplication {
            application {
                install(ContentNegotiation) { json() }
                routing {
                    searchRoutes(
                        org.tatrman.docwh.store.service.DocumentQueryService(
                            c.relational,
                            c.fullText,
                            c.notebooks,
                            c.tx,
                        ),
                        noContext(c),
                    )
                    loadRoutes(
                        c.ingestion,
                        c.pageLoad,
                        CallerIdentity(token),
                    )
                    dxLoadRoutes(c.annotationLoad, c.ingestion, CallerIdentity(token))
                    unitRoutes(c.reads, CallerIdentity(token))
                    runStateRoutes(c.annotationLoad, CallerIdentity(token))
                    adminRoutes(
                        PageEmbeddingService(c.relational, c.annotations, c.vector, embeddings, c.tx),
                        CallerIdentity(token),
                    )
                }
            }
            block()
        }

        suspend fun HttpClient.postJson(
            path: String,
            body: String,
            bearer: String? = serviceToken,
        ): HttpResponse =
            post(path) {
                contentType(ContentType.Application.Json)
                bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") }
                setBody(body)
            }

        suspend fun HttpResponse.obj(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

        // the DX JSON rule: an empty list is absent
        fun JsonObject.list(key: String) = this[key]?.jsonArray.orEmpty()

        // the fixture's v2 body, with the corpus's notebook
        fun loadSourceBody(notebook: String): String {
            val req =
                Json
                    .parseToJsonElement(
                        File(dx, "loadSource.json").readText(),
                    ).jsonObject
                    .getValue("request")
                    .jsonObject
            return JsonObject(req + ("notebookId" to kotlinx.serialization.json.JsonPrimitive(notebook))).toString()
        }

        /**
         * loadSource.json's request with the source metadata split writes (`SplitKind`: documentId,
         * version, recordedAt, feed, subjectId, lang), built here so the shared peer fixture stays as it is.
         */
        fun splitSourceBody(notebook: String): String {
            val req = Json.parseToJsonElement(loadSourceBody(notebook)).jsonObject
            val metadata =
                buildJsonObject {
                    for ((k, v) in SPLIT_SOURCE_METADATA) putJsonObject(k) { put("single", v) }
                }
            val source = JsonObject(req.getValue("source").jsonObject + ("metadata" to metadata))
            return JsonObject(req + ("source" to source)).toString()
        }

        test("POST /load/source v2 loads the tree and maps each local id; the units read back by mart") {
            val c = TestCorpus()
            c.notebook("hartland-reviews")
            app(c) {
                val r = client.postJson("/load/source", loadSourceBody("hartland-reviews"))
                r.status shouldBe HttpStatusCode.Created
                val body = r.obj()
                val ids = body.getValue("unitIds").jsonObject
                ids.keys shouldBe setOf("-1", "-2")
                val root = ids.getValue("-1").jsonPrimitive.long
                val section = ids.getValue("-2").jsonPrimitive.long
                val sourceId = body.getValue("sourceId").jsonPrimitive.long

                val unit = client.get("/units/$section?notebookId=hartland-reviews")
                unit.status shouldBe HttpStatusCode.OK
                val u = unit.obj().getValue("unit").jsonObject
                u.getValue("parentId").jsonPrimitive.long shouldBe root
                u.getValue("kind").jsonPrimitive.content shouldBe "SECTION"
                u.getValue("contentHash").jsonPrimitive.content shouldBe
                    Json
                        .parseToJsonElement(
                            File(dx, "unit.json").readText(),
                        ).jsonObject
                        .getValue("contentHash")
                        .jsonPrimitive.content
                client.get("/units/$root?notebookId=hartland-reviews").obj().getValue("childIds").jsonArray.map {
                    it.jsonPrimitive.long
                } shouldBe
                    listOf(section)

                // the tree listing has the unitTree.json fixture's shape, ids and the source's clock aside
                fun JsonObject.clockless() =
                    JsonObject(this + ("source" to JsonObject(getValue("source").jsonObject - "createdAt")))
                val tree = client.get("/sources/$sourceId/units?notebookId=hartland-reviews").bodyAsText()
                val expected =
                    File(
                        dx,
                        "unitTree.json",
                    ).readText()
                        .let {
                            Json
                                .parseToJsonElement(it)
                                .jsonObject
                                .getValue("response")
                                .toString()
                        }.replace(":7,", ":$sourceId,")
                        .replace(":100", ":$root")
                        .replace(":101", ":$section")
                Json.parseToJsonElement(tree).jsonObject.clockless() shouldBe
                    Json.parseToJsonElement(expected).jsonObject.clockless()
                Json
                    .parseToJsonElement(
                        client.get("/sources/$sourceId/units?notebookId=hartland-reviews&text=true").bodyAsText(),
                    ).jsonObject
                    .getValue(
                        "units",
                    ).jsonArray[1]
                    .jsonObject
                    .getValue("contentText")
                    .jsonPrimitive.content shouldContain
                    "Voltaic"

                // the document's versions
                val sources = client.get("/sources?documentId=hartland-review-000123&notebookId=hartland-reviews").obj()
                sources.list("sources").map {
                    it.jsonObject
                        .getValue("id")
                        .jsonPrimitive.long
                } shouldBe
                    listOf(sourceId)
                client
                    .get(
                        "/sources?documentId=hartland-review-000123&version=2&notebookId=hartland-reviews",
                    ).obj()
                    .list("sources")
                    .size shouldBe
                    0
            }
        }

        test("a hartland-mini document loads as a tree whose sections hash as the golden ones (NFC + sha256)") {
            val c = TestCorpus()
            c.notebook("hartland-public")
            val golden =
                Json
                    .parseToJsonElement(
                        File(pack, "golden/mini-gold-v1/review-002.cs.json.expected.json").readText(),
                    ).jsonObject
            val sections = golden.getValue("sections").jsonArray.map { it.jsonObject }
            val body =
                buildJsonObject {
                    put("notebookId", "hartland-public")
                    putJsonObject("source") {
                        put("title", "review-002.cs.json")
                        put("mimeType", "application/json")
                    }
                    put(
                        "units",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("id", -1)
                                    put("kind", "DOCUMENT")
                                },
                            )
                            sections.forEachIndexed { i, s ->
                                add(
                                    buildJsonObject {
                                        put("id", -(i + 2))
                                        put("parentId", -1)
                                        put("idx", s.getValue("idx").jsonPrimitive.int)
                                        put("kind", "SECTION")
                                        put("contentText", s.getValue("text").jsonPrimitive.content)
                                    },
                                )
                            }
                        },
                    )
                }
            app(c) {
                val r = client.postJson("/load/source", body.toString())
                r.status shouldBe HttpStatusCode.Created
                val ids = r.obj().getValue("unitIds").jsonObject
                sections.forEachIndexed { i, s ->
                    val unit = c.relational.getUnit(ids.getValue("${-(i + 2)}").jsonPrimitive.long)!!
                    unit.contentHash shouldBe s.getValue("contentHash").jsonPrimitive.content
                }
            }
        }

        test("a v2 tree that breaks the rules is 422 unit/tree; a missing mart 404; no mart 400") {
            val c = TestCorpus()
            c.notebook("nb1")
            app(c) {
                fun tree(second: String) =
                    """{"notebookId":"nb1","source":{"title":"t"},"units":[{"id":-1,"kind":"DOCUMENT"},$second]}"""
                val chunk = tree("""{"id":-2,"parentId":-1,"kind":"CHUNK","contentText":"x"}""")
                client.postJson("/load/source", chunk).let {
                    it.status shouldBe HttpStatusCode.UnprocessableEntity
                    it
                        .obj()
                        .getValue("error")
                        .jsonPrimitive.content shouldBe "unit/tree"
                }
                val orphan = tree("""{"id":-2,"parentId":-9,"kind":"SECTION"}""")
                client.postJson("/load/source", orphan).status shouldBe HttpStatusCode.UnprocessableEntity
                client.postJson("/load/source", loadSourceBody("ghost")).status shouldBe HttpStatusCode.NotFound
                client.postJson("/load/source", loadSourceBody("")).status shouldBe HttpStatusCode.BadRequest
            }
        }

        test("the v1 load bodies are 410 load/v1-retired, bearer or none; the v2 body still loads") {
            val c = TestCorpus()
            c.notebook("feed-mart")
            app(c) {
                // exactly v1 HttpStoreWriteClient's LoadSourceBody, and v1's parse-and-ingest
                val v1 =
                    """{"notebookId":"feed-mart","title":"Doc","mimeType":"text/plain","assetRef":"stage/x",""" +
                        """"parts":["alpha","beta"]}"""
                val ingest = """{"notebookId":"feed-mart","title":"Doc","contentText":"alpha"}"""
                for ((path, body) in listOf("/load/source" to v1, "/documents" to ingest)) {
                    for (bearer in listOf(null, serviceToken)) {
                        client.postJson(path, body, bearer).let {
                            it.status shouldBe HttpStatusCode.Gone
                            val error = it.obj()
                            error.getValue("error").jsonPrimitive.content shouldBe "load/v1-retired"
                            error.getValue("detail").jsonPrimitive.content shouldBe V1_RETIRED_DETAIL
                        }
                    }
                }
                val v2 = client.postJson("/load/source", loadSourceBody("feed-mart"))
                v2.status shouldBe HttpStatusCode.Created
                // nothing landed but the v2 tree: its source is the corpus's first
                v2
                    .obj()
                    .getValue("sourceId")
                    .jsonPrimitive.long shouldBe 1L
            }
        }

        test("a pre-0.11.11 v1 load still reads back: GET /sources/{id} keeps the v1 parts and adds the tree") {
            val c = TestCorpus()
            c.notebook("feed-mart")
            val loaded = c.seedV1("feed-mart", listOf("alpha", "beta"), title = "Doc")
            val partIds = loaded.parts.map { it.id }
            partIds.forEach {
                c.annotations
                    .byUnit(it)
                    .single()
                    .producer shouldBe "legacy-load"
            }
            app(c) {
                val src = client.get("/sources/${loaded.source.id}").obj()
                src.getValue("parts").jsonArray.map {
                    it.jsonObject
                        .getValue("id")
                        .jsonPrimitive.long
                } shouldBe partIds
                src.getValue("units").jsonArray.size shouldBe 3
            }
        }

        test(
            "POST /runs/states is the service identity's (SUPERSEDED shown); GET /annotations takes generationProducers",
        ) {
            val c = TestCorpus()
            c.notebook("hartland-reviews")
            app(c) {
                val section =
                    client
                        .postJson("/load/source", loadSourceBody("hartland-reviews"))
                        .obj()
                        .getValue("unitIds")
                        .jsonObject
                        .getValue("-2")
                        .jsonPrimitive.long

                fun load(
                    runId: String,
                    visibility: String,
                    generation: String? = null,
                ) = """{"runId":"$runId","visibility":"$visibility",""" +
                    (generation?.let { """"generation":"$it",""" } ?: "") +
                    """"annotations":[{"unitId":$section,"spans":[{"unitId":$section,"start":0,"end":3}],""" +
                    """"type":"Chunk","producer":"chunk-recursive",""" +
                    """"payloadJson":"{\"strategy\":\"recursive\",\"paramsHash\":\"sha256:x\",\"ordinal\":0,\"tokenCount\":1}"}]}"""
                client.postJson("/load/annotations", load("live/1", "ACTIVE")).status shouldBe HttpStatusCode.Created
                client.postJson("/load/annotations", load("cand/1", "CANDIDATE", "g1")).status shouldBe
                    HttpStatusCode.Created

                fun ids(query: String) =
                    kotlinx.coroutines.runBlocking {
                        client
                            .get("/annotations?notebookId=hartland-reviews&unitId=$section$query")
                            .obj()
                            .list(
                                "annotations",
                            ).map {
                                it.jsonObject
                                    .getValue("runId")
                                    .jsonPrimitive.content
                            }
                    }
                ids("&generation=g1") shouldBe listOf("live/1", "cand/1")
                ids("&generation=g1&generationProducers=chunk-recursive") shouldBe listOf("cand/1")

                client.postJson("/runs/states", """{"runIds":["live/1"]}""", bearer = null).status shouldBe
                    HttpStatusCode.Unauthorized
                client.postJson("/load/supersede", """{"oldRunId":"live/1","newRunId":"cand/1"}""").status shouldBe
                    HttpStatusCode.OK
                val states = client.postJson("/runs/states", """{"runIds":["live/1","cand/1","nope/1"]}""")
                states.status shouldBe HttpStatusCode.OK
                states.obj().list("runs").map {
                    val o = it.jsonObject
                    Triple(
                        o.getValue("runId").jsonPrimitive.content,
                        o.getValue("state").jsonPrimitive.content,
                        o["generation"]?.jsonPrimitive?.content,
                    )
                } shouldBe listOf(Triple("live/1", "SUPERSEDED", null), Triple("cand/1", "ACTIVE", "g1"))
                // The answer is store.proto's GetRunStatesResponse (an unknown key fails the strict parser)
                org.tatrman.docwh.store.v1.GetRunStatesResponse
                    .newBuilder()
                    .also { JsonFormat.parser().merge(states.bodyAsText(), it) }
                    .runsCount shouldBe 2
            }
        }

        test(
            "/load/pages takes the LoadPagesRequest the pipeline prints; one step's repeat writes nothing",
        ) {
            val c = TestCorpus()
            c.notebook("hartland-reviews")
            val existing =
                c.pageLoad.loadPages(
                    "hartland-reviews",
                    listOf(
                        org.tatrman.docwh.store.service
                            .PageLoad(0, "SUMMARY", "Older", "o", emptyList()),
                    ),
                    emptyList(),
                )
            // as docwh-pipeline's HttpCorpusPageWriter prints it: store.proto's message, int64s as numbers (ProtoJson)
            val body =
                """{"notebookId":"hartland-reviews","sourceId":1,"loadKey":"p-1.compile.doc","pages":[""" +
                    """{"localId":0,"kind":"ENTITY","title":"Kaufland","contentMd":"# K","derivedFromParts":[5],""" +
                    """"conceptRef":{"entityType":"customer","entityId":"wiki:k","displayLabel":"K"}}],""" +
                    """"links":[{"fromLocalId":0,"edgeKind":"CONTRADICTS","toPageId":${existing.single()}}]}"""
            org.tatrman.docwh.store.v1.LoadPagesRequest
                .newBuilder()
                .also { JsonFormat.parser().merge(body, it) }
                .linksList
                .single()
                .toPageId shouldBe existing.single()
            app(c) {
                val first = client.postJson("/load/pages", body)
                first.status shouldBe HttpStatusCode.Created
                val ids =
                    first
                        .obj()
                        .getValue("pageIds")
                        .jsonArray
                        .map { it.jsonPrimitive.long }
                val again =
                    client
                        .postJson("/load/pages", body)
                        .obj()
                        .getValue("pageIds")
                        .jsonArray
                again.map { it.jsonPrimitive.long } shouldBe ids
                c.notebooks.memberCount("hartland-reviews") shouldBe 1 + 1 // the older page and the one written once
                c.graph
                    .neighbors(
                        org.tatrman.docwh.store.adapters.graph
                            .GraphNodeRef("page", ids.single()),
                        setOf(org.tatrman.docwh.store.adapters.graph.GraphEdgeKind.CONTRADICTS),
                    ).map { it.to.id } shouldBe existing
                client.postJson("/load/pages", """{"pages": 7}""").status shouldBe HttpStatusCode.BadRequest
            }
        }

        test("annotations: load, list by type with paging, get; a page token we never issued is 400") {
            val c = TestCorpus()
            c.notebook("hartland-reviews")
            app(c) {
                val section =
                    client
                        .postJson(
                            "/load/source",
                            loadSourceBody("hartland-reviews"),
                        ).obj()
                        .getValue("unitIds")
                        .jsonObject
                        .getValue("-2")
                        .jsonPrimitive.long
                val req =
                    File(dx, "loadAnnotations.json")
                        .readText()
                        .let {
                            Json
                                .parseToJsonElement(it)
                                .jsonObject
                                .getValue("request")
                                .toString()
                        }.replace("101", "$section")
                val load = client.postJson("/load/annotations", req)
                load.status shouldBe HttpStatusCode.Created
                val ids =
                    load
                        .obj()
                        .getValue("ids")
                        .jsonArray
                        .map { it.jsonPrimitive.long }
                ids.size shouldBe 3
                // the run is CANDIDATE: hidden from the active view until promoted
                client
                    .get(
                        "/annotations?notebookId=hartland-reviews&unitId=$section",
                    ).obj()
                    .list("annotations")
                    .size shouldBe
                    0
                client.postJson("/load/supersede", """{"newRunId":"step-1/1"}""").status shouldBe HttpStatusCode.OK
                c.annotations.runState("step-1/1") shouldBe RunState.ACTIVE

                val mentions =
                    client.get(
                        "/annotations?notebookId=hartland-reviews&unitId=$section&types=Mention&pageSize=1",
                    )
                mentions.status shouldBe HttpStatusCode.OK
                val page1 = mentions.obj()
                page1.list("annotations").size shouldBe 1
                val token = page1.getValue("nextPageToken").jsonPrimitive.content
                val page2 =
                    client
                        .get(
                            "/annotations?notebookId=hartland-reviews&unitId=$section&types=Mention&pageSize=1&pageToken=$token",
                        ).obj()
                page2.list("annotations").size shouldBe 1
                (page2["nextPageToken"] == null) shouldBe true // default-absent on the last page
                client
                    .get(
                        "/annotations?notebookId=hartland-reviews&types=Verdict,Mention",
                    ).obj()
                    .list("annotations")
                    .size shouldBe
                    3
                client
                    .get(
                        "/annotations?notebookId=hartland-reviews&producers=cz-mentions&runId=step-1/1",
                    ).obj()
                    .list("annotations")
                    .size shouldBe
                    3

                val one = client.get("/annotations/${ids[0]}?notebookId=hartland-reviews")
                one.status shouldBe HttpStatusCode.OK
                one
                    .obj()
                    .getValue("type")
                    .jsonPrimitive.content shouldBe "Mention"
                client.get("/annotations?notebookId=hartland-reviews&pageToken=bogus").status shouldBe
                    HttpStatusCode.BadRequest
            }
        }

        test("load refusals carry their slugs: unknown type, schema, span, empty run") {
            val c = TestCorpus()
            c.notebook("nb1")
            app(c) {
                val section =
                    client
                        .postJson(
                            "/load/source",
                            loadSourceBody("nb1"),
                        ).obj()
                        .getValue("unitIds")
                        .jsonObject
                        .getValue("-2")
                        .jsonPrimitive.long

                fun body(
                    type: String,
                    payload: String,
                    end: Int = 3,
                    run: String = "r1",
                ) =
                    """{"runId":"$run","visibility":"ACTIVE","annotations":[{"unitId":$section,"type":"$type","payloadJson":${Json.encodeToString(
                        kotlinx.serialization.serializer<String>(),
                        payload,
                    )},"producer":"p","spans":[{"unitId":$section,"start":0,"end":$end}]}]}"""

                suspend fun slug(b: String): String =
                    client
                        .postJson("/load/annotations", b)
                        .obj()
                        .getValue("error")
                        .jsonPrimitive.content
                slug(body("Mood", "{}")) shouldBe "annotation/unknown-type"
                slug(body("Mention", """{"surface":1}""")) shouldBe "annotation/schema"
                slug(body("Mention", """{"surface":"x"}""", end = 81)) shouldBe "annotation/span"
                client.postJson("/load/annotations", body("Mention", """{"surface":"x"}""", run = "")).status shouldBe
                    HttpStatusCode.BadRequest
                client.postJson("/load/annotations", "{not json").status shouldBe HttpStatusCode.BadRequest
            }
        }

        test(
            "mart scope: outside the mart is 404; an OBO caller without a mart is 400; the service identity reads across marts",
        ) {
            val c = TestCorpus()
            c.notebook("A")
            c.notebook("B")
            app(c) {
                val inB = client.postJson("/load/source", loadSourceBody("B")).obj()
                val section =
                    inB
                        .getValue("unitIds")
                        .jsonObject
                        .getValue("-2")
                        .jsonPrimitive.long
                val sourceId = inB.getValue("sourceId").jsonPrimitive.long
                val id =
                    c.annotationLoad
                        .load(
                            "rb",
                            org.tatrman.dx.protocol.RunVisibility.ACTIVE,
                            listOf(
                                org.tatrman.docwh.store.service.AnnotationInput(
                                    org.tatrman.docwh.store.adapters.annotation.NewAnnotation(
                                        section,
                                        emptyList(),
                                        "Verdict",
                                        """{"rule":"r","ok":true,"message":"m"}""",
                                        "p",
                                    ),
                                ),
                            ),
                        ).ids
                        .single()

                // read from mart A: every way in is a 404 with its slug
                client.get("/units/$section?notebookId=A").let {
                    it.status shouldBe HttpStatusCode.NotFound
                    it
                        .obj()
                        .getValue("error")
                        .jsonPrimitive.content shouldBe "unit/not-found"
                }
                // the same answer as a missing id
                client.get("/units/999999?notebookId=A").status shouldBe HttpStatusCode.NotFound
                client.get("/sources/$sourceId/units?notebookId=A").status shouldBe HttpStatusCode.NotFound
                client.get("/annotations/$id?notebookId=A").status shouldBe HttpStatusCode.NotFound
                client.get("/annotations?notebookId=A&unitId=$section").status shouldBe HttpStatusCode.NotFound
                client
                    .get("/annotations?notebookId=A")
                    .obj()
                    .list("annotations")
                    .size shouldBe 0
                client
                    .get(
                        "/sources?documentId=hartland-review-000123&notebookId=A",
                    ).obj()
                    .list("sources")
                    .size shouldBe
                    0
                client
                    .get("/units/$section?notebookId=ghost")
                    .obj()
                    .getValue("error")
                    .jsonPrimitive.content shouldBe
                    "notebook_not_found"

                // no mart: an OBO caller (any other bearer, or none) is refused; the service identity is not
                client.get("/annotations?unitId=$section").status shouldBe HttpStatusCode.BadRequest
                client
                    .get(
                        "/annotations?unitId=$section",
                    ) { header(HttpHeaders.Authorization, "Bearer someone-else") }
                    .status shouldBe
                    HttpStatusCode.BadRequest
                client
                    .get(
                        "/annotations?unitId=$section",
                    ) { header(HttpHeaders.Authorization, "Bearer $serviceToken") }
                    .let {
                        it.status shouldBe HttpStatusCode.OK
                        it.obj().list("annotations").size shouldBe 1
                    }
                client
                    .get(
                        "/units/$section",
                    ) { header(HttpHeaders.Authorization, "Bearer $serviceToken") }
                    .status shouldBe
                    HttpStatusCode.OK
                client.get("/units/$section?notebookId=B").status shouldBe HttpStatusCode.OK
            }
        }

        test(
            "GET /sources answers each source's mart: listSources.json's shape; a mart caller's own; none or two = absent",
        ) {
            val c = TestCorpus()
            c.notebook("A")
            c.notebook("hartland-reviews")
            app(c) {
                val sourceId =
                    client
                        .postJson("/load/source", loadSourceBody("hartland-reviews"))
                        .obj()
                        .getValue("sourceId")
                        .jsonPrimitive.long
                val asService = "/sources?documentId=hartland-review-000123"

                suspend fun service() =
                    client.get(asService) { header(HttpHeaders.Authorization, "Bearer $serviceToken") }.obj()

                fun JsonObject.mart() =
                    getValue("sources")
                        .jsonArray
                        .single()
                        .jsonObject["notebookId"]
                        ?.jsonPrimitive
                        ?.content

                // the service identity's answer (docproc's call) is the fixture's response, id and clock aside
                // (the memory profile stamps no createdAt; the live wire's has the fixture's form)
                fun JsonObject.clockless(): JsonObject {
                    val sources =
                        getValue("sources").jsonArray.map {
                            JsonObject(it.jsonObject - "createdAt")
                        }
                    return JsonObject(mapOf("sources" to kotlinx.serialization.json.JsonArray(sources)))
                }
                val fixture = Json.parseToJsonElement(File(dx, "listSources.json").readText()).jsonObject
                Json
                    .parseToJsonElement(
                        fixture.getValue("response").toString().replace("\"id\":7,", "\"id\":$sourceId,"),
                    ).jsonObject
                    .clockless() shouldBe service().clockless()
                client.get("$asService&notebookId=hartland-reviews").obj().mart() shouldBe "hartland-reviews"

                // a second SOURCE membership (no route writes one): the service identity gets no mart, never a guess;
                // each mart caller still gets its own
                c.notebooks.addMember("A", org.tatrman.docwh.store.corpus.NodeKind.SOURCE, sourceId)
                service().mart() shouldBe null
                client.get("$asService&notebookId=A").obj().mart() shouldBe "A"
                client.get("$asService&notebookId=hartland-reviews").obj().mart() shouldBe "hartland-reviews"
            }
        }

        test(
            "GET /sources/{id}/units answers its source: the metadata split wrote, its mart as GET /sources has it",
        ) {
            val c = TestCorpus()
            c.notebook("A")
            c.notebook("hartland-reviews")
            app(c) {
                val sourceId =
                    client
                        .postJson("/load/source", splitSourceBody("hartland-reviews"))
                        .obj()
                        .getValue("sourceId")
                        .jsonPrimitive.long

                // mart = null: the service identity (docproc's calls), else a mart caller
                suspend fun read(
                    url: String,
                    mart: String?,
                ) = client
                    .get(if (mart == null) url else "$url${if ('?' in url) '&' else '?'}notebookId=$mart") {
                        if (mart == null) header(HttpHeaders.Authorization, "Bearer $serviceToken")
                    }.obj()

                suspend fun unitsSource(mart: String? = null) =
                    read("/sources/$sourceId/units", mart).getValue("source").jsonObject

                suspend fun listed(mart: String? = null) =
                    read("/sources?documentId=hartland-review-000123", mart)
                        .getValue("sources")
                        .jsonArray
                        .single()
                        .jsonObject

                // docproc's call (the service identity): the source GET /sources answers, the metadata split wrote
                val asService = unitsSource()
                asService shouldBe listed()
                asService.getValue("id").jsonPrimitive.long shouldBe sourceId
                // Every key split wrote, subjectId and recordedAt among them (docproc's consolidate reads
                // them here: a filtered metadata would break it again)
                asService.getValue("metadata").jsonObject.mapValues { (_, v) ->
                    v.jsonObject
                        .getValue("single")
                        .jsonPrimitive.content
                } shouldBe SPLIT_SOURCE_METADATA
                asService.getValue("notebookId").jsonPrimitive.content shouldBe "hartland-reviews"
                unitsSource("hartland-reviews") shouldBe listed("hartland-reviews")

                // a second SOURCE membership: the service identity gets no mart; each mart caller its own
                c.notebooks.addMember("A", org.tatrman.docwh.store.corpus.NodeKind.SOURCE, sourceId)
                unitsSource()["notebookId"] shouldBe null
                unitsSource("A").getValue("notebookId").jsonPrimitive.content shouldBe "A"
            }
        }

        test("a source in no mart answers no mart to the service identity") {
            val c = TestCorpus()
            val src =
                c.relational.insertSource(
                    org.tatrman.docwh.store.adapters.relational.NewSource(
                        assetRef = "a",
                        mimeType = "text/plain",
                        title = "t",
                        metadata =
                            mapOf(
                                "documentId" to
                                    org.tatrman.docwh.store.model
                                        .MetadataSingle("orphan"),
                            ),
                    ),
                )
            app(c) {
                val s =
                    client
                        .get("/sources?documentId=orphan") { header(HttpHeaders.Authorization, "Bearer $serviceToken") }
                        .obj()
                        .getValue("sources")
                        .jsonArray
                        .single()
                        .jsonObject
                s.getValue("id").jsonPrimitive.long shouldBe src.id
                s.containsKey("notebookId") shouldBe false
            }
        }

        test("no service token configured: there is no service identity") {
            val c = TestCorpus()
            c.notebook("A")
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    routing { unitRoutes(c.reads, CallerIdentity("")) }
                }
                client.get("/annotations") { header(HttpHeaders.Authorization, "Bearer ") }.status shouldBe
                    HttpStatusCode.BadRequest
            }
        }

        test(
            "POST /load/lemmas writes lemmas once per (run, unit); POST /load/types refuses a structural type that feeds records",
        ) {
            val c = TestCorpus()
            c.notebook("nb1")
            app(c) {
                val section =
                    client
                        .postJson(
                            "/load/source",
                            loadSourceBody("nb1"),
                        ).obj()
                        .getValue("unitIds")
                        .jsonObject
                        .getValue("-2")
                        .jsonPrimitive.long
                val req =
                    File(dx, "loadLemmas.json")
                        .readText()
                        .let {
                            Json
                                .parseToJsonElement(it)
                                .jsonObject
                                .getValue("request")
                                .toString()
                        }.replace("101", "$section")
                client.postJson("/load/lemmas", req).let {
                    it.status shouldBe HttpStatusCode.OK
                    it.bodyAsText() shouldBe """{"updated":1}"""
                }
                client.postJson("/load/lemmas", req).bodyAsText() shouldBe """{"skipped":1}"""
                c.relational.getUnit(section)!!.contentLemmas shouldContain "pozastavený"

                fun types(tier: String) =
                    """{"version":"p1","types":[{"key":"Mood","tier":"$tier","schemaJson":"{}",""" +
                        """"unitLevel":"section","feedsRecords":true}]}"""
                val feeding = types("STRUCTURAL")
                client.postJson("/load/types", feeding).let {
                    it.status shouldBe HttpStatusCode.UnprocessableEntity
                    it
                        .obj()
                        .getValue("error")
                        .jsonPrimitive.content shouldBe "annotation/registry"
                }
                val ok = types("MODEL")
                client.postJson("/load/types", ok).bodyAsText() shouldBe
                    DxJson.encodeToString(LoadTypesResponseDto.serializer(), LoadTypesResponseDto("p1", 1))
            }
        }

        test(
            "the DX writes need the service bearer (none, a wrong one, or no token configured → 401); admin stays open",
        ) {
            val c = TestCorpus()
            c.notebook("nb1")
            val writes =
                listOf(
                    "/load/source" to loadSourceBody("nb1"),
                    "/load/annotations" to """{"runId":"r/1","visibility":"CANDIDATE","annotations":[]}""",
                    "/load/supersede" to """{"newRunId":"r/1"}""",
                    "/load/lemmas" to """{"runId":"l/1","lemmas":[]}""",
                    "/load/types" to """{"version":"p1","types":[]}""",
                )

            suspend fun ApplicationTestBuilder.refused(bearer: String?) =
                writes.forEach { (path, body) ->
                    client.postJson(path, body, bearer).let {
                        it.status shouldBe HttpStatusCode.Unauthorized
                        it
                            .obj()
                            .getValue("error")
                            .jsonPrimitive.content shouldBe "service_identity_required"
                    }
                }
            app(c) {
                refused(null)
                refused("someone-else")
                // the right bearer: each write answers as it did before the gate (in this order, each one's 2xx)
                writes
                    .map { (path, body) -> client.postJson(path, body).status.value }
                    .all { it in 200..299 } shouldBe true
                // a body the route cannot read is still a 401 first: an unauthenticated caller learns nothing
                client.postJson("/load/annotations", "{not json", bearer = null).status shouldBe
                    HttpStatusCode.Unauthorized

                // the v1 parts body is 410 before the gate; the paid page backfill takes the service
                // identity like the other admin writes
                client
                    .postJson("/load/source", """{"notebookId":"nb1","parts":["alpha"]}""", bearer = null)
                    .status shouldBe HttpStatusCode.Gone
                client.postJson("/admin/backfillEmbeddings", "", bearer = null).status shouldBe
                    HttpStatusCode.Unauthorized
                client.postJson("/admin/backfillEmbeddings", "", bearer = "someone-else").status shouldBe
                    HttpStatusCode.Unauthorized
                client.postJson("/admin/backfillEmbeddings", "").status shouldBe HttpStatusCode.OK
            }
            // no token configured: no bearer is the service, the one that looks right included
            app(TestCorpus().also { it.notebook("nb1") }, token = "") {
                refused(serviceToken)
                refused(null)
                client.postJson("/admin/backfillEmbeddings", "").status shouldBe HttpStatusCode.Unauthorized
            }
        }

        test(
            "the store embeds no chunk — /admin/embedSource is 410 embed/retired, the backfill embeds pages only",
        ) {
            val c = TestCorpus()
            c.notebook("nb1")
            val asked = mutableListOf<String>()
            val recording =
                object : EmbeddingsPort {
                    override suspend fun embed(texts: List<String>): EmbedResult {
                        asked += texts
                        return oneHot.embed(texts)
                    }
                }
            // a pre-0.11.11 v1 load: its section's legacy Chunk is ACTIVE, which the backfill embedded before the pipeline took chunk embedding over
            val sourceId = c.seedV1("nb1", listOf("alpha")).source.id
            c.pageLoad.loadPages("nb1", listOf(PageLoad(0, "SUMMARY", "Page", "body", emptyList())), emptyList())
            app(c, embeddings = recording) {
                // proto BackfillEmbeddingsResponse, its WARNING on every answer
                val strict = JsonFormat.parser() // an unknown key fails

                suspend fun backfill() =
                    BackfillEmbeddingsResponse.newBuilder().also {
                        strict.merge(client.postJson("/admin/backfillEmbeddings", "").bodyAsText(), it)
                    }

                fun warned(r: BackfillEmbeddingsResponse.Builder) =
                    r.messagesList.single().let {
                        it.severity.name shouldBe "WARNING"
                        it.code shouldBe "embed/chunks-not-embedded"
                        it.humanMessage shouldBe CHUNKS_NOT_EMBEDDED
                    }
                backfill().let {
                    it.pagesEmbedded shouldBe 1
                    it.pagesSkipped shouldBe 0
                    warned(it)
                }
                asked shouldBe listOf("Page\n\nbody")
                backfill().let {
                    it.pagesEmbedded shouldBe 0
                    warned(it)
                }
                client.post("/admin/embedSource/$sourceId").let {
                    it.status shouldBe HttpStatusCode.Gone
                    it
                        .obj()
                        .getValue("error")
                        .jsonPrimitive.content shouldBe "embed/retired"
                }
                asked.size shouldBe 1
            }
        }

        test("GET /sources/{id}'s units are proto UnitSummary, and /load/supersede answers SupersedeRunResponse") {
            val c = TestCorpus()
            c.notebook("nb1")
            app(c) {
                val sourceId =
                    client
                        .postJson("/load/source", loadSourceBody("nb1"))
                        .obj()
                        .getValue("sourceId")
                        .jsonPrimitive.long
                val strict = JsonFormat.parser() // an unknown key fails
                val units =
                    client
                        .get("/sources/$sourceId")
                        .obj()
                        .getValue("units")
                        .jsonArray
                units.size shouldBe 2
                val section = UnitSummary.newBuilder().also { strict.merge(units[1].toString(), it) }.build()
                section.kind.name shouldBe "SECTION"
                section.contentText shouldBe c.relational.getUnit(section.id)!!.contentText
                section.contentHash shouldBe c.relational.getUnit(section.id)!!.contentHash

                client.postJson(
                    "/load/annotations",
                    """{"runId":"r/1","visibility":"CANDIDATE","annotations":[]}""",
                )
                client.postJson(
                    "/load/annotations",
                    """{"runId":"r/2","visibility":"CANDIDATE","annotations":[]}""",
                )
                val promoted = client.postJson("/load/supersede", """{"newRunId":"r/1"}""").bodyAsText()
                SupersedeRunResponse
                    .newBuilder()
                    .also { strict.merge(promoted, it) }
                    .build()
                    .let {
                        it.newRunId shouldBe "r/1"
                        it.hasOldRunId() shouldBe false
                    }
                val replaced =
                    client.postJson("/load/supersede", """{"oldRunId":"r/1","newRunId":"r/2"}""").bodyAsText()
                SupersedeRunResponse
                    .newBuilder()
                    .also { strict.merge(replaced, it) }
                    .build()
                    .oldRunId shouldBe "r/1"
            }
        }
    })

/** A context service the route wiring needs but these specs never call. */
private fun noContext(c: TestCorpus) =
    c.contextOf(
        object : org.tatrman.docwh.store.embeddings.EmbeddingsPort {
            override suspend fun embed(texts: List<String>) = error("not in these specs")
        },
    )

/** One dimension per text, so `/admin/backfillEmbeddings` runs without an egress. */
private val oneHot =
    object : EmbeddingsPort {
        override suspend fun embed(texts: List<String>): EmbedResult =
            EmbedResult(
                texts.map { t ->
                    FloatArray(8).also { it[Math.floorMod(t.hashCode(), 8)] = 1f }
                },
                "fake",
                "1",
                8,
            )
    }

/**
 * The six keys split writes on `Source.metadata` (`SplitKind`), as a review's would read. A hand copy: its producer pin
 * is docwh-pipeline's `SplitKindSpec` (the loaded Source.metadata equals the registration's six keys).
 */
private val SPLIT_SOURCE_METADATA =
    mapOf(
        "documentId" to "hartland-review-000123",
        "version" to "1",
        "recordedAt" to "2026-10-05T08:30:00Z",
        "feed" to "reviews",
        "subjectId" to "product:voltaic-headphones",
        "lang" to "cs",
    )
