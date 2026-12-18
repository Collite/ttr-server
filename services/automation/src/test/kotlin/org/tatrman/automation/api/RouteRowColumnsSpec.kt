// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.ManifestWiring
import org.tatrman.automation.identity.*
import org.tatrman.automation.runner.*
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier

/** The route read returns every projected column of the route output, beside the key, the reason and `detail`. */
class RouteRowColumnsSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }

        "a wired non-key column reaches the route read, nulls stay null, and paging is unchanged" {
            val columns =
                listOf(
                    ManifestColumn("order_number", "text"),
                    ManifestColumn("customer_email", "text"),
                    ManifestColumn("quantity", "bigint"),
                    ManifestColumn("verdict_reason", "text"),
                )
            val fixture =
                RunSessionFixture(
                    columns = columns,
                    door =
                        Door { read ->
                            val rows: List<List<Any?>> =
                                when (read.sql) {
                                    "release" ->
                                        listOf(
                                            listOf("4711", "first@example.test", 3L, "SQL's reason"),
                                            listOf("4712", null, 1L, null),
                                        )
                                    "hold", "shortfall" -> emptyList()
                                    else ->
                                        listOf(
                                            listOf("4711", "first@example.test", 3L, "candidate"),
                                            listOf("4712", null, 1L, "candidate"),
                                        )
                                }
                            ReadResult(Table(read.columns, rows))
                        },
                )
            val recipe = fixture.bundle.recipes.getValue("release_order")
            // The release action's wiring names the non-key address column, as notify_customer's `to` does.
            val wired =
                recipe.recipe.copy(
                    wiring =
                        listOf(
                            ManifestWiring(
                                listOf("way.release"),
                                "release",
                                mapOf("order" to "order_number", "to" to "customer_email"),
                            ),
                        ),
                )
            fixture.bundle =
                fixture.bundle.copy(
                    recipes =
                        fixture.bundle.recipes +
                            (
                                "release_order" to
                                    recipe.copy(recipe = wired, manifest = recipe.manifest.copy(recipe = wired))
                            ),
                    programs = fixture.bundle.programs.mapValues { (_, program) -> program.copy(port = "none") },
                )
            try {
                testApplication {
                    application {
                        install(ContentNegotiation) { json() }
                        install(StatusPages) { installAutomationErrors() }
                        val verifier =
                            CallerVerifier(
                                JwksBearerVerifier(
                                    HttpJwksKeySource(realm.jwksUrl),
                                    TestRealm.ISSUER,
                                    TestRealm.AUDIENCE,
                                ),
                            )
                        install(Authentication) { AutomationBearerProvider.register(this, verifier) }
                        routing { authenticate(AUTOMATION_AUTH) { routeRows(fixture.runs, 3) } }
                    }
                    val token = realm.person("maya", listOf("sales_manager"))
                    val id =
                        fixture.runs
                            .open(
                                "release_order",
                                OpenRequest("release_native_event", buildJsonObject { put("none", true) }),
                                Caller.of(token)!!,
                            ).response.runId
                    val base = "/automation/runs/$id/routes/release"

                    suspend fun page(query: String): JsonObject =
                        Json
                            .parseToJsonElement(client.get("$base$query") { bearerAuth(token) }.bodyAsText())
                            .jsonObject

                    val first = page("?limit=1")
                    first["rowCount"] shouldBe JsonPrimitive(2)
                    first["truncated"] shouldBe JsonPrimitive(true)
                    first["ref"] shouldBe JsonPrimitive(base)
                    first["rows"]!!.jsonArray.single() shouldBe
                        buildJsonObject {
                            put("order_number", "4711")
                            put("customer_email", "first@example.test")
                            put("quantity", 3)
                            put("verdict_reason", "SQL's reason")
                            putJsonObject("detail") {}
                        }
                    val second = page("?offset=1&limit=1")["rows"]!!.jsonArray.single().jsonObject
                    second["customer_email"] shouldBe JsonNull
                    second["verdict_reason"] shouldBe JsonNull
                    second.keys.toList() shouldBe
                        listOf("order_number", "customer_email", "quantity", "verdict_reason", "detail")
                    val past = page("?offset=2")
                    past["rows"]!!.jsonArray.size shouldBe 0
                    past["rowCount"] shouldBe JsonPrimitive(2)
                }
            } finally {
                fixture.close()
            }
        }
    })
