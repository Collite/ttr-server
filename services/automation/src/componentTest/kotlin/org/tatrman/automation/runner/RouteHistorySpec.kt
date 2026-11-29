// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.runRoutes
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.ManifestRoute
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.ledger.RunRouteRows
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.util.UUID

class RouteHistorySpec :
    StringSpec({
        LedgerTestDb.ready()
        val realm = TestRealm()
        beforeEach { LedgerTestDb.reset() }
        afterSpec { realm.close() }

        "saved release_morning Sales and AR route counts outlive the evaluated pages" {
            // The two disposable D-285 orders and public reasons from the saved release_order recipe.
            val sales = "stock shortfall or price difference"
            val ar = "overdue invoices"
            val f =
                routeFixture(
                    linkedMapOf(
                        "hold_sales" to listOf(listOf("219990304", sales)),
                        "hold_ar" to listOf(listOf("219990305", ar)),
                        "release_confirmed" to emptyList(),
                        "release" to emptyList(),
                    ),
                )
            val runtime = f.start()
            try {
                routeApi(runtime, realm) {
                    val id = openRun(runtime, f)
                    val base = "/automation/runs/$id"
                    val token = realm.person()
                    for ((route, expected) in mapOf("hold_sales" to ("219990304" to sales), "hold_ar" to ("219990305" to ar))) {
                        val page = page("$base/routes/$route", token)
                        page["rowCount"] shouldBe JsonPrimitive(1)
                        page.getValue("rows").jsonArray.single() shouldBe
                            buildJsonObject {
                                put("order_number", expected.first)
                                put("verdict_reason", expected.second)
                                putJsonObject("detail") {}
                            }
                    }
                    runtime.closer.close(id, f.caller)
                    runtime.status.read(id, f.caller).verdict!!.routes.getValue("hold_sales").rowCount shouldBe 1L
                    runtime.status.read(id, f.caller).verdict!!.routes.getValue("hold_ar").rowCount shouldBe 1L
                    client.get("$base/routes/hold_sales") { bearerAuth(token) }.status shouldBe HttpStatusCode.Conflict
                }
            } finally {
                runtime.shutdown()
                f.close()
            }
        }

        "a tiny evaluated page distinguishes an unwired composite key route from an empty route" {
            val f =
                routeFixture(
                    linkedMapOf(
                        "hold_sales" to listOf(listOf("01", 2L, "first"), listOf("01", 1L, null)),
                        "release" to emptyList(),
                    ),
                    composite = true,
                )
            val runtime = f.start()
            try {
                routeApi(runtime, realm) {
                    val id = openRun(runtime, f)
                    val base = "/automation/runs/$id/routes"
                    val token = realm.person()
                    for ((offset, key) in listOf(2L, 1L).withIndex()) {
                        val page = page("$base/hold_sales?offset=$offset&limit=1", token)
                        page["rowCount"] shouldBe JsonPrimitive(2)
                        page["truncated"] shouldBe JsonPrimitive(true)
                        val row = page.getValue("rows").jsonArray.single().jsonObject
                        row["order_number"] shouldBe JsonPrimitive("01")
                        row["customer"] shouldBe JsonPrimitive(key)
                        row["verdict_reason"] shouldBe if (offset == 0) JsonPrimitive("first") else JsonNull
                    }
                    val empty = page("$base/release?limit=1", token)
                    empty["rowCount"] shouldBe JsonPrimitive(0)
                    empty["rows"] shouldBe JsonArray(emptyList())
                    runtime.closer.close(id, f.caller)
                    runtime.status.read(id, f.caller).verdict!!.routes.getValue("hold_sales").rowCount shouldBe 2L
                    client.get("$base/hold_sales?limit=1") { bearerAuth(token) }.status shouldBe HttpStatusCode.Conflict
                }
            } finally {
                runtime.shutdown()
                f.close()
            }
        }

        "close cannot publish or discard a route while evaluation is still reading it" {
            val reading = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>()
            val f =
                routeFixture(mapOf("hold_sales" to listOf(listOf("219990304", "public reason"))), beforeRead = {
                    reading.complete(Unit)
                    proceed.await()
                })
            val runtime = f.start()
            try {
                coroutineScope {
                    val opened = runtime.sessions.open("release_order", allOrders(f), f.caller)
                    val id = UUID.fromString(opened.response.runId)
                    val evaluation = async { runtime.sessions.evaluate(id, f.caller) }
                    try {
                        withTimeout(5_000) { reading.await() }
                        shouldThrow<AutomationException> { runtime.closer.close(id, f.caller) }.code shouldBe ErrorCode.CLOSE_NOT_READY
                        transaction { RunRouteRows.selectAll().count() } shouldBe 0L
                    } finally {
                        proceed.complete(Unit)
                    }
                    requireNotNull(evaluation.await()).verdict.routes.getValue("hold_sales").rowCount shouldBe 1L
                    val closed = runtime.closer.close(id, f.caller)
                    runtime.closer.close(id, f.caller) shouldBe closed
                    transaction { RunRouteRows.selectAll().count() } shouldBe 1L
                }
            } finally {
                runtime.shutdown()
                f.close()
            }
        }
    })

