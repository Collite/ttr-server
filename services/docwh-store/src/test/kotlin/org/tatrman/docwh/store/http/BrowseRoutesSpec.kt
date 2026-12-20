// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import com.google.protobuf.util.JsonFormat
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.UnitTitleCases
import org.tatrman.docwh.store.adapters.annotation.NewAnnotation
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.concepts.ConceptMirror
import org.tatrman.docwh.store.concepts.ConceptSnapshot
import org.tatrman.docwh.store.concepts.ConceptSource
import org.tatrman.docwh.store.concepts.SourcedConcept
import org.tatrman.docwh.store.corpus.NodeKind
import org.tatrman.docwh.store.corpus.SpanRecord
import org.tatrman.docwh.store.insertSections
import org.tatrman.docwh.store.service.AnnotationInput
import org.tatrman.docwh.store.service.BrowseService
import org.tatrman.docwh.store.service.ConceptRefInput
import org.tatrman.docwh.store.service.PageLoad
import org.tatrman.docwh.store.v1.Concept
import org.tatrman.docwh.store.v1.LoadAnnotationsResponse
import org.tatrman.docwh.store.v1.Page
import org.tatrman.docwh.store.v1.Notebook
import org.tatrman.docwh.store.v1.ReachResult
import org.tatrman.docwh.store.TEST_PROFILE
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.service.NotebookService
import org.tatrman.docwh.store.service.ReadScope
import org.tatrman.docwh.store.service.TraverseInput
import org.tatrman.dx.protocol.DxJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import org.tatrman.docwh.store.v1.RefreshConceptsResponse
import org.tatrman.docwh.store.v1.TraverseResult
import org.tatrman.dx.protocol.RunVisibility

/**
 * The browse surface: `GET /pages/{id}`, `POST /traverse`, `GET /concepts/{qname}`, and the
 * graph's admin writes. Two marts mention one concept and each compiled a page about it: every read stays inside its
 * mart (outside = 404, an OBO caller without a mart = 400), and every answer parses strictly as its proto message.
 */
