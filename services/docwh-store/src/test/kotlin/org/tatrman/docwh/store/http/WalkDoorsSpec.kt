// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.http

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.tatrman.docwh.store.TEST_PROFILE
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.notebook.NewNotebook
import org.tatrman.docwh.store.bench.HartlandMini
import org.tatrman.docwh.store.corpus.NodeKind
import org.tatrman.docwh.store.retrieval.ConceptSignal
import org.tatrman.docwh.store.retrieval.ProfileOverrides
import org.tatrman.docwh.store.retrieval.SignalCorroboration
import org.tatrman.docwh.store.retrieval.SignalNode
import org.tatrman.docwh.store.service.ConceptRefInput
import org.tatrman.docwh.store.service.ContextQuery
import org.tatrman.docwh.store.service.ContextService
import org.tatrman.docwh.store.service.DocumentQueryService
import org.tatrman.docwh.store.service.LegacyConceptWalk
import org.tatrman.docwh.store.service.NotebookService
import org.tatrman.docwh.store.service.PageLoad

/**
 * The doors suffice: a walker outside the store, holding nothing but
 * HTTP, reads the mart (`GET /notebooks/{id}?reading=walk`: `graphHops`, `includePages`, `conceptFloor`), walks its
 * concepts (`POST /graph/reach` with the mart's hops and page fence: each concept's nodes with their distances, its
 * direct count, the walk's `nodeCount`), weighs each concept as the store does and sends the signal it computed as
 * `conceptSignal`. It is handed no store setting: everything it weighs by comes through a door.
 *
 * On G1's fixture (`hartland-mini`'s graph arm) plus one wiki page — `ABOUT` a public concept that reaches nothing,
 * `DERIVED_FROM` a unit no concept mentions, so that unit is reached **only through a page** — and four copies of the
 * public mart whose stored profiles differ in what the doors must carry (pages off; 1, 3 and 0 hops): every question ×
 * every concept set its mart's questions name × the mart's profile and the benchmark's, on two stores configured at
 * the default concept floor and at 0. The walker's signal matches the test-only [LegacyConceptWalk].
 *
 * In process, on the memory arm: [HartlandMini] is a memory-profile corpus. The AGE arm's walk distances are the graph
 * port's contract (`GraphPortContractSpec`), the same `reach` both doors read.
 */
