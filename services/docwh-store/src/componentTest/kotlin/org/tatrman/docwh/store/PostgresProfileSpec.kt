// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store

import com.google.protobuf.util.JsonFormat
import com.typesafe.config.ConfigFactory
import io.kotest.core.annotation.Tags
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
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
import io.ktor.server.testing.testApplication
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.tatrman.docwh.store.adapters.DocwhImageGate
import org.tatrman.docwh.store.adapters.DocwhPg
import org.tatrman.docwh.store.adapters.graph.GraphConcept
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.corpus.ConceptRecord
import org.tatrman.docwh.store.corpus.ConceptStatus
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.embeddings.EmbedResult
import org.tatrman.docwh.store.embeddings.EmbeddingsPort
import org.tatrman.docwh.store.http.LoadVectorsRequestDto
import org.tatrman.docwh.store.http.NodeVectorDto
import org.tatrman.docwh.store.v1.Annotation as AnnotationProto
import org.tatrman.docwh.store.v1.LoadAnnotationsRequest
import org.tatrman.docwh.store.v1.RunVisibility as RunVisibilityProto
import org.tatrman.docwh.store.v1.Span
import org.tatrman.dx.protocol.DxJson

/**
 * The postgres profile end to end, through the routes `main` serves (`CorpusServices` + `apiModule`) on the
 * `docwh-postgres` image: two v2 tree loads (the v1 body is 410), annotations load and list by mart, chunk
 * vectors load through `/load/vectors` (the pipeline's embed sink) under a recorded embed run, and `/query` +
 * `/getContext` read the migrated planes. The point is the transaction boundary: every
 * read of the postgres profile runs in a transaction (Exposed refuses a statement outside one), which the memory
 * profile cannot show. The embeddings egress is a fake 1536-dimensional one (the V3 vector width). The DX writes send
 * the service bearer; so do the `/notebooks` writes.
 */
