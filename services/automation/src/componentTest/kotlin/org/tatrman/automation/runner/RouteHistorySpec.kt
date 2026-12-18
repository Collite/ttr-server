// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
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
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.runRoutes
import org.tatrman.automation.apply.PreviewPlan
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.ManifestRoute
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.ledger.RunOpen
import org.tatrman.automation.ledger.RunRouteRows
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.nio.file.Files
import java.time.Duration
import java.util.UUID

class RouteHistorySpec :
    StringSpec({
        LedgerTestDb.ready()
        val realm = TestRealm()
        beforeEach { LedgerTestDb.reset() }
        afterSpec { realm.close() }

        "saved release_morning Sales and AR pages survive close, staging purge and restart" {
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
            val token = realm.person()
            val expected = linkedMapOf<String, JsonObject>()
            try {
                val id = openRun(runtime, f)
                val base = "/automation/runs/$id"
                routeApi(runtime, realm) {
                    for ((route, row) in mapOf(
                        "hold_sales" to ("219990304" to sales),
                        "hold_ar" to ("219990305" to ar),
                    )) {
                        val path = "$base/routes/$route"
                        val live = page(path, token)
                        live["rowCount"] shouldBe JsonPrimitive(1)
                        live.getValue("rows").jsonArray.single() shouldBe
                            buildJsonObject {
                                put("order_number", row.first)
                                put("verdict_reason", row.second)
                                putJsonObject("detail") {}
                            }
                        expected[path] = live
                    }
                    runtime.closer.close(id, f.caller)
                    page(base, token)["routeHistory"] shouldBe JsonPrimitive("available")
                    for ((path, live) in expected) page(path, token) shouldBe live
                }
                val staged = f.stagingRoot.resolve("runs/$id")
                Files.isDirectory(staged) shouldBe true
                f.base.now = f.base.now.plus(Duration.ofHours(2))
                runtime.sweeper.sweep()
                Files.exists(staged) shouldBe false
                runtime.shutdown()
                f.refreshed = f.served.copy(recipes = emptyMap())
                val restarted = f.start()
                try {
                    routeApi(restarted, realm) {
                        val reads = f.reads.get()
                        for ((path, live) in expected) page(path, token) shouldBe live
                        page(base, token)["routeHistory"] shouldBe JsonPrimitive("available")
                        checkDenied(base, realm, "hold_sales")
                        f.reads.get() shouldBe reads
                    }
                } finally {
                    restarted.shutdown()
                }
            } finally {
                runtime.shutdown()
                f.close()
            }
        }

        "captured route history carries every projected column; an earlier run's two-key rows still read" {
            val extra = listOf(ManifestColumn("customer_email", "text"), ManifestColumn("quantity", "bigint"))
            val f =
                routeFixture(
                    linkedMapOf(
                        "hold_sales" to
                            listOf(
                                listOf("219990304", "sales@example.test", 3L, "stock shortfall"),
                                listOf("219990306", null, 1L, null),
                            ),
                        "release" to emptyList(),
                    ),
                    extra = extra,
                )
            val runtime = f.start()
            val token = realm.person()
            try {
                val id = openRun(runtime, f)
                val path = "/automation/runs/$id/routes/hold_sales"
                routeApi(runtime, realm) {
                    val live = page(path, token)
                    live.getValue("rows").jsonArray.map { it.jsonObject } shouldBe
                        listOf(
                            buildJsonObject {
                                put("order_number", "219990304")
                                put("customer_email", "sales@example.test")
                                put("quantity", 3)
                                put("verdict_reason", "stock shortfall")
                                putJsonObject("detail") {}
                            },
                            buildJsonObject {
                                put("order_number", "219990306")
                                put("customer_email", JsonNull)
                                put("quantity", 1)
                                put("verdict_reason", JsonNull)
                                putJsonObject("detail") {}
                            },
                        )
                    runtime.closer.close(id, f.caller)
                    f.base.now = f.base.now.plus(Duration.ofHours(2))
                    runtime.sweeper.sweep()
                    Files.exists(f.stagingRoot.resolve("runs/$id")) shouldBe false
                    page(path, token) shouldBe live
                    transaction {
                        RunRouteRows
                            .selectAll()
                            .where { RunRouteRows.run eq id }
                            .orderBy(RunRouteRows.ordinal)
                            .map {
                                Json
                                    .parseToJsonElement(it[RunRouteRows.payload])
                                    .jsonObject.keys
                                    .toList()
                            }
                    } shouldBe List(2) { listOf("order_number", "customer_email", "quantity", "verdict_reason") }

                    // A run captured before route rows carried their columns stored the key and the reason only.
                    transaction {
                        RunRouteRows.update({ (RunRouteRows.run eq id) and (RunRouteRows.ordinal eq 0) }) {
                            it[payload] = """{"order_number":"219990304","verdict_reason":"stock shortfall"}"""
                        }
                    }
                    page("$path?limit=1", token).getValue("rows").jsonArray.single() shouldBe
                        buildJsonObject {
                            put("order_number", "219990304")
                            put("verdict_reason", "stock shortfall")
                            putJsonObject("detail") {}
                        }
                }
            } finally {
                runtime.shutdown()
                f.close()
            }
        }

        "route history survives a waiting close and expires only after the last approval settles" {
            val (f, _, _) =
                wetRuntimeFixture(
                    tempdir().toPath(),
                    protocol = "on_route",
                    wire = "release_confirmed",
                    initial = "placed",
                )
            val runtime = f.start()
            try {
                val id =
                    UUID.fromString(
                        runtime.sessions
                            .open("release_order", f.request.copy(dryRun = null), f.caller)
                            .response.runId,
                    )
                requireNotNull(runtime.sessions.evaluate(id, f.caller))
                val base = "/automation/runs/$id"
                val path = "$base/routes/release?limit=1"
                val token = realm.person()
                lateinit var evaluated: JsonObject
                routeApi(runtime, realm) {
                    evaluated = page(path, token)
                    evaluated["rowCount"] shouldBe JsonPrimitive(1)
                    val row =
                        evaluated
                            .getValue("rows")
                            .jsonArray
                            .single()
                            .jsonObject
                    row["order_number"] shouldBe JsonPrimitive("4711")
                    row["verdict_reason"] shouldBe JsonPrimitive("SQL reason")
                    val close = client.post("$base/close") { bearerAuth(token) }
                    close.status shouldBe HttpStatusCode.OK
                    Json.parseToJsonElement(close.bodyAsText()).jsonObject["status"] shouldBe JsonPrimitive("waiting")
                }
                runtime.sessions.pinned(id) shouldBe null
                runtime.shutdown()

                val horizon = Duration.ofDays(f.config.retention.protocolDays)
                f.base.now =
                    f.base.now
                        .plus(horizon)
                        .plusSeconds(1)
                val restarted = f.start()
                try {
                    f.ledger.purgeExpiredRouteHistory()
                    routeApi(restarted, realm) {
                        val reads = f.reads.get()
                        val status = page(base, token)
                        status["status"] shouldBe JsonPrimitive("waiting")
                        status["endedAt"] shouldBe JsonNull
                        status["routeHistory"] shouldBe JsonPrimitive("available")
                        page(path, token) shouldBe evaluated
                        checkDenied(base, realm, "release")
                        client.get("$base/routes/missing") { bearerAuth(token) }.status shouldBe
                            HttpStatusCode.BadRequest
                        f.reads.get() shouldBe reads

                        val key = buildJsonObject { put("order_number", "4711") }
                        val ops =
                            Caller(
                                "sub-olga",
                                "olga",
                                emptySet(),
                                TokenKind.PERSON,
                                "fixture",
                                groups = setOf("hartland-ops"),
                            )
                        restarted.held.rejectHeld(id, key, ops).runStatus shouldBe "closed"
                        f.base.now =
                            f.base.now
                                .plus(horizon)
                                .minusSeconds(1)
                        page(path, token) shouldBe evaluated
                        f.base.now = f.base.now.plusSeconds(1)
                        page(base, token)["routeHistory"] shouldBe JsonPrimitive("expired")
                        unavailablePage(path, token)
                        f.ledger.purgeExpiredRouteHistory()
                        transaction { RunRouteRows.selectAll().where { RunRouteRows.run eq id }.count() } shouldBe 0L
                    }
                } finally {
                    restarted.shutdown()
                }
            } finally {
                runtime.shutdown()
                f.close()
                dropWetRuntime()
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
                    val paths = listOf("$base/hold_sales?offset=0&limit=1", "$base/hold_sales?offset=1&limit=1")
                    val evaluated = paths.map { page(it, token) }
                    for ((offset, key) in listOf(2L, 1L).withIndex()) {
                        val page = evaluated[offset]
                        page["rowCount"] shouldBe JsonPrimitive(2)
                        page["truncated"] shouldBe JsonPrimitive(true)
                        val row =
                            page
                                .getValue("rows")
                                .jsonArray
                                .single()
                                .jsonObject
                        row["order_number"] shouldBe JsonPrimitive("01")
                        row["customer"] shouldBe JsonPrimitive(key)
                        row["verdict_reason"] shouldBe if (offset == 0) JsonPrimitive("first") else JsonNull
                    }
                    val empty = page("$base/release?limit=1", token)
                    empty["rowCount"] shouldBe JsonPrimitive(0)
                    empty["rows"] shouldBe JsonArray(emptyList())
                    runtime.closer.close(id, f.caller)
                    runtime.status
                        .read(id, f.caller)
                        .verdict!!
                        .routes
                        .getValue("hold_sales")
                        .rowCount shouldBe 2L
                    paths.map { page(it, token) } shouldBe evaluated
                    page("$base/release?limit=1", token) shouldBe empty
                    val pastEnd = page("$base/hold_sales?offset=2147483647&limit=1", token)
                    pastEnd["rows"] shouldBe JsonArray(emptyList())
                    pastEnd["rowCount"] shouldBe JsonPrimitive(2)
                    for (suffix in listOf(
                        "missing",
                        "hold_sales?offset=-1",
                        "hold_sales?limit=1&limit=2",
                        "hold_sales?limit=201",
                    )) {
                        client.get("$base/$suffix") { bearerAuth(token) }.status shouldBe HttpStatusCode.BadRequest
                    }
                    client.get("$base/hold_sales/details/shortfall") { bearerAuth(token) }.status shouldBe
                        HttpStatusCode.Conflict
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
                        shouldThrow<AutomationException> { runtime.closer.close(id, f.caller) }.code shouldBe
                            ErrorCode.CLOSE_NOT_READY
                        transaction { RunRouteRows.selectAll().count() } shouldBe 0L
                    } finally {
                        proceed.complete(Unit)
                    }
                    requireNotNull(evaluation.await())
                        .verdict.routes
                        .getValue("hold_sales")
                        .rowCount shouldBe 1L
                    val closed = runtime.closer.close(id, f.caller)
                    runtime.closer.close(id, f.caller) shouldBe closed
                    transaction { RunRouteRows.selectAll().count() } shouldBe 1L
                }
            } finally {
                runtime.shutdown()
                f.close()
            }
        }

        "terminal time gates route history before maintenance purges only expired keys" {
            val f = routeFixture(mapOf("hold_sales" to listOf(listOf("219990304", "price difference"))))
            val runtime = f.start()
            try {
                val id = openRun(runtime, f)
                f.base.now = f.base.now.plusSeconds(2)
                runtime.closer.close(id, f.caller)
                val closedAt = f.base.now
                f.base.now = closedAt.plusSeconds(2)
                val fresh = openRun(runtime, f, key = "retained")
                runtime.closer.close(fresh, f.caller)
                val base = "/automation/runs/$id"
                val token = realm.person()
                routeApi(runtime, realm) {
                    f.base.now = closedAt.plus(Duration.ofDays(f.config.retention.protocolDays)).minusSeconds(1)
                    page("$base/routes/hold_sales", token)["rowCount"] shouldBe JsonPrimitive(1)
                    f.base.now = f.base.now.plusSeconds(1)
                    val statusBefore = page(base, token)
                    val batchBefore = page("$base/batch", token)
                    val closeBefore = runtime.closer.close(id, f.caller)
                    statusBefore["routeHistory"] shouldBe JsonPrimitive("expired")
                    client.get("$base/protocol") { bearerAuth(token) }.status shouldBe HttpStatusCode.Gone
                    page(base, token) shouldBe statusBefore
                    page("$base/batch", token) shouldBe batchBefore
                    runtime.closer.close(id, f.caller) shouldBe closeBefore
                    unavailablePage("$base/routes/hold_sales", token)
                    checkDenied(base, realm, "hold_sales")
                    f.ledger.purgeExpiredRouteHistory()
                    f.ledger.purgeExpiredRouteHistory()
                    transaction { RunRouteRows.selectAll().where { RunRouteRows.run eq id }.count() } shouldBe 0L
                    transaction { RunRouteRows.selectAll().where { RunRouteRows.run eq fresh }.count() } shouldBe 1L
                    page("/automation/runs/$fresh/routes/hold_sales", token)["rowCount"] shouldBe JsonPrimitive(1)
                    val expired = page(base, token)
                    expired["routeHistory"] shouldBe JsonPrimitive("expired")
                    expired
                        .getValue("verdict")
                        .jsonObject
                        .getValue("routes")
                        .jsonObject
                        .getValue("hold_sales")
                        .jsonObject["rowCount"] shouldBe JsonPrimitive(1)
                }
            } finally {
                runtime.shutdown()
                f.close()
            }
        }

        "on_route suppresses a silent run and retains a run with a non-none route" {
            for (fired in listOf(false, true)) {
                val order = listOf("219990304", "price difference")
                val f =
                    routeFixture(
                        mapOf("none" to listOf(order), "hold_sales" to if (fired) listOf(order) else emptyList()),
                        policy = "on_route",
                    )
                val runtime = f.start()
                try {
                    val id = openRun(runtime, f, key = "on-route-$fired")
                    val base = "/automation/runs/$id"
                    val token = realm.person()
                    routeApi(runtime, realm) {
                        val none = page("$base/routes/none", token)
                        val sales = page("$base/routes/hold_sales", token)
                        runtime.closer.close(id, f.caller)
                        if (fired) {
                            page(base, token)["routeHistory"] shouldBe JsonPrimitive("available")
                            page("$base/routes/none", token) shouldBe none
                            page("$base/routes/hold_sales", token) shouldBe sales
                        } else {
                            page(base, token)["routeHistory"] shouldBe JsonPrimitive("suppressed")
                            unavailablePage("$base/routes/none", token)
                            unavailablePage("$base/routes/hold_sales", token)
                            checkDenied(base, realm, "none")
                        }
                        transaction { RunRouteRows.selectAll().where { RunRouteRows.run eq id }.count() } shouldBe
                            if (fired) 2L else 0L
                    }
                } finally {
                    runtime.shutdown()
                    f.close()
                }
            }
        }

        "a legacy closed verdict remains unrecorded and a failed evaluation supplies no route rows" {
            val f = routeFixture(mapOf("hold_sales" to emptyList()), restricted = true)
            val runtime = f.start()
            try {
                val legacy =
                    f.ledger
                        .claimRun(
                            RunOpen("release_order", callerSubject = f.caller.sub, dryRun = true),
                        ).runId
                val verdict = VerdictSummary(mapOf("hold_sales" to RouteSummary(1, "saved")), 0)
                f.ledger.completeEvaluation(
                    legacy,
                    EvaluationResult(verdict, emptyList()),
                    PreviewPlan(UUID.randomUUID().toString(), legacy.toString(), emptyList(), emptyList()),
                )
                f.ledger.closePreview(legacy, f.caller.sub)

                val failed =
                    UUID.fromString(
                        runtime.sessions
                            .open("release_order", allOrders(f), f.caller)
                            .response.runId,
                    )
                shouldThrow<AutomationException> { runtime.sessions.evaluate(failed, f.caller) }.code shouldBe
                    ErrorCode.RESTRICTED_VIEW
                val token = realm.person()
                routeApi(runtime, realm) {
                    val base = "/automation/runs/$legacy"
                    val old = page(base, token)
                    old["routeHistory"] shouldBe JsonPrimitive("unrecorded")
                    Json.decodeFromJsonElement<VerdictSummary>(old.getValue("verdict")) shouldBe verdict
                    unavailablePage("$base/routes/hold_sales", token)
                    checkDenied(base, realm, "hold_sales")

                    val deniedRun = "/automation/runs/$failed"
                    val failure = page(deniedRun, token)
                    failure["status"] shouldBe JsonPrimitive("failed")
                    failure["error"] shouldBe buildJsonObject { put("code", "restricted-view") }
                    failure["guards"] shouldBe
                        Json.encodeToJsonElement(listOf(GuardResult("restricted-view", "placed", "refused")))
                    failure["verdict"] shouldBe JsonNull
                    failure["routeHistory"] shouldBe null
                    checkDenied(deniedRun, realm, "hold_sales")
                }
                transaction { RunRouteRows.selectAll().count() } shouldBe 0L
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
    restricted: Boolean = false,
    extra: List<ManifestColumn> = emptyList(),
): DurableRuntimeFixture {
    val columns =
        listOf(ManifestColumn("order_number", "text")) +
            listOfNotNull(ManifestColumn("customer", "bigint").takeIf { composite }) +
            ManifestColumn("verdict_reason", "text")
    val keyWidth = columns.size - 1
    // A route output may project more than the key and the reason; candidates keep the narrow shape.
    val routeColumns = columns.take(keyWidth) + extra + columns.last()
    val candidates =
        rows.values
            .flatten()
            .map { it.take(keyWidth) + null }
            .distinct()
    return DurableRuntimeFixture(
        beforeRead = beforeRead,
        queryWarnings = { if (restricted) setOf("security_predicate_applied") else emptySet() },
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
                                        island.outputs.single().copy(
                                            port = name,
                                            file = "$name.sql",
                                            columns = routeColumns,
                                        )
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
            if (request.source ==
                "candidates"
            ) {
                Table(columns, candidates)
            } else {
                Table(routeColumns, rows.getValue(request.source))
            }
        },
    )
}

