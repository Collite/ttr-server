// SPDX-License-Identifier: Apache-2.0
package org.tatrman.metadata.health

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.metadata.cn.CandidateService
import org.tatrman.metadata.cn.CandidateStore
import org.tatrman.metadata.cn.CnSetup
import org.tatrman.metadata.cn.CnSurface
import org.tatrman.metadata.cn.CnTestKit
import org.tatrman.metadata.cn.InMemoryCandidateStore
import org.tatrman.metadata.cn.StoreHealth
import org.tatrman.metadata.parse.QueryParseState
import org.tatrman.ttr.metadata.graph.ModelGraph
import org.tatrman.ttr.metadata.model.AreaRecord
import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.model.ModelDescriptor
import org.tatrman.ttr.metadata.model.ModelVersion
import org.tatrman.ttr.metadata.model.ParseStatus
import org.tatrman.ttr.metadata.model.QualifiedName
import org.tatrman.ttr.metadata.model.Query
import org.tatrman.ttr.metadata.model.SchemaCode
import org.tatrman.ttr.metadata.registry.MetadataRegistry
import org.tatrman.ttr.metadata.source.SourceSnapshot
import java.time.Instant

/** `/ready` waits for the stored queries of the first model, for a limited time, and never closes again. */
class FirstParseGateSpec :
    StringSpec({
        val one = QualifiedName(SchemaCode.ER, "query", "one")
        val two = QualifiedName(SchemaCode.ER, "query", "two")

        class Estate {
            var clock = 0L
            val registry = MetadataRegistry()
            val state = QueryParseState()
            val gate = FirstParseGate(state, limitMs = 120_000, nowMs = { clock })
            val board = SourceLoadBoard()

            fun source(id: String) =
                board
                    .recording(id, "git x") {
                        SourceSnapshot(
                            sourceId = id,
                            priority = 100,
                            version = "abc",
                            areas =
                                mapOf(
                                    "hartland" to
                                        AreaRecord(
                                            name = "hartland",
                                            description = "",
                                            tags = emptyList(),
                                            packages = listOf("hartland"),
                                        ),
                                ),
                        )
                    }

            init {
                source("github-model").load()
                registry.addListener { state.reset(it.model.version.value, it.model.queries.keys) }
            }

            fun swap(
                version: String,
                queries: List<QualifiedName> = listOf(one, two),
            ) {
                val model =
                    Model(
                        descriptor = ModelDescriptor(id = "t", name = "t"),
                        version = ModelVersion(value = version, swappedAt = Instant.now()),
                        schemas = emptyMap(),
                        mappings = emptyList(),
                        queries =
                            queries.associateWith {
                                Query(
                                    internalId = it.name,
                                    qname = it,
                                    sourceLanguage = "SQL",
                                    sourceText = "SELECT 1",
                                    parseStatus = ParseStatus.ParsePending,
                                )
                            },
                    )
                registry.swap(model, ModelGraph.build(model))
            }

            suspend fun probe(
                cn: CnSetup? = null,
                body: suspend HttpClient.() -> Unit,
            ) = testApplication {
                environment { config = MapApplicationConfig() }
                application { routing { modelHealthRoutes(registry, board, firstParse = gate, cn = cn) } }
                client.body()
            }
        }

        suspend fun HttpClient.ready() = get("/ready").status

        suspend fun HttpClient.status(): JsonObject = Json.parseToJsonElement(get("/status").bodyAsText()).jsonObject

        fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content

        "unparsed queries: 503 with the reason, in /status too; parsed or failed: 200 without a note" {
            val e = Estate()
            e.swap("v1")
            e.probe {
                ready() shouldBe HttpStatusCode.ServiceUnavailable
                get("/ready").bodyAsText() shouldContain PARSING
                status().text("ready") shouldBe "false"
                status().text("queries_unparsed") shouldBe "2"

                e.state.set("v1", one, ParseStatus.ParseSuccess(ByteArray(0)))
                ready() shouldBe HttpStatusCode.ServiceUnavailable
                e.state.set("v1", two, ParseStatus.ParseFailure("no such table"))
                ready() shouldBe HttpStatusCode.OK
                status().text("ready") shouldBe "true"
                status().text("ready_note") shouldBe ""
                status().text("queries_unparsed") shouldBe "0"
            }
        }

        "swapped in, the parse state still that of the model before: 503" {
            val e = Estate()
            e.registry.addListener { e.state.reset("the model before", emptyList()) }
            e.swap("v1")
            e.probe {
                ready() shouldBe HttpStatusCode.ServiceUnavailable
                status().text("queries_unparsed") shouldBe "2"
            }
        }

        "a later model is unparsed: the service stays ready" {
            val e = Estate()
            e.swap("v1")
            e.state.set("v1", one, ParseStatus.ParseSuccess(ByteArray(0)))
            e.state.set("v1", two, ParseStatus.ParseSuccess(ByteArray(0)))
            e.probe {
                ready() shouldBe HttpStatusCode.OK
                e.swap("v2")
                ready() shouldBe HttpStatusCode.OK
                status().text("queries_unparsed") shouldBe "2"
                status().text("ready_note") shouldBe ""
            }
        }

        "asked while a source is still missing, the gate neither opens nor starts its limit" {
            val e = Estate()
            val late = e.source("late")
            e.swap("v1", queries = emptyList())
            e.probe {
                ready() shouldBe HttpStatusCode.ServiceUnavailable
                status().text("ready") shouldBe "false"
                e.swap("v2")
                ready() shouldBe HttpStatusCode.ServiceUnavailable
                e.clock = 500_000
                late.load()
                e.swap("v3")
                get("/ready").bodyAsText() shouldContain PARSING
                e.clock = 619_999
                status().text("ready") shouldBe "false"
                e.clock = 620_000
                ready() shouldBe HttpStatusCode.OK
            }
        }

        "asked while the candidate store is away: its return publishes a new model, and that one is parsed first" {
            val e = Estate()
            var said = StoreHealth().failed(Instant.EPOCH, "away")
            val store =
                object : CandidateStore by InMemoryCandidateStore() {
                    override val health get() = said
                }
            val surface = CnSurface.On(CandidateService(store, CnTestKit.policy), CnTestKit.callers)
            e.swap("v1", queries = emptyList())
            e.probe(CnSetup(surface, store)) {
                get("/ready").bodyAsText() shouldContain "away"
                status().text("ready") shouldBe "false"
                said = said.answered(Instant.EPOCH)
                e.swap("v2")
                get("/ready").bodyAsText() shouldContain PARSING
                listOf(one, two).forEach { e.state.set("v2", it, ParseStatus.ParseSuccess(ByteArray(0))) }
                ready() shouldBe HttpStatusCode.OK
            }
        }

        "after the limit: 200, and /status says why, until the parse ends" {
            val e = Estate()
            e.swap("v1")
            e.state.set("v1", one, ParseStatus.ParseSuccess(ByteArray(0)))
            e.probe {
                ready() shouldBe HttpStatusCode.ServiceUnavailable
                e.clock = 119_999
                ready() shouldBe HttpStatusCode.ServiceUnavailable
                e.clock = 120_000
                ready() shouldBe HttpStatusCode.OK
                status().text("ready_note") shouldBe "ready after 120 s with 1 stored queries unparsed: er.query.two"

                e.state.set("v1", two, ParseStatus.ParseSuccess(ByteArray(0)))
                status().text("ready_note") shouldBe ""
                ready() shouldBe HttpStatusCode.OK
            }
        }
    })