private fun routeFixture(
    rows: Map<String, List<List<Any?>>>,
    composite: Boolean = false,
    policy: String? = null,
    beforeRead: suspend () -> Unit = {},
): DurableRuntimeFixture {
    val columns =
        listOf(ManifestColumn("order_number", "text")) +
            listOfNotNull(ManifestColumn("customer", "bigint").takeIf { composite }) +
            ManifestColumn("verdict_reason", "text")
    val keyWidth = columns.size - 1
    val candidates = rows.values.flatten().map { it.take(keyWidth) + null }.distinct()
    return DurableRuntimeFixture(
        beforeRead = beforeRead,
        transformBundle = { bundle ->
            val original = bundle.recipes.getValue("release_order")
            val recipe =
                original.recipe.copy(
                    key = original.recipe.key + listOfNotNull("order.customer".takeIf { composite }),
                    roles = original.recipe.roles!!.copy(routes = rows.keys.map { ManifestRoute(it) }),
                    wiring = emptyList(),
                    verdictSchema =
                        if (composite) {
                            val schema = requireNotNull(original.recipe.verdictSchema)
                            schema.copy(
                                columns =
                                    schema.columns +
                                        buildJsonObject {
                                            put("name", "customer")
                                            put("type", "int")
                                        },
                            )
                        } else {
                            original.recipe.verdictSchema
                        },
                )
            val islands =
                original.manifest.islands.map { island ->
                    when (island.name) {
                        "placed" -> island.copy(outputs = island.outputs.map { it.copy(columns = columns) })
                        "way" ->
                            island.copy(
                                outputs =
                                    rows.keys.map { name ->
                                        island.outputs.single().copy(port = name, file = "$name.sql", columns = columns)
                                    },
                            )
                        else -> island
                    }
                }
            bundle.copy(
                recipes =
                    bundle.recipes +
                        (
                            "release_order" to
                                original.copy(
                                    recipe = recipe,
                                    manifest = original.manifest.copy(recipe = recipe, islands = islands),
                                    statements = rows.keys.associate { "$it.sql" to it } + ("c.sql" to "candidates"),
                                )
                        ),
                programs =
                    bundle.programs.mapValues { (name, program) ->
                        if (name == "release_on_placement") program.copy(port = "none", protocol = policy) else program
                    },
            )
        },
        queryTable = { request ->
            Table(columns, if (request.source == "candidates") candidates else rows.getValue(request.source))
        },
    )
}

private suspend fun openRun(
    runtime: RunRuntime,
    f: DurableRuntimeFixture,
): UUID {
    val id =
        UUID.fromString(
            runtime.sessions
                .open("release_order", allOrders(f), f.caller)
                .response.runId,
        )
    requireNotNull(runtime.sessions.evaluate(id, f.caller))
    return id
}

private fun allOrders(f: DurableRuntimeFixture) = f.request.copy(port = buildJsonObject { put("none", true) })

private fun routeApi(
    runtime: RunRuntime,
    realm: TestRealm,
    block: suspend ApplicationTestBuilder.() -> Unit,
) = testApplication {
    application {
        install(ContentNegotiation) { json() }
        install(StatusPages) { installAutomationErrors() }
        val verifier =
            CallerVerifier(
                JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), TestRealm.ISSUER, TestRealm.AUDIENCE),
            )
        install(Authentication) { AutomationBearerProvider.register(this, verifier) }
        routing { authenticate(AUTOMATION_AUTH) { runRoutes(runtime) } }
    }
    block()
}

private suspend fun ApplicationTestBuilder.page(
    path: String,
    token: String,
): JsonObject {
    val response = client.get(path) { bearerAuth(token) }
    response.status shouldBe HttpStatusCode.OK
    return Json.parseToJsonElement(response.bodyAsText()).jsonObject
}
