// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.routing.HttpMethodRouteSelector
import io.ktor.server.routing.getAllRoutes
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.ledger.*
import org.tatrman.automation.protocol.ProtocolDocument
import org.tatrman.automation.runner.*
import java.net.URI
import java.nio.file.Files
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.tatrman.automation.writer.ApplyRow

/** The real production module, migrations, auth and ledger; no test-only routing or runtime assembly. */
class ApplicationReadersSpec :
    StringSpec({
        val db = LedgerTestDb.ready()
        val realm = TestRealm()
        val staging = Files.createTempDirectory("au-application-readers-")
        val clock = Clock.systemUTC()
        val ledger = Ledger(Duration.ofMinutes(30), clock)
        val token = realm.person()
        val operator = realm.person(username = "operator", roles = listOf("ops"))
        // A separate owned application pool on the fixture's server. Module shutdown closes that pool;
        // restore the fixture's Exposed default afterwards so other component specs keep their own pool.
        val jdbc = db.getConnection().use { URI(it.metaData.url.removePrefix("jdbc:")) }
        val config =
            ConfigFactory
                .parseString(
                    """
                    automation.db {
                        host = "${jdbc.host}"
                        port = "${jdbc.port}"
                        database = "automation"
                        user = "automation"
                        password = "automation"
                    }
                    automation.door.queryUrl = "127.0.0.1:1"
                    automation.door.metadataUrl = "127.0.0.1:1"
                    automation.auth.jwksUrl = "${realm.jwksUrl}"
                    automation.auth.issuer = "${TestRealm.ISSUER}"
                    automation.auth.audience = "${TestRealm.AUDIENCE}"
                    automation.ops.roles = ["ops"]
                    automation.staging.path = "${staging.toString().replace("\\", "\\\\")}"
                    telemetry.enabled = false
                    """.trimIndent(),
                ).withFallback(ConfigFactory.parseResources("application.conf"))
                .resolve()
        beforeEach { LedgerTestDb.reset() }
        afterSpec {
            realm.close()
            staging.toFile().deleteRecursively()
        }

        suspend fun api(
            overrides: String = "",
            block: suspend ApplicationTestBuilder.(Application) -> Unit,
        ) {
            try {
                testApplication {
                    lateinit var installed: Application
                    application {
                        module(ConfigFactory.parseString(overrides).withFallback(config).resolve())
                        installed = this
                    }
                    startApplication()
                    block(installed)
                }
            } finally {
                Database.connect(db.getDataSource())
            }
        }

        fun open(subject: String? = "sub-maya"): UUID =
            ledger
                .claimRun(
                    RunOpen(
                        "release_order",
                        program = "morning_release",
                        deployment = "native",
                        bundle = "original-bundle",
                        caller = "maya",
                        callerSubject = subject,
                        dryRun = true,
                        asOf = clock.instant(),
                        openingProtocol = buildJsonObject { put("event", "opened") },
                    ),
                ).runId

        fun completed(): UUID {
            val id = open()
            val key = buildJsonObject { put("order_number", 9007199254740993L) }
            val row = JsonObject(key + ("amount" to Json.parseToJsonElement("4.560000000000000001")))
            val now = clock.instant()
            OldRuns.evaluated(
                id,
                EvaluationResult(VerdictSummary(emptyMap(), 0), emptyList()),
                now,
                OldBatch(listOf(ApplyRow(1, "er.entity.release_order_verdict", "insert", key, row = row))),
            )
            OldRuns.close(id, "preview", now)
            return id
        }

        "production readers serve closed pinned evidence and exact values after application restart" {
            val id = completed()
            repeat(2) {
                api { _ ->
                    val status = client.get("/automation/runs/$id") { bearerAuth(token) }
                    status.status shouldBe HttpStatusCode.OK
                    status.headers[HttpHeaders.RetryAfter] shouldBe null
                    val progress = Json.decodeFromString<RunProgress>(status.bodyAsText())
                    progress.status shouldBe "closed"
                    progress.recipe shouldBe "release_order"
                    progress.bundle shouldBe "original-bundle"
                    progress.dryRun shouldBe true
                    val protocol = client.get("/automation/runs/$id/protocol") { bearerAuth(operator) }
                    protocol.status shouldBe HttpStatusCode.OK
                    val document = Json.decodeFromString<ProtocolDocument>(protocol.bodyAsText())
                    document.schema shouldBe "protocol/v1"
                    document.sections.keys.toList() shouldBe ProtocolSection.entries.map { it.wire }
                    val lifecycle = document.sections.getValue("automation")
                    lifecycle.map { it.seq } shouldBe listOf(1, 2, 3)
                    lifecycle[0].payload.jsonObject["event"] shouldBe JsonPrimitive("opened")
                    lifecycle[0].payload.jsonObject.containsKey("effectiveParameters") shouldBe false
                    lifecycle[1].payload.jsonObject["event"] shouldBe JsonPrimitive("closed")
                    lifecycle[2].payload.jsonObject["sealed"] shouldBe JsonPrimitive(true)
                    val batch = client.get("/automation/runs/$id/batch") { bearerAuth(token) }
                    batch.status shouldBe HttpStatusCode.OK
                    val row = Json.decodeFromString<RunBatchPlan>(batch.bodyAsText()).rows.single()
                    row.key!!["order_number"]!!.jsonPrimitive.content shouldBe "9007199254740993"
                    row.row!!["amount"]!!.jsonPrimitive.content shouldBe "4.560000000000000001"
                    client.get("/automation/") { bearerAuth(token) }.status shouldBe HttpStatusCode.OK
                    client.get("/ready").status shouldBe HttpStatusCode.OK
                }
            }
        }

        "the status, the batch and the route rows of an old run are answered word for word" {
            val started = Instant.now().truncatedTo(ChronoUnit.DAYS)
            val at = started.plusSeconds(90)
            val first = buildJsonObject { put("order_number", "4711") }
            val second = buildJsonObject { put("order_number", "4713") }
            val run =
                Ledger(Duration.ofMinutes(30), Clock.fixed(started, ZoneOffset.UTC))
                    .claimRun(
                        RunOpen(
                            "release_order",
                            program = "morning_release",
                            deployment = "native",
                            bundle = "original-bundle",
                            fpText = "text",
                            fpValues = "values",
                            fpProgram = "program",
                            fpDeployment = "deployment",
                            modelFp = "model",
                            asOf = started,
                            author = "po",
                            runAs = "automation_decider",
                            caller = "maya",
                            callerSubject = "sub-maya",
                            openingProtocol = buildJsonObject { put("event", "opened") },
                        ),
                    ).runId
            val batch =
                OldBatch(
                    listOf(
                        ApplyRow(
                            1,
                            "er.entity.release_order_verdict",
                            "insert",
                            first,
                            row = JsonObject(first + ("amount" to Json.parseToJsonElement("4.560000000000000001"))),
                        ),
                        ApplyRow(
                            2,
                            "er.entity.order",
                            "transition",
                            first,
                            attribute = "state",
                            from = listOf("placed", "held"),
                            to = JsonPrimitive("released"),
                            history = true,
                        ),
                        ApplyRow(
                            3,
                            "er.entity.order",
                            "update",
                            second,
                            set = buildJsonObject { put("held_for", "Sales") },
                            group = second,
                        ),
                    ),
                    listOf(
                        DryRunAction(
                            first,
                            "release",
                            "release",
                            "transition",
                            buildJsonObject { put("order", "4711") },
                            listOf(2),
                            "would release order 4711",
                            dryRun = false,
                        ),
                        DryRunAction(
                            second,
                            "hold",
                            "hold",
                            "transition",
                            buildJsonObject { put("department", "Sales") },
                            listOf(3),
                            dryRun = false,
                        ),
                    ),
                )
            OldRuns.evaluated(
                run,
                EvaluationResult(
                    VerdictSummary(
                        linkedMapOf(
                            "release" to RouteSummary(1, "arrow:release", mapOf("lines" to "arrow:lines")),
                            "hold" to RouteSummary(2, "arrow:hold"),
                        ),
                        1,
                    ),
                    listOf(GuardResult("restricted-view", "orders", "passed")),
                    "exclusive",
                    listOf(EvaluationWarning("route_padded", "hold", 2)),
                ),
                at,
                batch,
                mapOf(
                    "release" to listOf(JsonObject(first + ("verdict_reason" to JsonNull))),
                    "hold" to
                        listOf(second, first).map { JsonObject(it + ("verdict_reason" to JsonPrimitive("price"))) },
                ),
            )
            OldRuns.outcome(batch.id, 1, "applied")
            OldRuns.outcome(
                batch.id,
                2,
                "applied",
                evidence =
                    mapOf(
                        "prior" to buildJsonObject { put("state", "placed") },
                        "history_outcome" to JsonPrimitive("applied"),
                        "history_at" to JsonPrimitive("$at"),
                        "automation:request" to JsonPrimitive("request-1"),
                    ),
            )
            val decided = """{"at":"$at","by":"olga","decision":"reject"}"""
            OldRuns.outcome(
                batch.id,
                3,
                "skipped",
                "rejected",
                mapOf("decided" to Json.parseToJsonElement(decided)),
            )
            OldRuns.close(run, "committed", at)

            val key1 = """{"order_number":"4711"}"""
            val key2 = """{"order_number":"4713"}"""
            val status =
                """
                {"runId":"RUN","status":"closed",
                "verdict":{"routes":{"hold":{"rowCount":2,"ref":"arrow:hold","detail":{}},
                "release":{"rowCount":1,"ref":"arrow:release","detail":{"lines":"arrow:lines"}}},"none":1},
                "guards":[{"code":"restricted-view","island":"orders","status":"passed"}],"mode":"exclusive",
                "protocolRef":"/automation/runs/RUN/protocol","recipe":"release_order","program":"morning_release",
                "deployment":"native","runAs":"automation_decider","author":"po","asOf":"$started",
                "bundle":"original-bundle","fingerprints":{"text":"text","values":"values","program":"program",
                "deployment":"deployment","model":"model"},"dryRun":false,"replayOf":null,"startedAt":"$started",
                "endedAt":"$at","error":null,"batch":{"id":"BATCH","state":"committed","rows":3,"held":0},
                "actions":[{"key":$key1,"route":"release","action":"release","sink":"transition",
                "arguments":{"order":"4711"},"batchRows":[2],"would":"would release order 4711","event":"preview",
                "dryRun":false,"decided":null},
                {"key":$key2,"route":"hold","action":"hold","sink":"transition","arguments":{"department":"Sales"},
                "batchRows":[3],"would":null,"event":"preview","dryRun":false,"decided":$decided}],
                "warnings":[{"code":"route_padded","port":"hold","rows":2}],"kind":"recipe","answer":null,
                "routeHistory":"available"}
                """
            val rows =
                """
                {"batch":"BATCH","run":"RUN","rows":[
                {"seq":1,"entity":"er.entity.release_order_verdict","op":"insert","key":$key1,
                "row":{"amount":4.560000000000000001,"order_number":"4711"},"set":null,"attribute":null,"from":[],
                "to":null,"history":null,"group":null},
                {"seq":2,"entity":"er.entity.order","op":"transition","key":$key1,"row":null,"set":null,
                "attribute":"state","from":["placed","held"],"to":"released","history":true,"group":null},
                {"seq":3,"entity":"er.entity.order","op":"update","key":$key2,"row":null,"set":{"held_for":"Sales"},
                "attribute":null,"from":[],"to":null,"history":null,"group":$key2}],
                "mode":"auto","statuses":[
                {"seq":1,"status":"applied","error":null,"prior":null,"history":null,"historyAt":null,"decided":null},
                {"seq":2,"status":"applied","error":null,"prior":{"state":"placed"},"history":"applied",
                "historyAt":"$at","decided":null},
                {"seq":3,"status":"skipped","error":"rejected","prior":null,"history":null,"historyAt":null,
                "decided":$decided}]}
                """
            val page =
                """
                {"rows":[{"order_number":"4713","verdict_reason":"price","detail":{}}],
                "rowCount":2,"ref":"/automation/runs/RUN/routes/hold","truncated":true}
                """
            api { _ ->
                for ((path, wanted) in listOf("" to status, "/batch" to rows, "/routes/hold?limit=1" to page)) {
                    val response = client.get("/automation/runs/$run$path") { bearerAuth(token) }
                    response.status shouldBe HttpStatusCode.OK
                    // Without the layout only: the order of the fields and the digits of a number stay.
                    val answer = Json.parseToJsonElement(response.bodyAsText()).toString()
                    answer.replace("$run", "RUN").replace("${batch.id}", "BATCH") shouldBe
                        wanted.lines().joinToString("") { it.trim() }
                }
            }
        }

        "production reader authentication ownership and input validation precede data disclosure" {
            val id = completed()
            val legacy = open(null)
            api { _ ->
                for (suffix in listOf("", "/batch")) {
                    client.get("/automation/runs/$id$suffix").status shouldBe HttpStatusCode.Unauthorized
                    client
                        .get("/automation/runs/$id$suffix") {
                            bearerAuth(realm.person(signWith = TestRealm.rsaPair()))
                        }.status shouldBe HttpStatusCode.Unauthorized
                    client.get("/automation/runs/not-a-uuid$suffix") { bearerAuth(token) }.status shouldBe
                        HttpStatusCode.BadRequest
                    val hidden =
                        listOf(id, legacy, UUID.randomUUID()).map { handle ->
                            val response =
                                client.get("/automation/runs/$handle$suffix") {
                                    bearerAuth(realm.person(subject = "another-subject"))
                                }
                            response.status shouldBe HttpStatusCode.Forbidden
                            response.bodyAsText()
                        }
                    hidden.distinct().size shouldBe 1
                    client
                        .get("/automation/runs/$id$suffix") {
                            bearerAuth(realm.person(username = "renamed", subject = "sub-maya"))
                        }.status shouldBe HttpStatusCode.OK
                    client.get("/automation/runs/$legacy$suffix") { bearerAuth(token) }.status shouldBe
                        HttpStatusCode.Forbidden
                }
            }
        }

        "a protocol is read with an operator's role and by nobody else" {
            val id = completed()
            val legacy = open(null)
            val reader = realm.service("metadata-fixture")
            api("""automation.ops.readerSubjects = ["sub-metadata-fixture"]""") { _ ->
                val path = "/automation/runs/$id/protocol"
                client.get("/automation/ops/policies.conf") { bearerAuth(reader) }.status shouldBe HttpStatusCode.OK
                client.get(path).status shouldBe HttpStatusCode.Unauthorized
                client
                    .get(path) { bearerAuth(realm.person(roles = listOf("ops"), signWith = TestRealm.rsaPair())) }
                    .status shouldBe HttpStatusCode.Unauthorized
                client.get("/automation/runs/not-a-uuid/protocol") { bearerAuth(operator) }.status shouldBe
                    HttpStatusCode.BadRequest
                val unknown = UUID.randomUUID()
                val hidden =
                    listOf(token, realm.person(subject = "another-subject"), reader)
                        .flatMap { bearer -> listOf(id, legacy, unknown).map { it to bearer } }
                        .plus(unknown to operator)
                        .map { (run, bearer) ->
                            val response = client.get("/automation/runs/$run/protocol") { bearerAuth(bearer) }
                            response.status shouldBe HttpStatusCode.Forbidden
                            response.bodyAsText()
                        }
                hidden.distinct().size shouldBe 1
                for (run in listOf(id, legacy)) {
                    client.get("/automation/runs/$run/protocol") { bearerAuth(operator) }.status shouldBe
                        HttpStatusCode.OK
                }
                client.get("$path?render=pt") { bearerAuth(operator) }.status shouldBe HttpStatusCode.NotImplemented
                client.get("$path?render=bad") { bearerAuth(operator) }.status shouldBe HttpStatusCode.BadRequest
                client.get("$path?render=pt") { bearerAuth(token) }.status shouldBe HttpStatusCode.Forbidden
            }
            // A sealed workflow run: it is answered in the sections of its own kind.
            val workflow = completed()
            transaction {
                exec(
                    "UPDATE automation.runs SET kind = 'workflow', client = 'c', request_id = 'r', " +
                        "content_hash = 'h', key = '{}', workflow = 'w', deadline = now(), sealed_at = now(), " +
                        "result = '{}', caller_subject = NULL WHERE id = '$workflow'",
                )
            }
            api { _ ->
                val served = client.get("/automation/runs/$workflow/protocol") { bearerAuth(operator) }
                served.status shouldBe HttpStatusCode.OK
                val document = Json.parseToJsonElement(served.bodyAsText()).jsonObject
                document["schema"] shouldBe JsonPrimitive("protocol/v2")
                document
                    .getValue("sections")
                    .jsonObject.keys
                    .toList() shouldBe
                    listOf("request", "admission", "cancel", "pins", "step", "result", "addendum")
                val hidden =
                    listOf(workflow, id, UUID.randomUUID()).map { run ->
                        val response = client.get("/automation/runs/$run/protocol") { bearerAuth(token) }
                        Triple(response.status, response.bodyAsText(), response.headers.names())
                    }
                hidden.distinct().size shouldBe 1
                hidden.first().first shouldBe HttpStatusCode.Forbidden
            }
            api("automation.ops.roles = []") { _ ->
                for (bearer in listOf(operator, token)) {
                    client.get("/automation/runs/$id/protocol") { bearerAuth(bearer) }.status shouldBe
                        HttpStatusCode.Forbidden
                }
            }
        }

        "production polling is observation only even with the runtime installed" {
            val id = open()
            api { _ ->
                repeat(2) {
                    val response = client.get("/automation/runs/$id") { bearerAuth(token) }
                    response.status shouldBe HttpStatusCode.OK
                    response.headers[HttpHeaders.RetryAfter] shouldBe "15"
                    Json.decodeFromString<RunProgress>(response.bodyAsText()).status shouldBe "open"
                    client.get("/automation/runs/$id/batch") { bearerAuth(token) }.status shouldBe
                        HttpStatusCode.Conflict
                }
            }
            runStatus(id) shouldBe RunStatus.OPEN
            transaction {
                RunProtocol.selectAll().count() shouldBe 1L
                RunEvaluations.selectAll().count() shouldBe 0L
                RunOutputs.selectAll().count() shouldBe 0L
                Batches.selectAll().count() shouldBe 0L
            }
        }

        "historical protocol GET discloses expiry only to an operator and preserves renderer errors" {
            val id = completed()
            val legacy = open(null)
            val ended = clock.instant().minus(Duration.ofDays(401)).atOffset(ZoneOffset.UTC)
            transaction {
                Runs.update({ Runs.id eq id }) { it[endedAt] = ended }
                Runs.update({ Runs.id eq legacy }) {
                    it[status] = RunStatus.CLOSED.wire
                    it[endedAt] = ended
                }
            }
            api { _ ->
                val path = "/automation/runs/$id/protocol"
                val other = realm.person(username = "maya", subject = "different-subject")

                fun error(body: String): JsonObject {
                    val envelope = Json.parseToJsonElement(body).jsonObject
                    return envelope.getValue("error").jsonObject
                }

                client.get(path).status shouldBe HttpStatusCode.Unauthorized
                client.get("/automation/runs/not-a-uuid/protocol") { bearerAuth(token) }.status shouldBe
                    HttpStatusCode.BadRequest
                val hidden =
                    listOf(
                        path to other,
                        "$path?render=pt" to other,
                        "$path?render=bad" to other,
                        path to token,
                        "/automation/runs/$legacy/protocol" to token,
                        "/automation/runs/${UUID.randomUUID()}/protocol" to token,
                        "/automation/runs/${UUID.randomUUID()}/protocol" to operator,
                    ).map { (url, bearer) ->
                        val response = client.get(url) { bearerAuth(bearer) }
                        response.status shouldBe HttpStatusCode.Forbidden
                        response.bodyAsText()
                    }
                hidden.distinct().size shouldBe 1
                error(hidden.first()).getValue("code") shouldBe JsonPrimitive("identity")

                val pt = client.get("$path?render=pt") { bearerAuth(operator) }
                pt.status shouldBe HttpStatusCode.NotImplemented
                error(pt.bodyAsText()).getValue("code") shouldBe
                    JsonPrimitive("protocol-renderer-unavailable")
                val invalid = client.get("$path?render=bad") { bearerAuth(operator) }
                invalid.status shouldBe HttpStatusCode.BadRequest
                error(invalid.bodyAsText()).getValue("code") shouldBe
                    JsonPrimitive("bad-request")

                for (url in listOf(path, "$path?render=raw", "/automation/runs/$legacy/protocol")) {
                    val response = client.get(url) { bearerAuth(operator) }
                    response.status shouldBe HttpStatusCode.Gone
                    error(response.bodyAsText()).filterValues { it != JsonNull } shouldBe
                        buildJsonObject {
                            put("code", "protocol-expired")
                            put("message", "the protocol is outside the historical read window")
                        }
                }
            }
        }

        "mounted protocol GET uses both the configured window and the service clock" {
            val id = completed()
            transaction {
                Runs.update({ Runs.id eq id }) {
                    it[endedAt] = clock.instant().minus(Duration.ofHours(13)).atOffset(ZoneOffset.UTC)
                }
            }
            val path = "/automation/runs/$id/protocol"
            api(overrides = "automation.retention.protocolDays = 2") { _ ->
                client.get(path) { bearerAuth(operator) }.status shouldBe HttpStatusCode.OK
                // The start keeps the number, from which its seven days are counted.
                LedgerTestDb.everything().getValue("protocol_retention").single()["days"] shouldBe JsonPrimitive(2)
            }
            api(overrides = "automation.clock.skew = 36h") { _ ->
                client.get(path) { bearerAuth(operator) }.status shouldBe HttpStatusCode.OK
            }
            api(overrides = "automation.retention.protocolDays = 2\nautomation.clock.skew = 36h") { _ ->
                client.get(path) { bearerAuth(operator) }.status shouldBe HttpStatusCode.Gone
            }
        }

        "every route that takes a body has a limit for it" {
            api("automation { devRoutes = true, maxRequestBytes = 65536 }") { installed ->
                val taking = listOf(HttpMethod.Post, HttpMethod.Put, HttpMethod.Patch, HttpMethod.Delete)
                // What is no part of a path stands in parentheses.
                val noPath = Regex("""/\([^)]*\)""")
                val name = Regex("""\{\w+}""")
                val routes =
                    installed.routing { }.getAllRoutes().mapNotNull { route ->
                        val method = (route.selector as? HttpMethodRouteSelector)?.method
                        val path = route.toString().replace(noPath, "").replace(name, "x")
                        (method to path).takeIf { method in taking && path.startsWith("/automation") }
                    }
                val refused =
                    routes.associateWith { (method, path) ->
                        client
                            .request(path) {
                                this.method = checkNotNull(method)
                                bearerAuth(operator)
                                contentType(ContentType.Application.Json)
                                setBody(" ".repeat(65_537))
                            }.status
                    }
                refused.filterValues { it != HttpStatusCode.PayloadTooLarge }.keys.map { it.second } shouldBe
                    // It counts for itself.
                    listOf("/automation/runs/import")
                refused.keys.map { it.second } shouldContainAll
                    listOf(
                        "/automation/requests",
                        "/automation/operations/x/call",
                        "/automation/raw/procedure",
                        "/automation/query",
                        "/automation/pause",
                        "/automation/dev/approvals",
                        "/automation/refresh",
                    )
            }
        }

        "stopping notification keeps dependencies available until the HTTP drain completes" {
            val id = completed()
            api { installed ->
                // This notification starts shutdown, before the engine has drained its HTTP calls.
                // The former Stopping subscription closed the real application pool at this point.
                installed.monitor.raise(ApplicationStopping, installed)
                // No new call is sent here any more; those that still come are answered.
                client.get("/ready").status shouldBe HttpStatusCode.ServiceUnavailable
                for ((suffix, bearer) in listOf("" to token, "/protocol" to operator, "/batch" to token)) {
                    client.get("/automation/runs/$id$suffix") { bearerAuth(bearer) }.status shouldBe HttpStatusCode.OK
                }
            }
        }
    })