@ApplyExtension(DocwhImageGate::class)
@Tags("component")
class PostgresProfileSpec :
    FunSpec({
        val pg = DocwhPg.container()
        val dx = File(checkNotNull(System.getProperty("dx.fixtures")) { "Missing Store component fixture directory" })
        lateinit var services: CorpusServices
        lateinit var stores: CorpusStores

        // one dimension per text: the same text embeds to the same vector, cosine 1
        val embeddings =
            object : EmbeddingsPort {
                override suspend fun embed(texts: List<String>): EmbedResult =
                    EmbedResult(
                        texts.map { t ->
                            FloatArray(1536).also { it[Math.floorMod(t.hashCode(), 1536)] = 1f }
                        },
                        "fake",
                        "1",
                        1536,
                    )
            }

        beforeSpec {
            pg.start()
            DocwhPg.provision(pg)
            val config =
                ConfigFactory
                    .parseString(
                        """
                        docwh.store.storage.profile = postgres
                        docwh.store.db.url = "${DocwhPg.url(pg, DocwhPg.APP_DB)}"
                        docwh.store.db.user = ${DocwhPg.APP_ROLE}
                        docwh.store.db.password = ${DocwhPg.APP_ROLE}
                        docwh.store.service-token = svc
                        """.trimIndent(),
                    ).withFallback(ConfigFactory.load())
            val s = CorpusStores.fromConfig(config)
            stores =
                CorpusStores(
                    s.relational,
                    s.annotations,
                    s.fullText,
                    s.notebooks,
                    s.graph,
                    s.vector,
                    embeddings,
                    s.embedConfig,
                    s.transactor,
                    s.profile,
                    s.concepts,
                )
            services = CorpusServices.of(stores, config)
        }
        afterSpec { pg.stop() }

        suspend fun HttpClient.postJson(
            path: String,
            body: String,
            bearer: String? = "svc",
        ): HttpResponse =
            post(path) {
                contentType(ContentType.Application.Json)
                bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") }
                setBody(body)
            }

        suspend fun HttpResponse.obj(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

        fun JsonObject.list(key: String) = this[key]?.jsonArray.orEmpty()

        test("load, annotate, embed and retrieve through the postgres profile's routes") {
            testApplication {
                application { apiModule(services) }
                // a mart write takes the service bearer; a create never replaces a mart
                client.postJson("/notebooks", """{"id":"A","displayName":"Mart A"}""", bearer = null).status shouldBe
                    HttpStatusCode.Unauthorized
                client.postJson("/notebooks", """{"id":"A","displayName":"Mart A"}""").status shouldBe
                    HttpStatusCode.Created
                client.postJson("/notebooks", """{"id":"B","displayName":"Mart B"}""").status shouldBe
                    HttpStatusCode.Created
                client.postJson("/notebooks", """{"id":"A","displayName":"taken","visibilityRoles":["x"]}""").let {
                    it.status shouldBe HttpStatusCode.Conflict
                    it.obj()["error"]!!.jsonPrimitive.content shouldBe "notebook/exists"
                }

                // v2 tree into A
                val req =
                    Json
                        .parseToJsonElement(
                            File(dx, "loadSource.json").readText(),
                        ).jsonObject
                        .getValue("request")
                        .jsonObject
                val v2 =
                    client.postJson(
                        "/load/source",
                        JsonObject(req + ("notebookId" to JsonPrimitive("A"))).toString(),
                    )
                v2.status shouldBe HttpStatusCode.Created
                val v2Body = v2.obj()
                val section =
                    v2Body
                        .getValue("unitIds")
                        .jsonObject
                        .getValue("-2")
                        .jsonPrimitive.long
                val v2Source = v2Body.getValue("sourceId").jsonPrimitive.long

                // the v1 body is 410: a second v2 tree into A, its Chunk[chunk-recursive] run, and the
                // chunks' vectors under a recorded embed run, as docwh-pipeline's embed-chunks family writes them
                client
                    .postJson("/load/source", """{"notebookId":"A","title":"Doc","parts":["alpha"]}""", bearer = null)
                    .status shouldBe HttpStatusCode.Gone
                val parts = listOf("alpha synergy", "beta context")
                val tree =
                    """{"notebookId":"A","source":{"title":"Doc","mimeType":"text/plain"},"units":[""" +
                        """{"id":-1,"kind":"DOCUMENT"},""" +
                        parts
                            .mapIndexed { i, text ->
                                """{"id":${-2 - i},"parentId":-1,"idx":${i + 1},"kind":"SECTION","contentText":"$text"}"""
                            }.joinToString(",") + "]}"
                val doc = client.postJson("/load/source", tree).obj()
                val docSource = doc.getValue("sourceId").jsonPrimitive.long
                val docSections =
                    parts.indices.map {
                        doc
                            .getValue("unitIds")
                            .jsonObject
                            .getValue("${-2 - it}")
                            .jsonPrimitive.long
                    }
                val chunkRun =
                    """{"runId":"chunk-recursive/1","visibility":"ACTIVE","annotations":[""" +
                        docSections.zip(parts).joinToString(",") { (unit, text) ->
                            """{"unitId":$unit,"spans":[{"unitId":$unit,"start":0,"end":${text.length}}],""" +
                                """"type":"Chunk","producer":"chunk-recursive",""" +
                                """"payloadJson":"{\"strategy\":\"recursive\",\"paramsHash\":\"sha256:x\",""" +
                                """\"ordinal\":0,\"tokenCount\":2}"}"""
                        } + "]}"
                val chunks =
                    client
                        .postJson("/load/annotations", chunkRun)
                        .obj()
                        .list("ids")
                        .map { it.jsonPrimitive.long }
                // the embed run is recorded first (an empty load, as the embed family's contract asks)
                client
                    .postJson(
                        "/load/annotations",
                        """{"runId":"embed-chunks/1","visibility":"ACTIVE","annotations":[]}""",
                    ).status shouldBe HttpStatusCode.Created
                val vectors =
                    chunks.zip(parts).map { (chunk, text) ->
                        val embedded = embeddings.embed(listOf(text))
                        NodeVectorDto(
                            "chunk",
                            chunk,
                            embedded.vectors.single().toList(),
                            embedded.modelId,
                            embedded.modelVersion,
                            "embed-chunks/1",
                        )
                    }
                client
                    .postJson(
                        "/load/vectors",
                        DxJson.encodeToString(LoadVectorsRequestDto.serializer(), LoadVectorsRequestDto(vectors)),
                    ).obj()
                    .getValue("upserted")
                    .jsonPrimitive.int shouldBe 2

                // the reads that ran outside a transaction previously
                client.get("/notebooks/A").status shouldBe HttpStatusCode.OK
                client.postJson("/query", """{"notebookId":"A","text":"synergy"}""").let {
                    it.status shouldBe HttpStatusCode.OK
                    Json.parseToJsonElement(it.bodyAsText()).jsonArray.shouldNotBeEmpty()
                }
                client.postJson("/getContext", """{"notebookId":"A","query":"alpha synergy"}""").let {
                    it.status shouldBe HttpStatusCode.OK
                    val ctx = it.obj()
                    ctx.getValue("grounded").jsonPrimitive.boolean shouldBe true
                    ctx.getValue("chunks").jsonArray.shouldNotBeEmpty()
                }
                client
                    .get("/sources/$docSource?notebookId=A")
                    .obj()
                    .getValue("units")
                    .jsonArray.size shouldBe 3

                // annotations: load (CANDIDATE), promote, list by mart
                val load =
                    File(dx, "loadAnnotations.json")
                        .readText()
                        .let {
                            Json
                                .parseToJsonElement(it)
                                .jsonObject
                                .getValue("request")
                                .toString()
                        }.replace("101", "$section")
                client.postJson("/load/annotations", load, bearer = null).status shouldBe HttpStatusCode.Unauthorized
                client.postJson("/load/annotations", load).status shouldBe HttpStatusCode.Created

                // What jsonb or the strict parse would refuse is a 422 here too, never a 500
                fun bad(payloadJson: String) =
                    """{"runId":"bad/1","visibility":"CANDIDATE","annotations":[{"unitId":$section,""" +
                        """"type":"Mention","payloadJson":$payloadJson,"producer":"p",""" +
                        """"spans":[{"unitId":$section,"start":0,"end":1}]}]}"""
                for (payload in listOf(""""{\"surface\":\"x\"} trailing"""", """"{\"surface\":\"x\\u0000\"}"""")) {
                    client.postJson("/load/annotations", bad(payload)).let {
                        it.status shouldBe HttpStatusCode.UnprocessableEntity
                        it
                            .obj()
                            .getValue("error")
                            .jsonPrimitive.content shouldBe "annotation/schema"
                    }
                }
                client.postJson("/load/supersede", """{"newRunId":"step-1/1"}""").status shouldBe HttpStatusCode.OK
                client
                    .get("/annotations?notebookId=A&unitId=$section")
                    .obj()
                    .list("annotations")
                    .size shouldBe 3
                client
                    .get(
                        "/annotations?notebookId=A&unitId=$section&types=Mention&pageSize=1",
                    ).obj()
                    .getValue("nextPageToken")
                    .jsonPrimitive.content
                    .isNotEmpty() shouldBe
                    true
                client.get("/annotations?notebookId=B&unitId=$section").status shouldBe HttpStatusCode.NotFound
                client
                    .get("/annotations?unitId=$section") {
                        header(HttpHeaders.Authorization, "Bearer svc")
                    }.obj()
                    .list("annotations")
                    .size shouldBe
                    3

                // the tree and the document's versions
                client.get("/units/$section?notebookId=A").status shouldBe HttpStatusCode.OK
                client.get("/units/$section?notebookId=B").status shouldBe HttpStatusCode.NotFound
                client
                    .get("/sources/$v2Source/units?notebookId=A")
                    .obj()
                    .list("units")
                    .size shouldBe 2
                client
                    .get(
                        "/sources?documentId=hartland-review-000123&notebookId=A",
                    ).obj()
                    .list("sources")
                    .size shouldBe
                    1
                // the service identity reads each source's mart from notebook_members (the Exposed adapter)
                client
                    .get("/sources?documentId=hartland-review-000123") {
                        header(HttpHeaders.Authorization, "Bearer svc")
                    }.obj()
                    .list("sources")
                    .map { it.jsonObject["notebookId"]?.jsonPrimitive?.content }
                    .toSet() shouldBe setOf("A")

                // lemmas, once per (run, unit)
                val lemmas =
                    File(dx, "loadLemmas.json")
                        .readText()
                        .let {
                            Json
                                .parseToJsonElement(it)
                                .jsonObject
                                .getValue("request")
                                .toString()
                        }.replace("101", "$section")
                client.postJson("/load/lemmas", lemmas).bodyAsText() shouldBe """{"updated":1}"""
                client.postJson("/load/lemmas", lemmas).bodyAsText() shouldBe """{"skipped":1}"""

                // jsonb's numeric range bounds both profiles, and its edges read back as in memory
                client
                    .postJson(
                        "/load/types",
                        """{"version":"r1","types":[{"key":"Open","tier":"MODEL","schemaJson":"{}",""" +
                            """"unitLevel":"section","feedsRecords":false}]}""",
                    ).status shouldBe HttpStatusCode.OK

                fun open(
                    runId: String,
                    vararg payloads: String,
                ) = """{"runId":"$runId","visibility":"CANDIDATE","annotations":[""" +
                    payloads.joinToString(",") {
                        """{"unitId":$section,"type":"Open","payloadJson":${JsonPrimitive(it)},"producer":"p",""" +
                            """"spans":[{"unitId":$section,"start":0,"end":1}]}"""
                    } + "]}"
                for (payload in listOf("""{"x":1e200000}""", """{"x":1e131072}""", """{"x":1e-16384}""")) {
                    client.postJson("/load/annotations", open("r1/bad", payload)).let {
                        it.status shouldBe HttpStatusCode.UnprocessableEntity
                        it
                            .obj()
                            .getValue("error")
                            .jsonPrimitive.content shouldBe "annotation/schema"
                    }
                }
                client
                    .postJson(
                        "/load/annotations",
                        open("r1/ok", """{"x":1e1000}""", """{"x":1e131071}""", """{"x":1e-16383}"""),
                    ).status shouldBe HttpStatusCode.Created
                client.postJson("/load/supersede", """{"newRunId":"r1/ok"}""").status shouldBe HttpStatusCode.OK
                client
                    .get("/annotations?notebookId=A&unitId=$section&types=Open")
                    .obj()
                    .list("annotations")
                    .map {
                        it.jsonObject
                            .getValue("payloadJson")
                            .jsonPrimitive.content
                    }.sortedBy { it.length } shouldBe
                    listOf(
                        """{"x":1${"0".repeat(1000)}}""",
                        """{"x":0.${"0".repeat(16382)}1}""",
                        """{"x":1${"0".repeat(131071)}}""",
                    )

                // a mirrored concept, MENTIONS at load, the browse routes and migrateGraph, on the
                // adjacency arm of the postgres profile (every read in a transaction; migrateGraph reaches AGE
                // from a pool without the AGE arm's preamble)
                stores.transactor.inTransaction {
                    stores.concepts.upsert(
                        listOf(
                            ConceptRecord("cn.Review", "event", mapOf("en" to "review"), ConceptStatus.PROMOTED, "s1"),
                        ),
                    )
                    stores.graph.upsertConcept(
                        GraphConcept("cn.Review", "event", mapOf("en" to "review"), "PROMOTED", "s1"),
                    )
                }
                client
                    .postJson(
                        "/load/annotations",
                        """{"runId":"s12/1","visibility":"ACTIVE","annotations":[{"unitId":$section,""" +
                            """"type":"Mention","payloadJson":"{\"concept\":\"cn.Review\",\"surface\":\"x\"}",""" +
                            """"producer":"p",""" +
                            """"spans":[{"unitId":$section,"start":0,"end":1}]}]}""",
                    ).obj()
                    .getValue("mentionsLinked")
                    .jsonPrimitive.content shouldBe "1"
                client.get("/concepts/cn.Review").status shouldBe HttpStatusCode.OK

                fun reached(mart: String) =
                    """{"fromQname":"cn.Review","notebookId":"$mart","edges":["MENTIONS"],"hops":1}"""
                client
                    .postJson("/traverse", reached("A"))
                    .obj()
                    .list("nodes")
                    .map {
                        it.jsonObject
                            .getValue("id")
                            .jsonPrimitive.long
                    } shouldBe listOf(section)
                client.postJson("/traverse", reached("B")).obj().list("nodes") shouldBe emptyList()
                client.postJson("/admin/migrateGraph?to=age", "", bearer = null).status shouldBe
                    HttpStatusCode.Unauthorized
                // `to` is required, and the live arm (adjacency here) is never a copy's target
                client.postJson("/admin/migrateGraph", "").status shouldBe HttpStatusCode.BadRequest
                client.postJson("/admin/migrateGraph?to=adjacency", "").let {
                    it.status shouldBe HttpStatusCode.Conflict
                    it
                        .obj()
                        .getValue("error")
                        .jsonPrimitive.content shouldBe "graph/migrate-into-live"
                }
                client.postJson("/admin/migrateGraph?to=age", "").let {
                    it.status shouldBe HttpStatusCode.OK
                    it
                        .obj()
                        .getValue("edges")
                        .jsonPrimitive.long shouldBeGreaterThan 0L
                }
            }
        }

        test("unit titles on Postgres are the memory profile's — the text trimmed before it is cut") {
            val units =
                stores.transactor.inTransaction {
                    val s = stores.relational.insertSource(NewSource(title = "Tituly"))
                    UnitTitleCases.insert(stores.relational, s.id)
                }
            testApplication {
                application { apiModule(services) }
                units.forEach { (id, title) ->
                    client
                        .postJson("/traverse", """{"fromNodeId":$id,"hops":1}""")
                        .obj()
                        .getValue("start")
                        .jsonObject
                        .getValue("title")
                        .jsonPrimitive.content shouldBe title
                }
            }
        }

        test("lineage (f): derived_from_local through POST /load/annotations, the body from the proto stub") {
            val unit =
                stores.transactor.inTransaction {
                    val s = stores.relational.insertSource(NewSource(title = "Rozhodnutí"))
                    stores.relational
                        .insertUnits(
                            s.id,
                            listOf(
                                NewUnit(-1, null, 0, UnitKind.DOCUMENT, ""),
                                NewUnit(-2, -1, 1, UnitKind.SECTION, "Voltaic sluchátka"),
                            ),
                        )[1]
                        .id
                }

            fun annotation(
                type: String,
                payload: String,
                vararg local: Int,
            ) = AnnotationProto
                .newBuilder()
                .setUnitId(unit)
                .setType(type)
                .setPayloadJson(payload)
                .setProducer("decide")
                .addAllDerivedFromLocal(local.toList())
                .apply {
                    if (type == "Mention") {
                        addSpans(
                            Span
                                .newBuilder()
                                .setUnitId(unit)
                                .setStart(0)
                                .setEnd(7),
                        )
                    }
                }.build()

            fun request(
                runId: String,
                vararg annotations: AnnotationProto,
            ): String =
                JsonFormat.printer().print(
                    LoadAnnotationsRequest
                        .newBuilder()
                        .setRunId(runId)
                        .setVisibility(RunVisibilityProto.ACTIVE)
                        .addAllAnnotations(annotations.toList())
                        .build(),
                )
            val mention = annotation("Mention", """{"surface":"Voltaic"}""")
            val decision = annotation("Decision", """{"decider":"link-pick","score":0.9,"factors":{}}""", 0)
            val derived = annotation("Mention", """{"surface":"Voltaic"}""", 0, 1)
            testApplication {
                application { apiModule(services) }
                val loaded = client.postJson("/load/annotations", request("decide/pg-1", mention, decision, derived))
                loaded.status shouldBe HttpStatusCode.Created
                val ids = loaded.obj().list("ids").map { it.jsonPrimitive.long }
                ids.size shouldBe 3
                stores.transactor.inTransaction {
                    stores.annotations.get(ids[1])!!.derivedFrom shouldBe listOf(ids[0])
                    stores.annotations.get(ids[2])!!.derivedFrom shouldBe listOf(ids[0], ids[1])
                }
                // a forward index refuses the whole request; nothing of the run is written
                client
                    .postJson(
                        "/load/annotations",
                        request("decide/pg-2", annotation("Mention", """{"surface":"Voltaic"}""", 1), decision),
                    ).let {
                        it.status shouldBe HttpStatusCode.UnprocessableEntity
                        it
                            .obj()
                            .getValue("error")
                            .jsonPrimitive.content shouldBe "annotation/lineage"
                    }
                stores.transactor.inTransaction { stores.annotations.runState("decide/pg-2") } shouldBe null
                // idempotent by run: a redelivery answers the first ids
                client
                    .postJson("/load/annotations", request("decide/pg-1", mention, decision, derived))
                    .obj()
                    .list("ids")
                    .map { it.jsonPrimitive.long } shouldBe ids
            }
        }
    })
