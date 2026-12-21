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

            init {
                board
                    .recording("github-model", "git x") {
                        SourceSnapshot(
                            sourceId = "github-model",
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
                    }.load()
                registry.addListener { state.reset(it.model.version.value, it.model.queries.keys) }
            }

            fun swap(version: String) {
                val model =
                    Model(
                        descriptor = ModelDescriptor(id = "t", name = "t"),
                        version = ModelVersion(value = version, swappedAt = Instant.now()),
                        schemas = emptyMap(),
                        mappings = emptyList(),
                        queries =
                            listOf(one, two).associateWith {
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

            suspend fun probe(body: suspend HttpClient.() -> Unit) =
                testApplication {
                    environment { config = MapApplicationConfig() }
                    application { routing { modelHealthRoutes(registry, board, firstParse = gate) } }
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