class BrowseRoutesSpec :
    FunSpec({
        // the store's configured concept floor — apart from the default, so the reading cannot pass by echoing it
        val storeFloor = 0.42
        val token = "svc-browse"
        val strict = JsonFormat.parser() // an unknown key fails
        val walkKeys = setOf("nodeCount", "graphHops", "includePages", "conceptFloor")

        class World(
            val c: TestCorpus,
            val unitA: Long,
            val unitB: Long,
            val pageA: Long,
            val pageB: Long,
        )

        fun world(): World {
            val c = TestCorpus()
            c.notebook("A")
            c.notebook("B")
            c.mirror("cn.Review")

            fun unitIn(mart: String): Long {
                val s = c.relational.insertSource(NewSource(title = "Recenze $mart"))
                c.notebooks.addMember(mart, NodeKind.SOURCE, s.id)
                return c.relational
                    .insertSections(s.id, "Sluchátka jsou skvělá, recenze $mart.")
                    .single()
                    .id
            }
            val unitA = unitIn("A")
            val unitB = unitIn("B")
            c.annotationLoad.load(
                "browse/1",
                RunVisibility.ACTIVE,
                listOf(unitA, unitB).map {
                    AnnotationInput(
                        NewAnnotation(
                            it,
                            listOf(SpanRecord(it, 0, 9)),
                            "Mention",
                            """{"concept":"cn.Review","surface":"Sluchátka"}""",
                            "cz-mentions",
                        ),
                    )
                },
            )

            fun pageIn(
                mart: String,
                unit: Long,
            ) = c.pageLoad
                .loadPages(
                    mart,
                    listOf(
                        PageLoad(
                            0,
                            "CONCEPT",
                            "Reviews $mart",
                            "# Reviews",
                            listOf(unit),
                            ConceptRefInput("concept", "cn.Review", "Reviews", "cn.Review"),
                        ),
                    ),
                    emptyList(),
                ).single()
            return World(c, unitA, unitB, pageIn("A", unitA), pageIn("B", unitB))
        }

        fun app(
            c: TestCorpus,
            mirror: ConceptMirror? = null,
            block: suspend ApplicationTestBuilder.() -> Unit,
        ) = testApplication {
            application {
                install(ContentNegotiation) { json() }
                routing {
                    browseRoutes(c.browse, CallerIdentity(token))
                    notebookRoutes(
                        NotebookService(
                            c.notebooks,
                            c.tx,
                            relational = c.relational,
                            retrievalDefaults = TEST_PROFILE,
                            conceptFloor = storeFloor,
                        ),
                        CallerIdentity(token),
                    )
                    graphAdminRoutes(mirror, null, CallerIdentity(token))
                    dxLoadRoutes(c.annotationLoad, c.ingestion, CallerIdentity(token))
                }
            }
            block()
        }

        suspend fun HttpClient.postJson(
            path: String,
            body: String,
            bearer: String? = null,
        ): HttpResponse =
            post(path) {
                contentType(ContentType.Application.Json)
                bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") }
                setBody(body)
            }

        suspend fun HttpResponse.slug() =
            Json
                .parseToJsonElement(bodyAsText())
                .jsonObject["error"]!!
                .jsonPrimitive.content

        suspend fun HttpClient.listNotebooks() =
            get("/notebooks") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }

        test("GET /pages/{id}: the page, its conceptRef and the units it derives from — inside the mart only") {
            val w = world()
            app(w.c) {
                val res = client.get("/pages/${w.pageA}?notebookId=A")
                res.status shouldBe HttpStatusCode.OK
                val page = Page.newBuilder().also { strict.merge(res.bodyAsText(), it) }.build()
                page.id shouldBe w.pageA
                page.kind.name shouldBe "CONCEPT"
                page.title shouldBe "Reviews A"
                page.conceptRef.metadataQname shouldBe "cn.Review"
                page.derivedFromPartsList shouldBe listOf(w.unitA)

                client.get("/pages/${w.pageB}?notebookId=A").let {
                    it.status shouldBe HttpStatusCode.NotFound
                    it.slug() shouldBe "page/not-found"
                }
                client.get("/pages/${w.pageA}?notebookId=Z").slug() shouldBe "notebook_not_found"
                client.get("/pages/${w.pageA}").status shouldBe HttpStatusCode.BadRequest // OBO without a mart
                client
                    .get("/pages/${w.pageB}") { header(HttpHeaders.Authorization, "Bearer $token") }
                    .status shouldBe HttpStatusCode.OK // the service identity reads across marts
            }
        }

        test("POST /traverse from a concept: the mart's mentioning units and pages, never the other mart's") {
            val w = world()
            app(w.c) {
                val res =
                    client.postJson(
                        "/traverse",
                        """{"fromQname":"cn.Review","notebookId":"A","edges":["MENTIONS","ABOUT","DERIVED_FROM"]}""",
                    )
                res.status shouldBe HttpStatusCode.OK
                val result = TraverseResult.newBuilder().also { strict.merge(res.bodyAsText(), it) }.build()
                result.start.qname shouldBe "cn.Review"
                result.start.kind shouldBe "concept"
                result.start.title shouldBe "Review" // its label (TestCorpus.mirror labels it by name)
                result.nodesList.map { it.kind to it.id } shouldContainExactlyInAnyOrder
                    listOf("unit" to w.unitA, "page" to w.pageA)
                result.nodesList.single { it.kind == "page" }.title shouldBe "Reviews A"
                result.nodesList.single { it.kind == "unit" }.title shouldBe "Sluchátka jsou skvělá, recenze A."
                result.edgesList.map {
                    Triple(
                        it.from,
                        it.to,
                        it.kind.name,
                    ) to it.toQname
                } shouldContainExactlyInAnyOrder
                    listOf(
                        Triple(w.unitA, 0L, "MENTIONS") to "cn.Review",
                        Triple(w.pageA, 0L, "ABOUT") to "cn.Review",
                        Triple(w.pageA, w.unitA, "DERIVED_FROM") to "",
                    )
            }
        }

        test("POST /traverse from a node id: a unit outside the mart is a 404; the request is checked") {
            val w = world()
            app(w.c) {
                client
                    .postJson("/traverse", """{"fromNodeId":${w.unitA},"notebookId":"A","hops":1}""")
                    .let { TraverseResult.newBuilder().also { b -> strict.merge(it.bodyAsText(), b) }.build() }
                    .nodesList
                    .map { it.kind } shouldContainExactlyInAnyOrder listOf("concept", "page")
                client.postJson("/traverse", """{"fromNodeId":${w.unitB},"notebookId":"A"}""").let {
                    it.status shouldBe HttpStatusCode.NotFound
                    it.slug() shouldBe "node/not-found"
                }
                client.postJson("/traverse", """{"fromQname":"cn.Nope","notebookId":"A"}""").slug() shouldBe
                    "concept/not-found"
                client
                    .postJson(
                        "/traverse",
                        """{"fromQname":"cn.Review","fromNodeId":1,"notebookId":"A"}""",
                    ).slug() shouldBe
                    "invalid start"
                client.postJson("/traverse", """{"fromQname":"cn.Review","notebookId":"A","hops":4}""").slug() shouldBe
                    "invalid hops"
                client
                    .postJson(
                        "/traverse",
                        """{"fromQname":"cn.Review","notebookId":"A","edges":["NOPE"]}""",
                    ).slug() shouldBe
                    "invalid edge kind"
                client.postJson("/traverse", """{"fromQname":"cn.Review"}""").status shouldBe HttpStatusCode.BadRequest
            }
        }

        test("a walk wider than the endpoint schema allows is a 400, before any query runs") {
            val w = world()
            app(w.c) {
                // from a page over every kind, 3 hops are 4 088 paths
                client.postJson("/traverse", """{"fromNodeId":${w.pageA},"notebookId":"A","hops":3}""").let {
                    it.status shouldBe HttpStatusCode.BadRequest
                    it.slug() shouldBe "traverse/too-wide"
                    it.bodyAsText() shouldContain "4088 graph paths"
                }
                // narrowed to one kind, or to the default 2 hops (282), it runs
                client
                    .postJson(
                        "/traverse",
                        """{"fromNodeId":${w.pageA},"notebookId":"A","hops":3,"edges":["RELATED"]}""",
                    ).status shouldBe HttpStatusCode.OK
                client.postJson("/traverse", """{"fromNodeId":${w.pageA},"notebookId":"A"}""").status shouldBe
                    HttpStatusCode.OK
                // a concept over every kind at 3 hops is 521 paths: under the cap
                client
                    .postJson("/traverse", """{"fromQname":"cn.Review","notebookId":"A","hops":3}""")
                    .let { TraverseResult.newBuilder().also { b -> strict.merge(it.bodyAsText(), b) }.build() }
                    .nodesList
                    .map { it.kind to it.id } shouldContainExactlyInAnyOrder
                    listOf("unit" to w.unitA, "page" to w.pageA)
            }
        }

        test("past 500 nodes the answer is cut, with a message, and lists no edges") {
            val c = TestCorpus()
            c.notebook("A")
            c.mirror("cn.Wide")
            val s = c.relational.insertSource(NewSource(title = "Mnoho"))
            c.notebooks.addMember("A", NodeKind.SOURCE, s.id)
            val units = c.relational.insertSections(s.id, *Array(501) { "Recenze číslo $it." })
            c.annotationLoad.load(
                "browse/wide",
                RunVisibility.ACTIVE,
                units.map {
                    AnnotationInput(
                        NewAnnotation(
                            it.id,
                            listOf(SpanRecord(it.id, 0, 7)),
                            "Mention",
                            """{"concept":"cn.Wide","surface":"Recenze"}""",
                            "cz-mentions",
                        ),
                    )
                },
            )
            app(c) {
                val res =
                    client.postJson(
                        "/traverse",
                        """{"fromQname":"cn.Wide","notebookId":"A","edges":["MENTIONS"],"hops":1}""",
                    )
                res.status shouldBe HttpStatusCode.OK
                val result = TraverseResult.newBuilder().also { strict.merge(res.bodyAsText(), it) }.build()
                result.nodesCount shouldBe BrowseService.MAX_NODES
                // the first 500 by id
                result.nodesList.map { it.id } shouldBe units.map { it.id }.sorted().take(BrowseService.MAX_NODES)
                result.edgesCount shouldBe 0
                result.messagesList.map { it.code } shouldBe
                    listOf("traverse/nodes-truncated", "traverse/edges-omitted")
                result.messagesList.first().humanMessage shouldContain "501 nodes reached"
            }
        }

        test("the cap keeps the nearest — 1-hop units before 2-hop pages, though pages sort first") {
            val c = TestCorpus()
            c.notebook("A")
            c.mirror("cn.Wide")
            val s = c.relational.insertSource(NewSource(title = "Mnoho"))
            c.notebooks.addMember("A", NodeKind.SOURCE, s.id)
            val units = c.relational.insertSections(s.id, *Array(501) { "Recenze číslo $it." })
            c.annotationLoad.load(
                "browse/near",
                RunVisibility.ACTIVE,
                units.map {
                    AnnotationInput(
                        NewAnnotation(
                            it.id,
                            listOf(SpanRecord(it.id, 0, 7)),
                            "Mention",
                            """{"concept":"cn.Wide","surface":"Recenze"}""",
                            "cz-mentions",
                        ),
                    )
                },
            )
            // 20 pages, each DERIVED_FROM one unit: 2 hops from the concept
            c.pageLoad.loadPages(
                "A",
                List(20) { PageLoad(it, "SUMMARY", "Shrnutí $it", "#", listOf(units[it].id), null) },
                emptyList(),
            )
            app(c) {
                val res =
                    client.postJson(
                        "/traverse",
                        """{"fromQname":"cn.Wide","notebookId":"A","edges":["MENTIONS","DERIVED_FROM"],"hops":2}""",
                    )
                res.status shouldBe HttpStatusCode.OK
                val result = TraverseResult.newBuilder().also { strict.merge(res.bodyAsText(), it) }.build()
                result.messagesList.first().humanMessage shouldContain "521 nodes reached"
                // by kind name the 20 pages would come first; by distance the 500 listed are units
                result.nodesList.map { it.kind }.toSet() shouldBe setOf("unit")
                result.nodesList.map { it.id } shouldBe units.map { it.id }.sorted().take(BrowseService.MAX_NODES)
                // What the cap kept by is now on the wire
                result.nodesList.map { it.distance }.toSet() shouldBe setOf(1)
            }
        }

        test("a unit's title is cut from its TRIMMED text — blank lines first never title it \"…\"") {
            val c = TestCorpus()
            val s = c.relational.insertSource(NewSource(title = "Tituly"))
            val units = UnitTitleCases.insert(c.relational, s.id)
            app(c) {
                units.forEach { (id, title) ->
                    val res = client.postJson("/traverse", """{"fromNodeId":$id,"hops":1}""", bearer = token)
                    res.status shouldBe HttpStatusCode.OK
                    TraverseResult
                        .newBuilder()
                        .also { strict.merge(res.bodyAsText(), it) }
                        .build()
                        .start.title shouldBe title
                }
            }
        }

        test("GET /concepts/{qname}: the mirrored concept, model-wide; an unknown qname is a 404") {
            val w = world()
            app(w.c) {
                val res = client.get("/concepts/cn.Review")
                res.status shouldBe HttpStatusCode.OK
                val concept = Concept.newBuilder().also { strict.merge(res.bodyAsText(), it) }.build()
                concept.qname shouldBe "cn.Review"
                concept.status.name shouldBe "CONCEPT_PROMOTED"
                concept.snapshotId shouldBe "snap-test"
                client.get("/concepts/cn.Nope").slug() shouldBe "concept/not-found"
            }
        }

        test("an unknown concept comes back as a ResponseMessage of LoadAnnotationsResponse") {
            val w = world()
            app(w.c) {
                val res =
                    client.postJson(
                        "/load/annotations",
                        """{"runId":"browse/2","visibility":"ACTIVE","annotations":[{"unitId":${w.unitA},""" +
                            """"type":"Mention","payloadJson":"{\"concept\":\"cn.Ghost\",\"surface\":\"x\"}",""" +
                            """"producer":"p",""" +
                            """"spans":[{"unitId":${w.unitA},"start":0,"end":1}]}]}""",
                        bearer = token,
                    )
                res.status shouldBe HttpStatusCode.Created
                val loaded = LoadAnnotationsResponse.newBuilder().also { strict.merge(res.bodyAsText(), it) }.build()
                loaded.mentionsLinked shouldBe 0
                loaded.messagesList.single().code shouldBe "annotation/concept-unknown"
                loaded.messagesList
                    .single()
                    .severity.name shouldBe "WARNING"
            }
        }

        test("the graph admin writes take the service identity; no source / one arm is a 409") {
            val c = TestCorpus()
            val source =
                object : ConceptSource {
                    override suspend fun snapshot(snapshotId: String?) =
                        ConceptSnapshot("snap-a", listOf(SourcedConcept("cn.Review", "event", mapOf("en" to "review"))))
                }
            app(c, c.mirrorOf(source)) {
                client.postJson("/admin/refreshConcepts", "").slug() shouldBe "service_identity_required"
                client.postJson("/admin/migrateGraph", "").slug() shouldBe "service_identity_required"
                // `to` names the standby arm — it has no default
                client.postJson("/admin/migrateGraph", "", bearer = token).let {
                    it.status shouldBe HttpStatusCode.BadRequest
                    it.slug() shouldBe "invalid to"
                }
                val res = client.postJson("/admin/refreshConcepts", "", bearer = token)
                res.status shouldBe HttpStatusCode.OK
                val r = RefreshConceptsResponse.newBuilder().also { strict.merge(res.bodyAsText(), it) }.build()
                r.snapshotId shouldBe "snap-a"
                r.upserted shouldBe 1
                client
                    .postJson("/admin/refreshConcepts", """{"snapshotId":"snap-a"}""", bearer = token)
                    .let { RefreshConceptsResponse.newBuilder().also { b -> strict.merge(it.bodyAsText(), b) }.build() }
                    .unchanged shouldBe true
                client.postJson("/admin/migrateGraph?to=age", "", bearer = token).let {
                    it.status shouldBe HttpStatusCode.Conflict
                    it.slug() shouldBe "graph/migrate-unavailable"
                }
                client.postJson("/admin/migrateGraph?to=neo4j", "", bearer = token).slug() shouldBe "invalid to"
            }
            app(c, null) {
                client.postJson("/admin/refreshConcepts", "", bearer = token).let {
                    it.status shouldBe HttpStatusCode.Conflict
                    it.slug() shouldBe "concepts/no-source"
                }
            }
        }

        test("reach (a): a traverse from a concept over MENTIONS, ABOUT gives each node its least hop count") {
            val w = world()
            app(w.c) {
                // from the unit: the concept at 1, the page ABOUT it at 2; the start itself carries none (0)
                val res =
                    client.postJson(
                        "/traverse",
                        """{"fromNodeId":${w.unitA},"notebookId":"A","edges":["MENTIONS","ABOUT"],"hops":2}""",
                    )
                res.status shouldBe HttpStatusCode.OK
                val fromUnit = TraverseResult.newBuilder().also { strict.merge(res.bodyAsText(), it) }.build()
                fromUnit.nodesList.map { Triple(it.kind, it.id, it.qname) to it.distance } shouldBe
                    listOf(Triple("concept", 0L, "cn.Review") to 1, Triple("page", w.pageA, "") to 2)
                fromUnit.start.distance shouldBe 0
                Json
                    .parseToJsonElement(
                        res.bodyAsText(),
                    ).jsonObject["start"]!!
                    .jsonObject
                    .containsKey("distance") shouldBe
                    false
                // from the concept: the mart's mentioning unit and its page about it, both at 1, nearest first
                val fromConcept =
                    client
                        .postJson(
                            "/traverse",
                            """{"fromQname":"cn.Review","notebookId":"A","edges":["MENTIONS","ABOUT"]}""",
                        ).let { TraverseResult.newBuilder().also { b -> strict.merge(it.bodyAsText(), b) }.build() }
                fromConcept.nodesList.map { Triple(it.kind, it.id, it.distance) } shouldContainExactlyInAnyOrder
                    listOf(Triple("unit", w.unitA, 1), Triple("page", w.pageA, 1))
            }
        }

        test("reach (b): /graph/reach answers per concept what a traverse from it answers, and its direct count") {
            val w = world()
            w.c.mirror("cn.Quiet") // mirrored, mentioned nowhere
            app(w.c) {
                val res =
                    client.postJson(
                        "/graph/reach",
                        """{"notebookId":"A","concepts":["cn.Review","cn.Quiet","cn.Nope","cn.Review"],""" +
                            """"edges":["MENTIONS","ABOUT","DERIVED_FROM"],"hops":2}""",
                    )
                res.status shouldBe HttpStatusCode.OK
                val reach = ReachResult.newBuilder().also { strict.merge(res.bodyAsText(), it) }.build()
                // each concept once, in the order asked
                reach.conceptsList.map { it.concept } shouldBe listOf("cn.Review", "cn.Quiet", "cn.Nope")
                val traversed =
                    client
                        .postJson(
                            "/traverse",
                            """{"fromQname":"cn.Review","notebookId":"A","edges":["MENTIONS","ABOUT","DERIVED_FROM"]}""",
                        ).let { TraverseResult.newBuilder().also { b -> strict.merge(it.bodyAsText(), b) }.build() }
                val review = reach.conceptsList.first()
                review.nodesList.map { listOf(it.kind, it.id, it.qname, it.distance) } shouldBe
                    traversed.nodesList.map { listOf(it.kind, it.id, it.qname, it.distance) }
                review.nodesList.map { it.title }.toSet() shouldBe setOf("") // no titles read
                // the mart's unit and page — never mart B's
                review.directCount shouldBe 2
                reach.conceptsList[1].let {
                    it.nodesCount shouldBe 0
                    it.directCount shouldBe 0
                }
                reach.conceptsList[2].nodesCount shouldBe 0
                reach.messagesList.map { it.code to it.severity.name } shouldBe listOf("concept/not-found" to "WARNING")

                // the request is checked as a traverse's; an OBO caller names its mart
                client
                    .postJson(
                        "/graph/reach",
                        """{"notebookId":"A","concepts":["cn.Review"],"hops":4}""",
                    ).slug() shouldBe
                    "invalid hops"
                client
                    .postJson("/graph/reach", """{"notebookId":"A","concepts":["cn.Review"],"edges":["NEAR"]}""")
                    .slug() shouldBe "invalid edge kind"
                client.postJson("/graph/reach", """{"concepts":["cn.Review"]}""").status shouldBe
                    HttpStatusCode.BadRequest
                client.postJson("/graph/reach", """{"notebookId":"Z","concepts":["cn.Review"]}""").slug() shouldBe
                    "notebook_not_found"
                val many = (0..BrowseService.MAX_REACH_CONCEPTS).joinToString(",") { "\"cn.C$it\"" }
                client.postJson("/graph/reach", """{"notebookId":"A","concepts":[$many]}""").let {
                    it.status shouldBe HttpStatusCode.BadRequest
                    it.slug() shouldBe "graph/too-many-concepts"
                }
                // the service identity walks the whole corpus: both marts' units and pages
                client
                    .postJson(
                        "/graph/reach",
                        """{"concepts":["cn.Review"],"edges":["MENTIONS","ABOUT"]}""",
                        bearer = token,
                    ).let { ReachResult.newBuilder().also { b -> strict.merge(it.bodyAsText(), b) }.build() }
                    .conceptsList
                    .single()
                    .directCount shouldBe 4
            }
        }

        test("reach (b): /graph/reach keeps a concept's nearest 500, says so, and counts its direct ones uncapped") {
            val c = TestCorpus()
            c.notebook("A")
            c.mirror("cn.Wide")
            val s = c.relational.insertSource(NewSource(title = "Mnoho"))
            c.notebooks.addMember("A", NodeKind.SOURCE, s.id)
            val units = c.relational.insertSections(s.id, *Array(501) { "Recenze číslo $it." })
            c.annotationLoad.load(
                "browse/reach-wide",
                RunVisibility.ACTIVE,
                units.map {
                    AnnotationInput(
                        NewAnnotation(
                            it.id,
                            listOf(SpanRecord(it.id, 0, 7)),
                            "Mention",
                            """{"concept":"cn.Wide","surface":"Recenze"}""",
                            "cz-mentions",
                        ),
                    )
                },
            )
            app(c) {
                val body = """{"notebookId":"A","concepts":["cn.Wide"],"edges":["MENTIONS"],"hops":1}"""
                val reach =
                    client
                        .postJson("/graph/reach", body)
                        .let { ReachResult.newBuilder().also { b -> strict.merge(it.bodyAsText(), b) }.build() }
                val wide = reach.conceptsList.single()
                wide.nodesList.map { it.id } shouldBe units.map { it.id }.sorted().take(BrowseService.MAX_NODES)
                wide.directCount shouldBe 501
                reach.messagesList.map { it.code } shouldBe listOf("traverse/nodes-truncated")
                reach.messagesList.single().humanMessage shouldContain "cn.Wide reaches 501 nodes"
            }
        }

        test("reach (b): includePages false fences the pages out of /graph/reach, as the store's walk") {
            val w = world()
            app(w.c) {
                fun reach(includePages: String) =
                    """{"notebookId":"A","concepts":["cn.Review"],"edges":["MENTIONS","ABOUT","DERIVED_FROM"]""" +
                        includePages + "}"

                suspend fun answer(body: String) =
                    client
                        .postJson("/graph/reach", body)
                        .let { ReachResult.newBuilder().also { b -> strict.merge(it.bodyAsText(), b) }.build() }
                // pages on (absent = true, and an explicit true): the page at 1, the walk's N = unit + page
                listOf(reach(""), reach(""","includePages":true""")).forEach { body ->
                    answer(body).let {
                        it.conceptsList
                            .single()
                            .nodesList
                            .map { n -> n.kind to n.id } shouldContainExactlyInAnyOrder
                            listOf("unit" to w.unitA, "page" to w.pageA)
                        it.conceptsList.single().directCount shouldBe 2
                        it.nodeCount shouldBe 2
                    }
                }
                // pages off: no page in the nodes, none in the direct count, none in N
                answer(reach(""","includePages":false""")).let {
                    it.conceptsList
                        .single()
                        .nodesList
                        .map { n -> n.kind to n.id } shouldBe listOf("unit" to w.unitA)
                    it.conceptsList.single().directCount shouldBe 1
                    it.nodeCount shouldBe 1
                    it.hasNodeCount() shouldBe true
                }
                // the service identity's corpus walk: the same fence, no N (the store weighs nothing there)
                client
                    .postJson(
                        "/graph/reach",
                        """{"concepts":["cn.Review"],"edges":["MENTIONS","ABOUT"],"includePages":false}""",
                        bearer = token,
                    ).let { ReachResult.newBuilder().also { b -> strict.merge(it.bodyAsText(), b) }.build() }
                    .let {
                        it.conceptsList
                            .single()
                            .nodesList
                            .map { n -> n.kind }
                            .toSet() shouldBe setOf("unit")
                        it.conceptsList.single().directCount shouldBe 2
                        it.hasNodeCount() shouldBe false
                    }
            }
        }

        test("reach (c): ?reading=walk carries nodeCount, graphHops, includePages and the store's conceptFloor") {
            val w = world()
            w.c.notebooks.setRetrievalProfile("B", """{"graphHops":1,"includePages":false}""")
            app(w.c) {
                val nbA =
                    Notebook
                        .newBuilder()
                        .also {
                            strict.merge(
                                client.get("/notebooks/A?reading=walk").bodyAsText(),
                                it,
                            )
                        }.build()
                nbA.nodeCount shouldBe 2 // unitA + pageA
                nbA.graphHops shouldBe TEST_PROFILE.graphHops // no stored hop count: the default
                nbA.includePages shouldBe true
                nbA.conceptFloor shouldBe storeFloor // the store's configured floor, not a default
                Notebook
                    .newBuilder()
                    .also { strict.merge(client.get("/notebooks/B?reading=walk").bodyAsText(), it) }
                    .build()
                    .let {
                        it.graphHops shouldBe 1 // the mart's own
                        it.includePages shouldBe false
                        it.nodeCount shouldBe 1 // unitB: its page is not weighed when pages are off
                    }
                // without the parameter: the record alone, as before the walk fields were added (the ACL fetch's cost)
                Json
                    .parseToJsonElement(
                        client.get("/notebooks/A").bodyAsText(),
                    ).jsonObject.keys
                    .intersect(walkKeys) shouldBe
                    emptySet()
                client.get("/notebooks/A?reading=all").let {
                    it.status shouldBe HttpStatusCode.BadRequest
                    it.slug() shouldBe "invalid reading"
                }
                // every mart of the list carries its own
                Json
                    .parseToJsonElement(client.listNotebooks().bodyAsText())
                    .jsonArray
                    .associate {
                        it.jsonObject["id"]!!.jsonPrimitive.content to
                            listOf("nodeCount", "graphHops", "includePages").map { k ->
                                it.jsonObject[k]!!.jsonPrimitive.content
                            }
                    }.shouldBe(mapOf("A" to listOf("2", "2", "true"), "B" to listOf("1", "1", "false")))
                client.get("/notebooks/Z?reading=walk").status shouldBe HttpStatusCode.NotFound
                // graphHops 0 (no concept plane) and an empty mart's nodeCount 0 are printed, not dropped
                w.c.notebook("E")
                w.c.notebooks.setRetrievalProfile("E", """{"graphHops":0}""")
                val e = client.get("/notebooks/E?reading=walk").bodyAsText()
                Json.parseToJsonElement(e).jsonObject.let {
                    it["graphHops"]!!.jsonPrimitive.content shouldBe "0"
                    it["nodeCount"]!!.jsonPrimitive.content shouldBe "0"
                }
                Notebook
                    .newBuilder()
                    .also { strict.merge(e, it) }
                    .build()
                    .hasNodeCount() shouldBe true
            }
        }

        test(
            "reach (c): a reading that cannot be computed never fails the route — its fields are left out",
        ) {
            val w = world()
            // stored past the write check: the resolver refuses it
            w.c.notebooks.setRetrievalProfile("B", """{"mmr":"abc"}""")
            app(w.c) {
                client.get("/notebooks/B?reading=walk").let {
                    it.status shouldBe HttpStatusCode.OK
                    val b = Json.parseToJsonElement(it.bodyAsText()).jsonObject
                    b["id"]!!.jsonPrimitive.content shouldBe "B"
                    b.keys.intersect(walkKeys) shouldBe emptySet()
                }
                client.get("/notebooks/B").status shouldBe HttpStatusCode.OK // the ACL fetch never computes it
                client.listNotebooks().let {
                    it.status shouldBe HttpStatusCode.OK
                    val marts =
                        Json.parseToJsonElement(it.bodyAsText()).jsonArray.associateBy { m ->
                            m.jsonObject["id"]!!.jsonPrimitive.content
                        }
                    marts
                        .getValue("B")
                        .jsonObject.keys
                        .intersect(walkKeys) shouldBe emptySet()
                    marts
                        .getValue("A")
                        .jsonObject.keys
                        .containsAll(walkKeys) shouldBe true
                }
            }
        }

        test("reach (d): an older client that ignores the new fields reads the same answer as before") {
            val w = world()
            app(w.c) {
                // the traverse: drop `distance` and it is the answer the pre-G2 store printed (a default is absent)
                val res =
                    client.postJson(
                        "/traverse",
                        """{"fromQname":"cn.Review","notebookId":"A","edges":["MENTIONS","ABOUT","DERIVED_FROM"]}""",
                    )
                val now = Json.parseToJsonElement(res.bodyAsText()).jsonObject
                val nodes = now["nodes"]!!.jsonArray.map { it.jsonObject }
                nodes.forEach { it.keys shouldBe setOf("id", "kind", "title", "distance") }
                val before =
                    w.c.browse
                        .traverse(
                            TraverseInput(
                                null,
                                "cn.Review",
                                setOf(GraphEdgeKind.MENTIONS, GraphEdgeKind.ABOUT, GraphEdgeKind.DERIVED_FROM),
                                2,
                            ),
                            ReadScope.Mart("A"),
                        ).toDto()
                        .let { it.copy(nodes = it.nodes.map { n -> n.copy(distance = 0) }) }
                JsonObject(
                    now + ("nodes" to JsonArray(nodes.map { JsonObject(it - "distance") })),
                ) shouldBe Json.parseToJsonElement(DxJson.encodeToString(TraverseResultDto.serializer(), before))
            }
            // the mart list and reading: drop nodeCount / graphHops and it is the store wired without them (pre-G2)
            var plain = "" to ""
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    routing { notebookRoutes(NotebookService(w.c.notebooks, w.c.tx), CallerIdentity(token)) }
                }
                plain = client.listNotebooks().bodyAsText() to client.get("/notebooks/A").bodyAsText()
            }
            app(w.c) {
                val list = Json.parseToJsonElement(client.listNotebooks().bodyAsText()).jsonArray
                JsonArray(list.map { JsonObject(it.jsonObject - walkKeys) }) shouldBe
                    Json.parseToJsonElement(plain.first)
                // the single reading without ?reading=walk is the pre-G2 body, byte for byte
                client.get("/notebooks/A").bodyAsText() shouldBe plain.second
            }
        }
    })