private suspend fun openRun(
    runtime: RunRuntime,
    f: DurableRuntimeFixture,
    key: String? = null,
): UUID {
    val id =
        UUID.fromString(
            runtime.sessions
                .open("release_order", allOrders(f).copy(idempotencyKey = key), f.caller)
                .response.runId,
        )
    requireNotNull(runtime.sessions.evaluate(id, f.caller))
    return id
}

private fun allOrders(f: DurableRuntimeFixture) = f.request.copy(port = buildJsonObject { put("none", true) })

internal fun routeApi(
    runtime: RunRuntime,
    realm: TestRealm,
    block: suspend ApplicationTestBuilder.() -> Unit,
) = testApplication {
    application {
        install(ContentNegotiation) { json(Json { encodeDefaults = true }) }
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

private suspend fun ApplicationTestBuilder.unavailablePage(
    path: String,
    token: String,
) {
    val response = client.get(path) { bearerAuth(token) }
    response.status shouldBe HttpStatusCode.Conflict
    Json.parseToJsonElement(response.bodyAsText()).jsonObject["error"]!!.jsonObject["code"] shouldBe
        JsonPrimitive("run-closed")
}

private suspend fun ApplicationTestBuilder.checkDenied(
    base: String,
    realm: TestRealm,
    route: String,
) {
    val stranger = realm.person(subject = "another-subject")
    for (path in listOf(base, "$base/routes/$route", "$base/routes/missing")) {
        val response = client.get(path) { bearerAuth(stranger) }
        response.status shouldBe HttpStatusCode.Forbidden
        Json.parseToJsonElement(response.bodyAsText()) shouldBe
            Json.parseToJsonElement(
                """{"error":{"code":"identity","message":"the run is not available to this caller","detail":null}}""",
            )
    }
}