class WalkDoorsSpec :
    FunSpec({
        val (corpus, _) = HartlandMini.load("graph")
        val walkerEdges = listOf("MENTIONS", "ABOUT", "DERIVED_FROM", "CONTAINS") // the store's concept walk's kinds
        val public = "hartland-public"

        val martConcepts =
            HartlandMini.queries
                .groupBy { it.mart }
                .mapValues { (_, qs) -> qs.flatMap { it.concepts }.distinct().sorted() }

        // the page: about a public concept that reaches nothing, derived from a unit no concept mentions
        val pageConcept = martConcepts.getValue(public).first { it != "cn.Item" }
        val pageUnit =
            corpus.tx.read {
                val units = corpus.relational.unitIdsOfSources(corpus.notebooks.memberSourceIds(public))
                corpus.relational
                    .unitsByIds(units.sorted())
                    .first { u ->
                        u.contentText.isNotBlank() &&
                            corpus.graph
                                .neighbors(GraphNodeRef(GraphNodeRef.UNIT, u.id), setOf(GraphEdgeKind.MENTIONS))
                                .isEmpty()
                    }.id
            }
        corpus.pageLoad.loadPages(
            public,
            listOf(
                PageLoad(
                    0,
                    "CONCEPT",
                    "About $pageConcept",
                    "# $pageConcept",
                    listOf(pageUnit),
                    ConceptRefInput("concept", pageConcept, pageConcept, pageConcept),
                ),
            ),
            emptyList(),
        )

        // the public mart under four stored profiles: the fields the doors must carry, each set apart from the default
        val variants =
            mapOf(
                "walk-no-pages" to ProfileOverrides(includePages = false),
                "walk-hops-1" to ProfileOverrides(graphHops = 1),
                "walk-hops-3" to ProfileOverrides(graphHops = 3),
                "walk-hops-0" to ProfileOverrides(graphHops = 0),
            )
        corpus.tx.inTransaction {
            val stored = ProfileOverrides.parse(corpus.notebooks.get(public)!!.retrievalProfile)
            variants.forEach { (id, o) ->
                val profile =
                    stored.copy(
                        graphHops = o.graphHops ?: stored.graphHops,
                        includePages = o.includePages ?: stored.includePages,
                    )
                corpus.notebooks.create(NewNotebook(id, id, "u", retrievalProfile = profile.toJson().toString()))
                corpus.notebooks.memberSourceIds(public).forEach { corpus.notebooks.addMember(id, NodeKind.SOURCE, it) }
                corpus.notebooks.memberPageIds(public).forEach { corpus.notebooks.addMember(id, NodeKind.PAGE, it) }
            }
        }
        // every question of each mart, the public mart's on its copies too
        val asked =
            HartlandMini.queries.map { it.mart to it } +
                variants.keys.flatMap { v -> HartlandMini.queries.filter { it.mart == public }.map { v to it } }

        fun subsets(concepts: List<String>): List<List<String>> =
            (1 until (1 shl concepts.size)).map { mask -> concepts.filterIndexed { i, _ -> mask and (1 shl i) != 0 } }

        val profiles = listOf(null, ProfileOverrides(parentReturn = true, k = 8))

        /**
         * The walker: the signal of [concepts] in [mart] under the call's [profile], computed from the doors' answers
         * alone. Hops and the page fence resolve as the store resolves them (the call's, else the mart's); a reading's
         * `graphHops = 0` means do not walk.
         */
        suspend fun HttpClient.signalThroughDoors(
            mart: String,
            concepts: List<String>,
            profile: ProfileOverrides?,
        ): ConceptSignal {
            val reading = Json.parseToJsonElement(get("/notebooks/$mart?reading=walk").bodyAsText()).jsonObject
            val floor = reading["conceptFloor"]!!.jsonPrimitive.double
            val hops = profile?.graphHops ?: reading["graphHops"]!!.jsonPrimitive.int
            val includePages = profile?.includePages ?: reading["includePages"]!!.jsonPrimitive.boolean
            if (hops == 0) return ConceptSignal.NONE
            val res =
                post("/graph/reach") {
                    contentType(ContentType.Application.Json)
                    setBody(
                        buildJsonObject {
                            put("notebookId", mart)
                            putJsonArray("concepts") { concepts.forEach { add(JsonPrimitive(it)) } }
                            putJsonArray("edges") { walkerEdges.forEach { add(JsonPrimitive(it)) } }
                            put("hops", hops)
                            put("includePages", includePages)
                        }.toString(),
                    )
                }
            res.status shouldBe HttpStatusCode.OK
            val reach = Json.parseToJsonElement(res.bodyAsText()).jsonObject
            val n = reach["nodeCount"]!!.jsonPrimitive.long
            val distance = HashMap<Pair<String, Long>, Int>()
            val score = HashMap<Pair<String, Long>, Double>()
            val boost = HashMap<Pair<String, Long>, Double>()
            reach["concepts"]!!.jsonArray.forEach { c ->
                val o = c.jsonObject
                val direct = o["directCount"]?.jsonPrimitive?.int ?: 0
                // the store's specificity: ln(1 + N/n) / ln(1 + N), 1 for a concept one node (or none) mentions
                val specificity =
                    if (n <= 1 ||
                        direct <= 1
                    ) {
                        1.0
                    } else {
                        StrictMath.log(1.0 + n.toDouble() / direct) / StrictMath.log(1.0 + n)
                    }
                (o["nodes"] as? JsonArray).orEmpty().forEach { node ->
                    val p = node.jsonObject
                    val kind = p["kind"]!!.jsonPrimitive.content
                    if (kind != "unit" && kind != "page") return@forEach
                    val key = kind to (p["id"]?.jsonPrimitive?.long ?: 0)
                    val d = p["distance"]!!.jsonPrimitive.int
                    if (specificity >= floor) {
                        distance.merge(key, d, ::minOf)
                        score.merge(key, specificity / d, ::maxOf)
                    } else {
                        boost.merge(key, specificity / d, ::maxOf)
                    }
                }
            }
            return ConceptSignal(
                distance
                    .map { (k, d) -> SignalNode(k.first, k.second, score.getValue(k), d) }
                    .sortedWith(compareBy({ it.distance }, { -it.score }, { it.kind }, { it.id })),
                boost
                    .map { (k, s) -> SignalCorroboration(k.first, k.second, s) }
                    .sortedWith(compareBy({ -it.score }, { it.kind }, { it.id })),
            )
        }

        fun ConceptSignal.json() =
            buildJsonObject {
                put(
                    "nodes",
                    buildJsonArray {
                        nodes.forEach {
                            add(
                                buildJsonObject {
                                    put("kind", it.kind)
                                    put("id", it.id)
                                    put("score", it.score)
                                    put("distance", it.distance)
                                },
                            )
                        }
                    },
                )
                put(
                    "corroboration",
                    buildJsonArray {
                        corroboration.forEach {
                            add(
                                buildJsonObject {
                                    put("kind", it.kind)
                                    put("id", it.id)
                                    put("score", it.score)
                                },
                            )
                        }
                    },
                )
            }

        /** A store whose mart reading advertises [floor]. */
        fun store(
            floor: Double,
            block: suspend ApplicationTestBuilder.() -> Unit,
        ) {
            val context = corpus.contextOf(HartlandMini.embeddings)
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    routing {
                        searchRoutes(
                            DocumentQueryService(corpus.relational, corpus.fullText, corpus.notebooks, corpus.tx),
                            context,
                        )
                        browseRoutes(corpus.browse, CallerIdentity("svc-walk-doors"))
                        notebookRoutes(
                            NotebookService(
                                corpus.notebooks,
                                corpus.tx,
                                relational = corpus.relational,
                                retrievalDefaults = TEST_PROFILE,
                                conceptFloor = floor,
                            ),
                            CallerIdentity("svc-walk-doors"),
                        )
                    }
                }
                block()
            }
        }

        test("the signal computed through the doors matches the retired walk and gives the same context") {
            val reference = LegacyConceptWalk(corpus)
            var calls = 0
            var seeded = 0
            var corroborated = 0
            for (floor in listOf(ContextService.DEFAULT_CONCEPT_FLOOR, 0.0)) {
                store(floor) {
                    for ((mart, question) in asked) {
                        for (concepts in subsets(martConcepts.getValue(question.mart))) {
                            for (profile in profiles) {
                                val signal = client.signalThroughDoors(mart, concepts, profile)
                                if (signal.nodes.isNotEmpty()) seeded++
                                if (signal.corroboration.isNotEmpty()) corroborated++
                                val base =
                                    buildJsonObject {
                                        put("notebookId", mart)
                                        put("query", question.text)
                                        profile?.let { put("profile", it.toJson()) }
                                    }

                                suspend fun ask(extra: Pair<String, JsonElement>) =
                                    client
                                        .post("/getContext") {
                                            contentType(ContentType.Application.Json)
                                            setBody(JsonObject(base + extra).toString())
                                        }.also { it.status shouldBe HttpStatusCode.OK }
                                        .bodyAsText()
                                withClue("floor $floor $mart ${question.id} $concepts $profile") {
                                    val legacy =
                                        reference.signal(
                                            ContextQuery(mart, question.text, concepts, profile = profile),
                                            floor,
                                        )
                                    signal shouldBe legacy
                                    ask("conceptSignal" to signal.json()) shouldBe ask("conceptSignal" to legacy.json())
                                }
                                calls++
                            }
                        }
                    }
                }
            }
            // two floors × two profiles × (9 public questions × 7 sets × 5 marts + 3 claims questions × 3 sets)
            calls shouldBe 2 * 2 * (9 * 7 * 5 + 3 * 3)
            // not vacuous: the hub corroborates at the default floor and seeds at floor 0
            seeded shouldNotBe 0
            corroborated shouldNotBe 0
        }

        test("not vacuous: a unit reached only through a page, and a signal that differs between 1 and 3 hops") {
            store(ContextService.DEFAULT_CONCEPT_FLOOR) {
                val concepts = listOf(pageConcept)

                suspend fun nodesIn(mart: String) =
                    client.signalThroughDoors(mart, concepts, null).nodes.map { it.kind to it.id }
                // Pages on — the page at 1, its unit at 2, through the page only; pages off — neither
                nodesIn(public) shouldContain ("unit" to pageUnit)
                nodesIn("walk-no-pages") shouldNotContain ("unit" to pageUnit)
                nodesIn("walk-no-pages").map { it.first } shouldNotContain "page"
                // F4: one hop reaches the page alone, three reach its unit too
                nodesIn("walk-hops-1") shouldNotContain ("unit" to pageUnit)
                nodesIn("walk-hops-3") shouldContain ("unit" to pageUnit)
                // no plane at 0 hops
                client.signalThroughDoors("walk-hops-0", concepts, null) shouldBe ConceptSignal.NONE
            }
        }
    })
