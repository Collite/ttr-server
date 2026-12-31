// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.comparables.shouldBeGreaterThan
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
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.tatrman.automation.api.ownRoles
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.MutableClock
import org.tatrman.automation.api.durableRunRoutes
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.config.RetentionConfig
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.ledger.OldBatch
import org.tatrman.automation.ledger.OldRuns
import org.tatrman.automation.ledger.RunOpen
import org.tatrman.automation.ledger.RunOutput
import org.tatrman.automation.ledger.RunProtocol
import org.tatrman.automation.ledger.RunRouteRows
import org.tatrman.automation.ledger.Runs
import org.tatrman.automation.ledger.StagingRetention
import org.tatrman.automation.protocol.ProtocolRecorder
import org.tatrman.automation.protocol.ProtocolRetention
import org.tatrman.automation.protocol.compared
import org.tatrman.automation.protocol.withoutProtocolOf
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.automation.staging.StagingSweeper
import org.tatrman.automation.writer.ApplyRow
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** The status and the route rows of the recipe runs that older versions left, over the service's own routes. */
class RouteHistorySpec :
    StringSpec({
        LedgerTestDb.ready()
        val realm = TestRealm()
        val token = realm.person()
        val retention = RetentionConfig(24, 1, 400)
        val opened = Instant.parse("2026-10-23T12:00:00Z")
        val clock = MutableClock(opened)
        val ledger = Ledger(Duration.ofMinutes(30), clock)
        beforeEach {
            LedgerTestDb.reset()
            clock.now = opened
        }
        afterSpec { realm.close() }

        /** The deletion of protocols, whose number begins to stand now. */
        fun begun() = ProtocolRetention(LedgerTestDb.ready().getDataSource(), clock, 400).also { it.begin() }

        fun order(
            number: String,
            reason: String?,
        ) = buildJsonObject {
            put("order_number", number)
            put("verdict_reason", reason)
        }

        /** What a page answers for a stored row. */
        fun served(row: JsonObject) = JsonObject(row + ("detail" to JsonObject(emptyMap())))

        /** An evaluated run; [stored] false = of a version that kept no route rows. */
        fun evaluated(
            routes: Map<String, List<JsonObject>>,
            stored: Boolean = true,
            batch: OldBatch = OldBatch(emptyList()),
        ): UUID {
            val id =
                ledger
                    .claimRun(
                        RunOpen(
                            "release_order",
                            callerSubject = "sub-maya",
                            dryRun = batch.rows.isEmpty(),
                            openingProtocol = buildJsonObject { put("event", "opened") },
                        ),
                    ).runId
            val summaries = routes.mapValues { RouteSummary(it.value.size.toLong(), "saved") }
            OldRuns.evaluated(
                id,
                EvaluationResult(VerdictSummary(summaries, 0), emptyList()),
                clock.now,
                batch,
                routes.takeIf { stored },
            )
            return id
        }

        fun closed(
            routes: Map<String, List<JsonObject>>,
            stored: Boolean = true,
        ) = evaluated(routes, stored).also { OldRuns.close(it, "preview", clock.now) }

        "saved release_morning Sales and AR pages survive close, staging purge and restart" {
            // The two disposable orders and public reasons from the saved release_order recipe.
            val routes =
                linkedMapOf(
                    "hold_sales" to listOf(order("219990304", "stock shortfall or price difference")),
                    "hold_ar" to listOf(order("219990305", "overdue invoices")),
                    "release_confirmed" to emptyList(),
                    "release" to emptyList(),
                )
            val id = closed(routes)
            val root = Files.createTempDirectory("au-route-history")
            val store = LocalStagingStore(root)
            store.putIfAbsent("runs/$id/way.rows.arrow", byteArrayOf(1))
            OldRuns.output(RunOutput(id, "way", "rows", 1, 1, "runs/$id/way.rows.arrow", "sha256:x"))
            val base = "/automation/runs/$id"
            val expected = linkedMapOf<String, JsonObject>()
            readApi(ledger, realm) {
                for (route in listOf("hold_sales", "hold_ar")) {
                    val stored = page("$base/routes/$route", token)
                    stored["rowCount"] shouldBe JsonPrimitive(1)
                    stored.getValue("rows").jsonArray.single() shouldBe served(routes.getValue(route).single())
                    expected["$base/routes/$route"] = stored
                }
                page(base, token)["routeHistory"] shouldBe JsonPrimitive("available")
            }
            clock.now = clock.now.plus(Duration.ofHours(2))
            StagingSweeper(StagingRetention(retention, clock), store).sweep()
            Files.exists(root.resolve("runs/$id")) shouldBe false
            readApi(Ledger(Duration.ofMinutes(30), clock), realm) {
                for ((path, stored) in expected) page(path, token) shouldBe stored
                page(base, token)["routeHistory"] shouldBe JsonPrimitive("available")
                checkDenied(base, realm, "hold_sales")
            }
        }

        "a route row is answered with every column it was stored with, also when it has only its key and its reason" {
            val wide =
                buildJsonObject {
                    put("order_number", "219990304")
                    put("customer_email", "sales@example.test")
                    put("quantity", 3)
                    put("verdict_reason", "stock shortfall")
                }
            val empty =
                buildJsonObject {
                    put("order_number", "219990306")
                    put("customer_email", JsonNull)
                    put("quantity", 1)
                    put("verdict_reason", JsonNull)
                }
            val narrow = order("219990307", "stock shortfall")
            val id = closed(mapOf("hold_sales" to listOf(wide, empty, narrow)))
            readApi(ledger, realm) {
                page("/automation/runs/$id/routes/hold_sales", token)
                    .getValue("rows")
                    .jsonArray
                    .map { it.jsonObject } shouldBe listOf(wide, empty, narrow).map(::served)
            }
        }

        "a tiny page distinguishes a composite key route from an empty route" {
            fun line(
                customer: Long,
                reason: String?,
            ) = buildJsonObject {
                put("order_number", "01")
                put("customer", customer)
                put("verdict_reason", reason)
            }
            val rows = listOf(line(2, "first"), line(1, null))
            val id = closed(linkedMapOf("hold_sales" to rows, "release" to emptyList()))
            val base = "/automation/runs/$id/routes"
            readApi(ledger, realm) {
                for ((offset, row) in rows.withIndex()) {
                    val page = page("$base/hold_sales?offset=$offset&limit=1", token)
                    page["rowCount"] shouldBe JsonPrimitive(2)
                    page["truncated"] shouldBe JsonPrimitive(true)
                    page.getValue("rows").jsonArray.single() shouldBe served(row)
                }
                val empty = page("$base/release?limit=1", token)
                empty["rowCount"] shouldBe JsonPrimitive(0)
                empty["rows"] shouldBe JsonArray(emptyList())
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
            }
        }

        "terminal time gates route history before the deletion takes only what is over its time" {
            val routes = mapOf("hold_sales" to listOf(order("219990304", "price difference")))
            val retention = begun()
            val id = closed(routes)
            clock.now = opened.plusSeconds(2)
            val fresh = closed(routes)
            val base = "/automation/runs/$id"
            readApi(ledger, realm) {
                clock.now = opened.plus(Duration.ofDays(400)).minusSeconds(1)
                page("$base/routes/hold_sales", token)["rowCount"] shouldBe JsonPrimitive(1)
                clock.now = clock.now.plusSeconds(1)
                val statusBefore = page(base, token)
                val batchBefore = page("$base/batch", token)
                statusBefore["routeHistory"] shouldBe JsonPrimitive("expired")
                val operator = realm.person(username = "operator", roles = listOf("ops"))
                client.get("$base/protocol") { bearerAuth(operator) }.status shouldBe HttpStatusCode.Gone
                page(base, token) shouldBe statusBefore
                page("$base/batch", token) shouldBe batchBefore
                unavailablePage("$base/routes/hold_sales", token)
                checkDenied(base, realm, "hold_sales")
                LedgerTestDb.ranUntil(clock.now)
                retention.pass() shouldBe 1
                retention.pass() shouldBe 0
                routeRows(id) shouldBe 0L
                routeRows(fresh) shouldBe 1L
                page("/automation/runs/$fresh/routes/hold_sales", token)["rowCount"] shouldBe JsonPrimitive(1)
                // How many rows a route had was read from the protocol, so it is gone too.
                val expired = page(base, token)
                expired["routeHistory"] shouldBe JsonPrimitive("expired")
                expired - "verdict" shouldBe statusBefore - "verdict"
                unavailablePage("$base/routes/hold_sales", token)
            }
        }

        "the route rows go together with the protocol, and what is left of the run is still answered" {
            val routes = mapOf("hold_sales" to listOf(order("219990304", "price difference")))
            val id = closed(routes)
            val retention = begun()
            clock.now = opened.plus(Duration.ofDays(400))
            LedgerTestDb.ranUntil(clock.now)
            val base = "/automation/runs/$id"
            readApi(ledger, realm) {
                retention.pass() shouldBe 1
                routeRows(id) shouldBe 0L
                transaction { RunProtocol.selectAll().where { RunProtocol.run eq id }.count() } shouldBe 0L
                page(base, token)["routeHistory"] shouldBe JsonPrimitive("expired")
                unavailablePage("$base/routes/hold_sales", token)
            }
        }

        "with the protocol of a failed waiting run its route rows go, and nothing else of any run" {
            val order = buildJsonObject { put("order_number", "219990304") }
            val set = buildJsonObject { put("held_for", "Sales") }
            val held = ApplyRow(1, "er.entity.order", "update", order, set = set, group = order)

            fun failed(): UUID {
                val run = evaluated(mapOf("hold_sales" to listOf(order)), batch = OldBatch(listOf(held)))
                OldRuns.close(run, "held", clock.now)
                ledger.failWaitingRuns() shouldBe listOf(run)
                return run
            }

            val id = failed()
            clock.now = opened.plusSeconds(1)
            val fresh = failed()
            val before = LedgerTestDb.everything()
            for (table in listOf("batches", "batch_rows", "run_route_rows", "run_protocol")) {
                withClue(table) { before.getValue(table).size shouldBeGreaterThan 1 }
            }
            val retention = begun()
            clock.now = opened.plus(Duration.ofDays(400))
            LedgerTestDb.ranUntil(clock.now)
            retention.pass() shouldBe 1
            LedgerTestDb.everything().compared(id) shouldBe before.withoutProtocolOf(id).compared(id)
            readApi(ledger, realm) {
                page("/automation/runs/$id", token)["routeHistory"] shouldBe JsonPrimitive("expired")
                unavailablePage("/automation/runs/$id/routes/hold_sales", token)
                page("/automation/runs/$fresh", token)["routeHistory"] shouldBe JsonPrimitive("available")
            }
        }

        "the pages of a failed waiting run stay readable until their retention ends, then the deletion takes them" {
            val retention = begun()
            val order = buildJsonObject { put("order_number", "219990304") }
            val held =
                ApplyRow(
                    1,
                    "er.entity.order",
                    "update",
                    order,
                    set = buildJsonObject { put("held_for", "Sales") },
                    group = order,
                )
            val id = evaluated(mapOf("hold_sales" to listOf(order)), batch = OldBatch(listOf(held)))
            OldRuns.close(id, "held", clock.now)
            val base = "/automation/runs/$id"
            readApi(ledger, realm) {
                page(base, token)["status"] shouldBe JsonPrimitive("waiting")
                val stored = page("$base/routes/hold_sales", token)
                stored["rowCount"] shouldBe JsonPrimitive(1)

                ledger.failWaitingRuns() shouldBe listOf(id)
                val failed = page(base, token)
                failed["status"] shouldBe JsonPrimitive("failed")
                failed["routeHistory"] shouldBe JsonPrimitive("available")
                page("$base/routes/hold_sales", token) shouldBe stored
                page("$base/batch", token).getValue("rows").jsonArray.size shouldBe 1
                checkDenied(base, realm, "hold_sales")

                clock.now = opened.plus(Duration.ofDays(400)).plusSeconds(1)
                page(base, token)["routeHistory"] shouldBe JsonPrimitive("expired")
                unavailablePage("$base/routes/hold_sales", token)
                LedgerTestDb.ranUntil(clock.now)
                retention.pass() shouldBe 1
                routeRows(id) shouldBe 0L
            }
        }

        "a run whose rows were suppressed at its close says so and has no page" {
            val id =
                closed(mapOf("none" to listOf(order("219990304", "price difference")), "hold_sales" to emptyList()))
            transaction {
                exec("DELETE FROM automation.run_route_rows WHERE run = '$id'")
                Runs.update({ Runs.id eq id }) { it[routeHistory] = "suppressed" }
            }
            val base = "/automation/runs/$id"
            readApi(ledger, realm) {
                page(base, token)["routeHistory"] shouldBe JsonPrimitive("suppressed")
                unavailablePage("$base/routes/none", token)
                unavailablePage("$base/routes/hold_sales", token)
                checkDenied(base, realm, "none")
            }
        }

        "a legacy closed verdict remains unrecorded and a failed evaluation supplies no route rows" {
            val legacy = closed(mapOf("hold_sales" to listOf(order("219990304", "price difference"))), stored = false)
            val failed = ledger.claimRun(RunOpen("release_order", callerSubject = "sub-maya")).runId
            OldRuns.fail(failed, "restricted-view", clock.now, "placed")
            readApi(ledger, realm) {
                val base = "/automation/runs/$legacy"
                val old = page(base, token)
                old["routeHistory"] shouldBe JsonPrimitive("unrecorded")
                Json.decodeFromJsonElement<VerdictSummary>(old.getValue("verdict")) shouldBe
                    VerdictSummary(mapOf("hold_sales" to RouteSummary(1, "saved")), 0)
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
        }
    })

private fun routeRows(run: UUID): Long =
    transaction { RunRouteRows.selectAll().where { RunRouteRows.run eq run }.count() }

private fun readApi(
    ledger: Ledger,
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
        routing {
            authenticate(AUTOMATION_AUTH) {
                durableRunRoutes(
                    RunStatusReader(ledger),
                    ProtocolRecorder(ledger),
                    displayRows = 200,
                    protocolRoles = setOf("ops"),
                    gate = ownRoles(verifier),
                )
            }
        }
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
