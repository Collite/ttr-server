// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.tatrman.automation.apply.*
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.ledger.*
import org.tatrman.automation.protocol.ProtocolDocument
import org.tatrman.automation.runner.*
import java.net.URI
import java.nio.file.Files
import java.time.Clock
import java.time.Duration
import java.time.ZoneOffset
import java.util.UUID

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
            val preview =
                PreviewPlan(
                    UUID.randomUUID().toString(),
                    id.toString(),
                    listOf(
                        ApplyRow(
                            1,
                            "er.entity.release_order_verdict",
                            "insert",
                            key,
                            row = JsonObject(key + ("amount" to Json.parseToJsonElement("4.560000000000000001"))),
                        ),
                    ),
                    emptyList(),
                )
            ledger.completeEvaluation(id, EvaluationResult(VerdictSummary(emptyMap(), 0), emptyList()), preview)
            ledger.closePreview(id, "sub-maya")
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
            ledger.findRun(id)!!.status shouldBe RunStatus.OPEN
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
            }
            api(overrides = "automation.clock.skew = 36h") { _ ->
                client.get(path) { bearerAuth(operator) }.status shouldBe HttpStatusCode.OK
            }
            api(overrides = "automation.retention.protocolDays = 2\nautomation.clock.skew = 36h") { _ ->
                client.get(path) { bearerAuth(operator) }.status shouldBe HttpStatusCode.Gone
            }
        }

        "stopping notification keeps dependencies available until the HTTP drain completes" {
            val id = completed()
            api { installed ->
                // This notification starts shutdown, before the engine has drained its HTTP calls.
                // The former Stopping subscription closed the real application pool at this point.
                installed.monitor.raise(ApplicationStopping, installed)
                client.get("/ready").status shouldBe HttpStatusCode.OK
                for ((suffix, bearer) in listOf("" to token, "/protocol" to operator, "/batch" to token)) {
                    client.get("/automation/runs/$id$suffix") { bearerAuth(bearer) }.status shouldBe HttpStatusCode.OK
                }
            }
        }
    })
