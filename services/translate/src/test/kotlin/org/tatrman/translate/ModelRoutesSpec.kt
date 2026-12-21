// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.meta.v1.GetSnapshotResponse
import org.tatrman.meta.v1.ModelDescriptor
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectDescriptor
import org.tatrman.meta.v1.ObjectEntry
import org.tatrman.meta.v1.ParseStatus
import org.tatrman.meta.v1.QueryDetail
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.model.MetadataServiceModelHandleProvider

/** What the routes say while Metadata is still parsing a new model's stored queries. */
class ModelRoutesSpec :
    StringSpec({
        fun answer(
            version: String,
            status: ParseStatus,
        ): GetSnapshotResponse =
            GetSnapshotResponse
                .newBuilder()
                .setEtag("$version.${status.name}")
                .setSnapshot(
                    ModelSnapshot
                        .newBuilder()
                        .setModel(ModelDescriptor.newBuilder().setVersion(version))
                        .addObjects(
                            ObjectEntry
                                .newBuilder()
                                .setObjectDescriptor(
                                    ObjectDescriptor.newBuilder().setKind("query").setQualifiedName(
                                        QualifiedName
                                            .newBuilder()
                                            .setSchemaCode(SchemaCode.ER)
                                            .setNamespace("query")
                                            .setName("q"),
                                    ),
                                ).setQuery(QueryDetail.newBuilder().setParseStatus(status)),
                        ),
                ).build()

        suspend fun HttpResponse.field(name: String): String? =
            Json
                .parseToJsonElement(bodyAsText())
                .jsonObject[name]
                ?.jsonPrimitive
                ?.content

        "waiting: /ready 503 with the reason, /refresh 202; taken after the limit: /status says so; finished: 200" {
            var served = answer("v1", ParseStatus.PARSE_STATUS_PENDING)
            var clock = 0L
            val provider =
                MetadataServiceModelHandleProvider(
                    getSnapshot = { served },
                    unparsedLimitMs = 120_000,
                    nowMs = { clock },
                )
            testApplication {
                environment { config = MapApplicationConfig() }
                application {
                    install(ContentNegotiation) { json() }
                    routing { modelRoutes(provider, 7276) }
                }

                suspend fun HttpClient.expect(
                    refresh: HttpStatusCode,
                    word: String,
                    ready: HttpStatusCode,
                    takenUnparsed: Boolean,
                    waiting: Boolean,
                ) {
                    val refreshed = post("/refresh")
                    refreshed.status shouldBe refresh
                    refreshed.field("status") shouldBe word
                    get("/ready").status shouldBe ready
                    val status = get("/status")
                    status.field("model_taken_unparsed") shouldBe "$takenUnparsed"
                    status.field("unparsed_query_count") shouldBe if (takenUnparsed) "1" else "0"
                    status.field("waiting_for_parse") shouldBe "$waiting"
                }

                client.expect(HttpStatusCode.Accepted, "waiting", HttpStatusCode.ServiceUnavailable, false, true)
                client.get("/ready").field("reason")!! shouldContain "has not parsed"

                clock = 120_000
                client.expect(HttpStatusCode.OK, "ok", HttpStatusCode.OK, true, false)

                served = answer("v1", ParseStatus.PARSE_STATUS_PARSED)
                client.expect(HttpStatusCode.OK, "ok", HttpStatusCode.OK, false, false)

                served = answer("v2", ParseStatus.PARSE_STATUS_PENDING)
                client.expect(HttpStatusCode.Accepted, "waiting", HttpStatusCode.OK, false, true)
                client.get("/status").field("model_version") shouldBe "v1"
            }
        }
    })
