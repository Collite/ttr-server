// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import com.google.protobuf.ByteString
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import com.typesafe.config.ConfigFactory
import io.grpc.ServerBuilder
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.PersonIdent
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tatrman.automation.bundle.*
import org.tatrman.automation.identity.AuthorMap
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.ledger.*
import org.tatrman.automation.protocol.ProtocolDocument
import org.tatrman.automation.runner.*
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ValuesNode
import org.tatrman.plan.v1.Warning
import org.tatrman.query.v1.*
import org.tatrman.worker.v1.ResultBatch
import java.net.URI
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Production module, verified JWT, git refresh, real pgmq/ledger and configured gRPC Query adapter. */
class ApplicationRuntimeSpec :
    StringSpec({
        val db = LedgerTestDb.ready()
        val realm = TestRealm()
        beforeEach { LedgerTestDb.reset() }
        afterSpec { realm.close() }

        fun fixture(
            namedIdentity: Boolean = false,
            offlineDeployment: Boolean = false,
            beforeRead: suspend () -> Unit = {},
        ) = ApplicationRuntimeFixture(
            tempdir(prefix = "application-runtime-").toPath(),
            realm,
            namedIdentity,
            offlineDeployment,
            beforeRead,
        )

        "ops artefacts require entitlement even for conditional reads" {
            val f = fixture()
            val operator = realm.person(roles = listOf("ops"))
            val reader = realm.service("metadata-fixture")
            try {
                f.api(
                    extraConfig = """
                        automation.ops.roles = ["ops"]
                        automation.ops.readerSubjects = ["sub-metadata-fixture"]
                    """,
                ) { _ ->
                    val path = "/automation/ops/package.ttrm"
                    val metadataAccept = "application/x-tar+gzip, application/gzip, application/octet-stream"
                    val text = client.get(path) { bearerAuth(operator) }
                    text.status shouldBe HttpStatusCode.OK
                    text.bodyAsText().contains("def entity deployment") shouldBe true
                    val archive =
                        client.get(path) {
                            bearerAuth(reader)
                            header(HttpHeaders.Accept, metadataAccept)
                        }
                    archive.status shouldBe HttpStatusCode.OK
                    archive.contentType() shouldBe ContentType.parse("application/x-tar+gzip")
                    val tag = requireNotNull(archive.headers[HttpHeaders.ETag])
                    (tag == text.headers[HttpHeaders.ETag]) shouldBe false
                    client.get(path) { header(HttpHeaders.Accept, metadataAccept) }.status shouldBe
                        HttpStatusCode.Unauthorized
                    for ((bearer, status) in listOf(
                        reader to HttpStatusCode.NotModified,
                        f.token to HttpStatusCode.Forbidden,
                    )) {
                        client
                            .get(path) {
                                bearerAuth(bearer)
                                header(HttpHeaders.Accept, metadataAccept)
                                header(HttpHeaders.IfNoneMatch, tag)
                            }.status shouldBe status
                    }
                    client.get("/automation/ops/policies.conf") { bearerAuth(operator) }.status shouldBe
                        HttpStatusCode.OK
                    client.get("/automation/ops/policies.conf") { bearerAuth(f.token) }.status shouldBe
                        HttpStatusCode.Forbidden
                }
            } finally {
                f.close()
            }
        }

        "offline imports are sealed owner evidence and replay stays inert across restart" {
            val f = fixture(offlineDeployment = true)
            val uploader = realm.service("offline-fixture")
            val peer = realm.service("offline-peer")
            val config =
                """
                automation.ops.importDeployments { "sub-offline-fixture" = ["release_offline"] }
                automation.clock.skew = 0h
                """.trimIndent()
            val item =
                """
                {
                  "externalId":" local-1 ", "asOf":"2020-10-19T12:00:00Z",
                  "keys":[{"order-number":"4711"}],
                  "verdicts":[{"key":{"order-number":"4711"},"route":"release","verdict_reason":"fixture"}],
                  "actions":[{"key":{"order-number":"4711"},"action":"notify","status":"skipped"}]
                }
                """.trimIndent()
            val originalEvidence = Json.parseToJsonElement(item).jsonObject
            try {
                suspend fun ApplicationTestBuilder.submit(
                    itemJson: String = item,
                    bearer: String = uploader,
                ) = client.post("/automation/runs/import") {
                    bearerAuth(bearer)
                    contentType(ContentType.Application.Json)
                    setBody("""{"deployment":"release_offline","engine":"python-offline","runs":[$itemJson]}""")
                }
                lateinit var runId: String
                val beforeIngest = Instant.now().truncatedTo(ChronoUnit.MICROS)
                f.api(extraConfig = config) { _ ->
                    submit(bearer = peer).status shouldBe HttpStatusCode.Forbidden
                    coroutineScope {
                        repeat(3) {
                            launch {
                                val accepted = submit()
                                accepted.status shouldBe HttpStatusCode.Accepted
                                Json.parseToJsonElement(accepted.bodyAsText()) shouldBe
                                    Json.parseToJsonElement("""{"imported":1,"rejected":0}""")
                            }
                        }
                    }
                    runId = transaction { Runs.selectAll().single()[Runs.id].toString() }
                }
                val firstEnd = transaction { requireNotNull(Runs.selectAll().single()[Runs.endedAt]).toInstant() }
                (firstEnd >= beforeIngest) shouldBe true
                f.api(extraConfig = config) { _ ->
                    val reordered =
                        JsonObject(originalEvidence.entries.reversed().associate { it.toPair() })
                    Json.parseToJsonElement(submit(reordered.toString()).bodyAsText()) shouldBe
                        Json.parseToJsonElement("""{"imported":1,"rejected":0}""")
                    transaction { Runs.selectAll().single()[Runs.endedAt]?.toInstant() } shouldBe firstEnd
                    val conflict = submit(item.replace("4711", "4712"))
                    Json.parseToJsonElement(conflict.bodyAsText()) shouldBe
                        Json.parseToJsonElement("""{"imported":0,"rejected":1}""")
                    val modelTarget = item.dropLast(1) + ""","entity":"order"}"""
                    val nullInText = item.replace("fixture", """offline\u0000fixture""")
                    val outOfRangeNumber = item.replace("\"4711\"", "1e150000")
                    val mixed = submit(listOf(modelTarget, nullInText, outOfRangeNumber, item).joinToString(","))
                    mixed.status shouldBe HttpStatusCode.Accepted
                    Json.parseToJsonElement(mixed.bodyAsText()) shouldBe
                        Json.parseToJsonElement("""{"imported":1,"rejected":3}""")
                    submit(List(65) { item }.joinToString(",")).status shouldBe HttpStatusCode.BadRequest
                    submit(" ".repeat(1_048_576) + item).status shouldBe HttpStatusCode.BadRequest
                    client
                        .get(
                            "/automation/runs?kind=import",
                        ) { bearerAuth(uploader) }
                        .bodyAsText()
                        .contains(runId) shouldBe
                        true
                    client.get("/automation/runs/$runId/protocol") { bearerAuth(peer) }.status shouldBe
                        HttpStatusCode.Forbidden
                    client.get("/automation/runs/$runId") { bearerAuth(peer) }.status shouldBe HttpStatusCode.Forbidden
                    client.get("/automation/runs/$runId") { bearerAuth(uploader) }.status shouldBe HttpStatusCode.OK
                    val protocol = client.get("/automation/runs/$runId/protocol") { bearerAuth(uploader) }
                    protocol.status shouldBe HttpStatusCode.OK
                    val retained =
                        Json
                            .decodeFromString<ProtocolDocument>(protocol.bodyAsText())
                            .sections
                            .getValue("automation")
                            .first()
                            .payload.jsonObject
                    retained["governance"] shouldBe JsonPrimitive("ungoverned")
                    for ((name, value) in originalEvidence) {
                        retained[name] shouldBe value
                    }
                    client.post("/automation/runs/$runId/evaluate") { bearerAuth(uploader) }.status shouldBe
                        HttpStatusCode.Conflict
                    transaction {
                        Runs.selectAll().single()[Runs.governance] shouldBe "ungoverned"
                        Batches.selectAll().count() shouldBe 0
                        RunEvaluations.selectAll().count() shouldBe 0
                        ProgramWindows.selectAll().count() shouldBe 0
                        RunOutputs.selectAll().count() shouldBe 0
                        RunProtocol.selectAll().count() shouldBe 2
                        exec("SELECT count(*) FROM cz.release_order_verdict") { rows ->
                            rows.next()
                            rows.getLong(1)
                        } shouldBe
                            0L
                    }
                    f.requests.size shouldBe 0
                }
                f.api { _ ->
                    submit().status shouldBe HttpStatusCode.Forbidden
                }
            } finally {
                f.close()
            }
        }

        "production refresh maps demo to cz and a refused type change keeps the served bundle" {
            val f = fixture()
            val operator = realm.person(roles = listOf("ops"))

            fun sqlRows(query: String): List<String> =
                db.getDataSource().connection.use { connection ->
                    connection.createStatement().use { sql ->
                        sql.executeQuery(query).use { rows ->
                            buildList { while (rows.next()) add(rows.getString(1)) }
                        }
                    }
                }
            try {
                f.api { _ ->
                    val expected =
                        f.bundle.recipes.values.flatMap { recipe ->
                            listOfNotNull(
                                recipe.recipe.verdictSchema?.entity,
                                recipe.recipe.verdictSchema?.detail,
                                recipe.recipe.verdictSchema?.current,
                            )
                        } + listOf("obligation", "state_history")
                    sqlRows(
                        "SELECT table_name FROM information_schema.tables WHERE table_schema='cz' " +
                            "AND table_type = 'BASE TABLE' ORDER BY table_name",
                    ) shouldBe
                        expected.sorted()
                    val before =
                        sqlRows("SELECT oid::text FROM pg_class WHERE relnamespace='cz'::regnamespace ORDER BY oid")
                    repeat(2) {
                        val response = client.post("/automation/refresh") { bearerAuth(operator) }
                        response.status shouldBe HttpStatusCode.OK
                        Json.parseToJsonElement(response.bodyAsText()).jsonObject["changed"] shouldBe
                            JsonPrimitive(false)
                    }
                    sqlRows(
                        "SELECT oid::text FROM pg_class WHERE relnamespace='cz'::regnamespace ORDER BY oid",
                    ) shouldBe
                        before
                    val additive =
                        f.changeVerdictCatalog {
                            it.replace(
                                "def attribute written_at",
                                "def attribute note { type: text, optional: true }, def attribute written_at",
                            )
                        }
                    client.post("/automation/refresh") { bearerAuth(operator) }.status shouldBe HttpStatusCode.OK
                    sqlRows(
                        "SELECT column_name FROM information_schema.columns WHERE table_schema='cz' AND table_name='release_order_verdict' AND column_name='note'",
                    ) shouldBe
                        listOf("note")
                    f.changeVerdictCatalog {
                        it.replace(
                            "def attribute order_number { type: text",
                            "def attribute order_number { type: bigint",
                        )
                    }
                    val refused = client.post("/automation/refresh") { bearerAuth(operator) }
                    refused.status shouldBe HttpStatusCode.UnprocessableEntity
                    errorCode(refused.bodyAsText()) shouldBe "bundle-invalid"
                    refused.bodyAsText().contains("order_number") shouldBe true
                    val health = client.get("/automation/health").bodyAsText()
                    health.contains(additive) shouldBe true
                    Json.parseToJsonElement(health).jsonObject["refreshFailed"] shouldBe JsonPrimitive(true)
                    // S3.2 T1 (D-142): no queue or scheduler in /health; the task API and the webhooks are gone.
                    Json.parseToJsonElement(health).jsonObject.keys shouldBe
                        setOf("status", "served", "abandoned", "refreshFailed", "paused")
                    for (path in listOf("/automation/tasks", "/automation/tasks/t-1")) {
                        client.get(path) { bearerAuth(operator) }.status shouldBe HttpStatusCode.NotFound
                    }
                    for (path in listOf("/automation/tasks", "/automation/webhooks", "/automation/webhooks/events")) {
                        client.post(path) { bearerAuth(operator) }.status shouldBe HttpStatusCode.NotFound
                    }
                    sqlRows(
                        "SELECT data_type FROM information_schema.columns WHERE table_schema='cz' AND table_name='release_order_verdict' AND column_name='order_number'",
                    ) shouldBe
                        listOf("text")
                }
            } finally {
                f.close()
                db.getDataSource().connection.use { connection ->
                    connection.autoCommit = true
                    connection.createStatement().use { it.execute("DROP SCHEMA IF EXISTS cz CASCADE") }
                }
            }
        }

        "preview HTTPS clients trust only their configured CAs and verify peer names" {
            val f = fixture()
            val operator = realm.person(roles = listOf("ops"))
            val verifier = realm.service(clientId = "change-verifier")
            val branch = "model/maya/1"
            val tokenServer = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val authorityServer = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val tls = tempdir(prefix = "scoped-preview-tls-").toPath()
            val tokenCa = tls.resolve("token.pem")
            val authorityCa = tls.resolve("authority.pem")
            val tokenUrl = "https://localhost:${tokenServer.address.port}/token"
            val origin = "https://localhost:${authorityServer.address.port}"
            val tokenRequests = AtomicInteger()
            val authorityRequests = AtomicInteger()

            suspend fun refresh(
                authorityFile: Path = authorityCa,
                tokenFile: Path = tokenCa,
                authorityOrigin: String = origin,
                verifierUrl: String = tokenUrl,
                status: HttpStatusCode = HttpStatusCode.ServiceUnavailable,
            ) {
                f.api(
                    previewAuthorityOrigin = authorityOrigin,
                    previewTokenUrl = verifierUrl,
                    previewAuthorityCa = authorityFile,
                    previewTokenCa = tokenFile,
                ) { _ ->
                    val response = client.post("/automation/refresh?branch=$branch") { bearerAuth(operator) }
                    response.status shouldBe status
                    if (status == HttpStatusCode.ServiceUnavailable) {
                        errorCode(response.bodyAsText()) shouldBe "change-authority-unavailable"
                    }
                }
            }

            try {
                val head = f.previewColumn(branch)
                val proof =
                    ChangePreviewProof("00000000-0000-0000-0000-000000000001", "17", "refs/heads/$branch", head, 1)
                tokenServer.httpsConfigurator = HttpsConfigurator(loopbackTls(tls.resolve("token.p12"), tokenCa))
                tokenServer.createContext("/token") { call ->
                    tokenRequests.incrementAndGet()
                    call.json(200, tokenResponse(verifier))
                }
                authorityServer.httpsConfigurator =
                    HttpsConfigurator(loopbackTls(tls.resolve("authority.p12"), authorityCa))
                authorityServer.createContext("/internal/change-preview/authorize") { call ->
                    authorityRequests.incrementAndGet()
                    if (call.requestHeaders.getFirst("Authorization") == "Bearer $verifier") {
                        call.json(200, Json.encodeToString(proof))
                    } else {
                        call.json(403, "{}")
                    }
                }
                tokenServer.start()
                authorityServer.start()

                val malformed = tls.resolve("malformed.pem").apply { writeText("not a certificate") }
                shouldThrow<IllegalArgumentException> {
                    refresh(authorityFile = malformed)
                }.message shouldContain "caFile"
                shouldThrow<IllegalArgumentException> {
                    refresh(tokenFile = tls.resolve("missing.pem"))
                }.message shouldContain "tokenCaFile"

                refresh(tokenFile = authorityCa)
                refresh(verifierUrl = tokenUrl.replace("localhost", "127.0.0.1"))
                tokenRequests.get() shouldBe 0
                authorityRequests.get() shouldBe 0

                refresh(authorityFile = tokenCa)
                refresh(authorityOrigin = origin.replace("localhost", "127.0.0.1"))
                tokenRequests.get() shouldBe 2
                authorityRequests.get() shouldBe 0

                refresh(status = HttpStatusCode.OK)
                tokenRequests.get() shouldBe 3
                // Refresh checks the authority again against the resolved Change proof.
                authorityRequests.get() shouldBe 2

                val namedTokens = ServiceTokens.keycloak(mapOf("named" to "named:synthetic"), tokenUrl)
                shouldThrowAny { namedTokens.token("named") }
                tokenRequests.get() shouldBe 3
            } finally {
                tokenServer.stop(0)
                authorityServer.stop(0)
                f.close()
                db.getDataSource().connection.use { connection ->
                    connection.autoCommit = true
                    connection.createStatement().use { it.execute("DROP SCHEMA IF EXISTS cz CASCADE") }
                }
            }
        }

        "preview refresh exchanges only the verifier credential over HTTPS and changes no served table" {
            val f = fixture(namedIdentity = true)
            val operator = realm.person(roles = listOf("ops", "hartland-ops"))
            val decider = realm.service()
            val branch = "model/maya/1"
            val authority = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val tokenServer = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val namedRequests = CopyOnWriteArrayList<String>()
            val verifierRequests = CopyOnWriteArrayList<String>()
            val redirect = AtomicBoolean(true)
            val store = tempdir(prefix = "authority-tls-").toPath().resolve("loopback.p12")
            val previousTrustStore = System.getProperty("javax.net.ssl.trustStore")
            val previousTrustStorePassword = System.getProperty("javax.net.ssl.trustStorePassword")

            fun columns() =
                db.getDataSource().connection.use { c ->
                    c.createStatement().use { sql ->
                        sql
                            .executeQuery(
                                "SELECT column_name FROM information_schema.columns WHERE table_schema='cz' AND table_name='release_order_verdict' ORDER BY ordinal_position",
                            ).use { rows ->
                                buildList { while (rows.next()) add(rows.getString(1)) }
                            }
                    }
                }
            try {
                val head = f.previewColumn(branch)
                val verifier = realm.service(clientId = "change-verifier")
                val proof =
                    ChangePreviewProof(
                        "00000000-0000-0000-0000-000000000001",
                        "17",
                        "refs/heads/$branch",
                        head,
                        1,
                    )
                authority.createContext("/token") { call ->
                    namedRequests += call.requestBody.use { it.readBytes().decodeToString() }
                    call.json(200, tokenResponse(decider))
                }
                tokenServer.httpsConfigurator = HttpsConfigurator(loopbackTls(store))
                tokenServer.createContext("/token") { call ->
                    verifierRequests += call.requestBody.use { it.readBytes().decodeToString() }
                    if (redirect.get()) {
                        call.responseHeaders.set("Location", "http://127.0.0.1:${authority.address.port}/token")
                        call.json(307, tokenResponse(verifier))
                    } else {
                        call.json(200, tokenResponse(verifier))
                    }
                }
                authority.createContext("/internal/change-preview/authorize") { call ->
                    val request = Json.parseToJsonElement(call.requestBody.readBytes().decodeToString()).jsonObject
                    val person = request["person"]?.jsonObject
                    if (call.requestHeaders.getFirst("Authorization") == "Bearer $verifier" &&
                        request["repositoryId"] == JsonPrimitive(proof.repositoryId) &&
                        request["fullRef"] == JsonPrimitive(proof.fullRef) &&
                        person?.get("issuer") == JsonPrimitive(TestRealm.ISSUER) &&
                        person["subject"] == JsonPrimitive("sub-maya")
                    ) {
                        call.json(200, Json.encodeToString(proof))
                    } else {
                        call.json(403, "{}")
                    }
                }
                authority.start()
                tokenServer.start()
                val origin = "http://127.0.0.1:${authority.address.port}"
                val tokenUrl = "https://localhost:${tokenServer.address.port}/token"
                f.api(previewAuthorityOrigin = origin, previewTokenUrl = tokenUrl) { _ ->
                    val response = client.post("/automation/refresh?branch=$branch") { bearerAuth(operator) }
                    response.status shouldBe HttpStatusCode.ServiceUnavailable
                    errorCode(response.bodyAsText()) shouldBe "change-authority-unavailable"
                }
                verifierRequests.size shouldBe 0
                System.setProperty("javax.net.ssl.trustStore", store.toString())
                System.setProperty("javax.net.ssl.trustStorePassword", LOOPBACK_STORE_PASSWORD)
                f.api(
                    previewAuthorityOrigin = origin,
                    previewTokenUrl = tokenUrl.replace("localhost", "127.0.0.1"),
                ) { _ ->
                    val response = client.post("/automation/refresh?branch=$branch") { bearerAuth(operator) }
                    response.status shouldBe HttpStatusCode.ServiceUnavailable
                    errorCode(response.bodyAsText()) shouldBe "change-authority-unavailable"
                }
                verifierRequests.size shouldBe 0
                f.api(previewAuthorityOrigin = origin, previewTokenUrl = tokenUrl) { _ ->
                    val before = columns()
                    val refused = client.post("/automation/refresh?branch=$branch") { bearerAuth(operator) }
                    refused.status shouldBe HttpStatusCode.ServiceUnavailable
                    errorCode(refused.bodyAsText()) shouldBe "change-authority-unavailable"
                    verifierRequests.size shouldBe 1
                    namedRequests.size shouldBe 0
                    redirect.set(false)
                    client.post("/automation/refresh?branch=$branch") { bearerAuth(operator) }.status shouldBe
                        HttpStatusCode.OK
                    verifierRequests.size shouldBe 2
                    verifierRequests.forEach {
                        it.split("&").toSet() shouldBe
                            setOf(
                                "client_id=change-verifier",
                                "client_secret=synthetic",
                                "grant_type=client_credentials",
                            )
                    }
                    namedRequests.size shouldBe 0
                    f.evaluate(this, f.open(this, bearer = operator), bearer = operator)
                    namedRequests.single().split("&").toSet() shouldBe
                        setOf(
                            "client_id=svc-hartland-automation",
                            "client_secret=named-fixture",
                            "grant_type=client_credentials",
                        )
                    verifierRequests.size shouldBe 2
                    columns() shouldBe before
                    // Force a new served commit, so the check exercises DDL rather than the same-commit shortcut.
                    f.changeVerdictCatalog { it + "\n// served refresh after preview\n" }
                    client.post("/automation/refresh") { bearerAuth(operator) }.status shouldBe HttpStatusCode.OK
                    columns() shouldBe before
                }
            } finally {
                restoreProperty("javax.net.ssl.trustStore", previousTrustStore)
                restoreProperty("javax.net.ssl.trustStorePassword", previousTrustStorePassword)
                tokenServer.stop(0)
                authority.stop(0)
                f.close()
                // A failed preview-isolation assertion must not leave the next test on a poisoned schema.
                db.getDataSource().connection.use { connection ->
                    connection.autoCommit = true
                    connection.createStatement().use { it.execute("DROP SCHEMA IF EXISTS cz CASCADE") }
                }
            }
        }

        "ambiguous writer placement refuses HTTP Open before a ledger claim or Query read" {
            val f = fixture()
            val operator = realm.person(roles = listOf("ops"))
            try {
                f.api { _ ->
                    f.duplicateErpHost()
                    client.post("/automation/refresh") { bearerAuth(operator) }.status shouldBe HttpStatusCode.OK
                    val before = transaction { Runs.selectAll().count() }
                    val reads = f.requests.size
                    repeat(2) {
                        val response =
                            client.post("/automation/recipes/release_order/runs") {
                                bearerAuth(f.token)
                                contentType(ContentType.Application.Json)
                                setBody(f.request("ambiguous"))
                            }
                        response.status shouldBe HttpStatusCode.NotImplemented
                        errorCode(response.bodyAsText()) shouldBe "preview-unsupported"
                    }
                    transaction { Runs.selectAll().count() } shouldBe before
                    f.requests.size shouldBe reads
                }
            } finally {
                f.close()
            }
        }

        "production runtime preserves a governed preview through close and restart" {
            val f = fixture()
            try {
                lateinit var closed: String
                lateinit var lost: String
                f.api { _ ->
                    client.post("/automation/recipes/release_order/runs").status shouldBe HttpStatusCode.Unauthorized
                    val before = Instant.now().minus(Duration.ofDays(30)).minusSeconds(10)
                    closed = f.open(this)
                    val row = Ledger(Duration.ofMinutes(30)).findRun(UUID.fromString(closed))!!
                    val started = transaction { Runs.selectAll().single()[Runs.startedAt].toInstant() }
                    (started >= before && started <= before.plusSeconds(20)) shouldBe true
                    // A queue using wall time would refuse this -30d configured-clock run as expired.
                    row.open.bundle shouldBe f.bundle.id
                    row.open.callerSubject shouldBe "sub-maya"
                    row.open.dryRun shouldBe true
                    val base = "/automation/runs/$closed"
                    client.post("$base/parts/candidates") { bearerAuth(f.token) }.status shouldBe HttpStatusCode.OK
                    withTimeout(15_000) {
                        while (true) {
                            val evaluated = client.post("$base/evaluate") { bearerAuth(f.token) }
                            if (evaluated.status == HttpStatusCode.OK) break
                            evaluated.status shouldBe HttpStatusCode.Accepted
                            delay(20)
                        }
                    }
                    client.get("$base/routes/release") { bearerAuth(f.token) }.status shouldBe HttpStatusCode.OK
                    client.get("$base/outputs/verdict.release") { bearerAuth(f.token) }.status shouldBe
                        HttpStatusCode.OK
                    val batch = client.get("$base/batch") { bearerAuth(f.token) }
                    batch.status shouldBe HttpStatusCode.OK
                    batch.bodyAsText().contains("released") shouldBe true
                    client.post("$base/close") { bearerAuth(f.token) }.status shouldBe HttpStatusCode.OK
                    client.post("$base/close") { bearerAuth(f.token) }.status shouldBe HttpStatusCode.OK
                    client.get("$base/protocol") { bearerAuth(f.token) }.status shouldBe HttpStatusCode.OK
                    f.requests.size shouldBe 2
                    f.requests.forEach {
                        it.world shouldBe "fixture-erp"
                        it.context.modelVersion shouldBe f.bundle.modelFp
                        it.context.userId shouldBe "maya"
                        it.context.authRolesList shouldBe listOf("hartland-sales-managers")
                        it.allowedErReads.objectsList shouldBe listOf("er.entity.order")
                    }
                    transaction {
                        RunEvaluations.selectAll().count() shouldBe 1L
                        RunOutputs.selectAll().count() shouldBe 2L
                    }
                    // A second original context is intentionally lost at shutdown, never reconstructed on restart.
                    lost = f.open(this, "lost-context")
                    client.get(base) { bearerAuth(realm.person(subject = "another-subject")) }.status shouldBe
                        HttpStatusCode.Forbidden
                }
                f.api { _ ->
                    val reads = f.requests.size
                    for (suffix in listOf("", "/protocol", "/batch")) {
                        client.get("/automation/runs/$closed$suffix") { bearerAuth(f.token) }.status shouldBe
                            HttpStatusCode.OK
                    }
                    client.post("/automation/runs/$lost/evaluate") { bearerAuth(f.token) }.status shouldBe
                        HttpStatusCode.ServiceUnavailable
                    f.requests.size shouldBe reads
                    transaction { Runs.selectAll().count() shouldBe 2L }
                }
            } finally {
                f.close()
            }
        }

        "a failed evaluation retains its refusing manifest island after server restart" {
            val f = fixture()
            try {
                f.restrictReads = true
                lateinit var id: String
                f.api { _ ->
                    id = f.open(this)
                    withTimeout(10_000) {
                        while (true) {
                            val evaluated = client.post("/automation/runs/$id/evaluate") { bearerAuth(f.token) }
                            if (evaluated.status == HttpStatusCode.Conflict) {
                                errorCode(evaluated.bodyAsText()) shouldBe "restricted-view"
                                break
                            }
                            evaluated.status shouldBe HttpStatusCode.Accepted
                            delay(20)
                        }
                    }
                }
                f.api { _ ->
                    val base = "/automation/runs/$id"
                    val reads = f.requests.size
                    val response = client.get(base) { bearerAuth(f.token) }
                    response.status shouldBe HttpStatusCode.OK
                    val run = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                    run["status"] shouldBe JsonPrimitive("failed")
                    run["bundle"] shouldBe JsonPrimitive(f.bundle.id)
                    run["error"] shouldBe buildJsonObject { put("code", "restricted-view") }
                    val recipe =
                        f.bundle.recipes
                            .getValue("release_order")
                            .recipe
                    val island = requireNotNull(recipe.roles?.candidates)
                    run["guards"] shouldBe
                        JsonArray(listOf(Json.encodeToJsonElement(GuardResult("restricted-view", island, "refused"))))
                    val denied = client.get(base) { bearerAuth(realm.person(subject = "another-subject")) }
                    denied.status shouldBe HttpStatusCode.Forbidden
                    errorCode(denied.bodyAsText()) shouldBe "identity"
                    denied.bodyAsText().contains(island) shouldBe false
                    f.requests.size shouldBe reads
                }
            } finally {
                f.close()
            }
        }

        "mounted idle deadline fails durably without an execution request" {
            val f = fixture()
            try {
                f.api(batchBudget = "1s") { _ ->
                    val id = f.open(this)
                    val base = "/automation/runs/$id"
                    // Only observation requests: these must not cause the timeout or start Query work.
                    withTimeout(10_000) {
                        while (true) {
                            val status = client.get(base) { bearerAuth(f.token) }
                            status.status shouldBe HttpStatusCode.OK
                            if (Json.parseToJsonElement(status.bodyAsText()).jsonObject["status"] ==
                                JsonPrimitive("failed")
                            ) {
                                break
                            }
                            delay(25)
                        }
                    }
                    val refused = client.post("$base/evaluate") { bearerAuth(f.token) }
                    refused.status shouldBe HttpStatusCode.GatewayTimeout
                    errorCode(refused.bodyAsText()) shouldBe "budget"
                    f.requests.size shouldBe 0
                    transaction {
                        Runs.selectAll().single()[Runs.error]!!.jsonObject["code"] shouldBe JsonPrimitive("budget")
                        RunEvaluations.selectAll().count() shouldBe 0L
                        RunOutputs.selectAll().count() shouldBe 0L
                        Batches.selectAll().count() shouldBe 0L
                    }
                    client.get("$base/protocol") { bearerAuth(f.token) }.status shouldBe HttpStatusCode.OK
                }
            } finally {
                f.close()
            }
        }

        "mounted deadline cancels an active Query and replays the budget refusal without redispatch" {
            val entered = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val f =
                fixture {
                    entered.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                }
            try {
                f.api(batchBudget = "8s") { _ ->
                    val id = f.open(this)
                    val base = "/automation/runs/$id"
                    // Separate the absolute run deadline from the door's per-read timeout by two seconds.
                    delay(2_000)
                    client.post("$base/evaluate") { bearerAuth(f.token) }.status shouldBe HttpStatusCode.Accepted
                    withTimeout(10_000) { entered.await() }
                    // No further execution request drives cancellation; the installed deadline watcher does.
                    withTimeout(10_000) { cancelled.await() }
                    repeat(2) {
                        val refused = client.post("$base/evaluate") { bearerAuth(f.token) }
                        refused.status shouldBe HttpStatusCode.GatewayTimeout
                        errorCode(refused.bodyAsText()) shouldBe "budget"
                    }
                    val reads = f.requests.size
                    reads shouldBe 1
                    transaction {
                        Runs.selectAll().single()[Runs.status] shouldBe "failed"
                        RunEvaluations.selectAll().count() shouldBe 1L
                        RunOutputs.selectAll().count() shouldBe 0L
                        Batches.selectAll().count() shouldBe 0L
                    }
                    client.get(base) { bearerAuth(f.token) }.status shouldBe HttpStatusCode.OK
                    client.get("$base/protocol") { bearerAuth(f.token) }.status shouldBe HttpStatusCode.OK
                    f.requests.size shouldBe reads
                }
            } finally {
                f.close()
            }
        }

        "mounted close after the original budget refuses without sealing or changing the preview" {
            val f = fixture()
            try {
                f.api(batchBudget = "15s") { _ ->
                    val id = f.open(this)
                    val base = "/automation/runs/$id"
                    f.evaluate(this, id)
                    val preview = client.get("$base/batch") { bearerAuth(f.token) }.bodyAsText()
                    val protocol = client.get("$base/protocol") { bearerAuth(f.token) }.bodyAsText()
                    f.afterBudget(id)
                    repeat(2) {
                        val refused = client.post("$base/close") { bearerAuth(f.token) }
                        refused.status shouldBe HttpStatusCode.GatewayTimeout
                        errorCode(refused.bodyAsText()) shouldBe "budget"
                    }
                    client.get("$base/batch") { bearerAuth(f.token) }.bodyAsText() shouldBe preview
                    client.get("$base/protocol") { bearerAuth(f.token) }.bodyAsText() shouldBe protocol
                    transaction {
                        val run = Runs.selectAll().single()
                        run[Runs.status] shouldBe "evaluated"
                        run[Runs.endedAt] shouldBe null
                        run[Runs.stagingReleasedAt] shouldBe null
                    }
                    f.requests.size shouldBe 2
                }
            } finally {
                f.close()
            }
        }

        "mounted maintenance releases a closed run after configured grace and preserves another prefix" {
            val f = fixture()
            try {
                f.api(graceHours = 0) { _ ->
                    val id = f.open(this)
                    val base = "/automation/runs/$id"
                    f.evaluate(this, id)
                    transaction { RunOutputs.selectAll().count() shouldBe 2L }
                    Files.isDirectory(f.stagedRun(id)) shouldBe true
                    val sibling = f.stagedRun(UUID.randomUUID().toString()).resolve("keep.arrow")
                    Files.createDirectories(sibling.parent)
                    Files.writeString(sibling, "unrelated prefix")
                    client.post("$base/close") { bearerAuth(f.token) }.status shouldBe HttpStatusCode.OK
                    val protocol = client.get("$base/protocol") { bearerAuth(f.token) }.bodyAsText()
                    // Observe the actual default 15-second maintenance loop; no direct sweeper call.
                    withTimeout(25_000) {
                        while (!transaction { RunOutputs.selectAll().all { it[RunOutputs.releasedAt] != null } }) {
                            delay(
                                25,
                            )
                        }
                    }
                    transaction { (Runs.selectAll().single()[Runs.stagingReleasedAt] != null) shouldBe true }
                    Files.exists(f.stagedRun(id)) shouldBe false
                    Files.readString(sibling) shouldBe "unrelated prefix"
                    client.get(base) { bearerAuth(f.token) }.status shouldBe HttpStatusCode.OK
                    client.get("$base/batch") { bearerAuth(f.token) }.status shouldBe HttpStatusCode.OK
                    client.get("$base/protocol") { bearerAuth(f.token) }.bodyAsText() shouldBe protocol
                    // Durable close retries survive released staging; sealed execution still refuses first.
                    client.post("$base/close") { bearerAuth(f.token) }.status shouldBe HttpStatusCode.OK
                    val sealed = client.get("$base/outputs/verdict.release") { bearerAuth(f.token) }
                    sealed.status shouldBe HttpStatusCode.Conflict
                    errorCode(sealed.bodyAsText()) shouldBe "run-closed"
                    f.requests.size shouldBe 2
                }
            } finally {
                f.close()
            }
        }

        "production shutdown joins an active gRPC read while durable readers survive HTTP drain" {
            val entered = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val f =
                fixture {
                    entered.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                }
            try {
                f.api { installed ->
                    val id = f.open(this)
                    val base = "/automation/runs/$id"
                    client.post("$base/evaluate") { bearerAuth(f.token) }.status shouldBe HttpStatusCode.Accepted
                    withTimeout(10_000) { entered.await() }
                    withContext(Dispatchers.IO) { installed.monitor.raise(ApplicationStopping, installed) }
                    withTimeout(10_000) { cancelled.await() }
                    client.get("/ready").status shouldBe HttpStatusCode.OK
                    client.get(base) { bearerAuth(f.token) }.status shouldBe HttpStatusCode.OK
                    client.get("$base/protocol") { bearerAuth(f.token) }.status shouldBe HttpStatusCode.OK
                    val rejected =
                        client.post("/automation/recipes/release_order/runs") {
                            bearerAuth(f.token)
                            contentType(ContentType.Application.Json)
                            setBody(f.request("after-stop"))
                        }
                    rejected.status shouldBe HttpStatusCode.ServiceUnavailable
                    transaction {
                        Runs.selectAll().count() shouldBe 1L
                        Batches.selectAll().count() shouldBe 0L
                    }
                }
            } finally {
                f.close()
            }
        }

        "Stopped cleanup fences execution even when the earlier Stopping notification was missed" {
            val entered = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val f =
                fixture {
                    entered.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                }
            try {
                f.api { installed ->
                    val id = f.open(this)
                    client.post("/automation/runs/$id/evaluate") { bearerAuth(f.token) }.status shouldBe
                        HttpStatusCode.Accepted
                    withTimeout(10_000) { entered.await() }
                    withContext(Dispatchers.IO) { installed.monitor.raise(ApplicationStopped, installed) }
                    withTimeout(10_000) { cancelled.await() }
                    val refused =
                        client.post("/automation/recipes/release_order/runs") {
                            bearerAuth(f.token)
                            contentType(ContentType.Application.Json)
                            setBody(f.request("after-stopped"))
                        }
                    refused.status shouldBe HttpStatusCode.ServiceUnavailable
                    client.get("/ready").status shouldBe HttpStatusCode.ServiceUnavailable
                }
            } finally {
                f.close()
            }
        }
    })

private fun HttpExchange.json(
    status: Int,
    body: String,
) {
    use {
        val bytes = body.encodeToByteArray()
        responseHeaders.add("Content-Type", "application/json")
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.write(bytes)
    }
}

private fun tokenResponse(token: String): String =
    buildJsonObject {
        put("access_token", token)
        put("expires_in", 300)
    }.toString()

private const val LOOPBACK_STORE_PASSWORD = "loopback-fixture"

private fun keytool(
    store: Path,
    vararg args: String,
) {
    val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool")
    val generated =
        ProcessBuilder(
            keytool.toString(),
            *args,
            "-keystore",
            store.toString(),
            "-storetype",
            "PKCS12",
            "-storepass",
            LOOPBACK_STORE_PASSWORD,
        ).redirectErrorStream(true).start()
    check(generated.waitFor(15, TimeUnit.SECONDS) && generated.exitValue() == 0) {
        generated.destroyForcibly()
        "Failed to make the loopback TLS certificate: ${generated.inputStream.bufferedReader().use { it.readText() }}"
    }
}

private fun loopbackTls(
    store: Path,
    caFile: Path? = null,
): SSLContext {
    keytool(
        store,
        "-genkeypair",
        "-alias",
        "loopback",
        "-keyalg",
        "RSA",
        "-dname",
        "CN=localhost",
        "-ext",
        "SAN=dns:localhost",
        "-validity",
        "1",
    )
    if (caFile != null) {
        val caStore = caFile.resolveSibling("${caFile.fileName}.p12")
        val request = store.resolveSibling("${store.fileName}.csr").toString()
        val signed = store.resolveSibling("${store.fileName}.crt").toString()
        keytool(
            caStore,
            "-genkeypair",
            "-alias",
            "ca",
            "-keyalg",
            "RSA",
            "-dname",
            "CN=${caFile.fileName}",
            "-ext",
            "bc=ca:true",
            "-validity",
            "2",
        )
        keytool(caStore, "-exportcert", "-alias", "ca", "-rfc", "-file", caFile.toString())
        keytool(store, "-certreq", "-alias", "loopback", "-file", request)
        keytool(
            caStore,
            "-gencert",
            "-alias",
            "ca",
            "-infile",
            request,
            "-outfile",
            signed,
            "-ext",
            "SAN=dns:localhost",
            "-validity",
            "1",
        )
        keytool(store, "-importcert", "-noprompt", "-alias", "ca", "-file", caFile.toString())
        keytool(store, "-importcert", "-noprompt", "-alias", "loopback", "-file", signed)
    }
    val keys = KeyStore.getInstance(store.toFile(), LOOPBACK_STORE_PASSWORD.toCharArray())
    val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
    managers.init(keys, LOOPBACK_STORE_PASSWORD.toCharArray())
    return SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
}

private fun restoreProperty(
    name: String,
    previousValue: String?,
) {
    if (previousValue == null) System.clearProperty(name) else System.setProperty(name, previousValue)
}

private class ApplicationRuntimeFixture(
    private val root: Path,
    private val realm: TestRealm,
    private val namedIdentity: Boolean,
    offlineDeployment: Boolean,
    private val beforeRead: suspend () -> Unit,
) : AutoCloseable {
    val token = realm.person()

    @Volatile var restrictReads = false
    val requests = CopyOnWriteArrayList<RunRequest>()
    private val source = ApprovalFixture.copyTo(root.resolve("source")).also(::completeWriterCatalogs)
    private val author = PersonIdent("Fixture Owner", "owner@example.org")
    private val commit: String
    val bundle: Bundle
    private val server =
        ServerBuilder
            .forPort(0)
            .addService(
                object : QueryServiceGrpcKt.QueryServiceCoroutineImplBase() {
                    override suspend fun compile(request: RunRequest): CompileResponse =
                        CompileResponse
                            .newBuilder()
                            .setPlan(PlanNode.newBuilder().setValues(ValuesNode.getDefaultInstance()))
                            .setErReads(ErReadScope.newBuilder().addObjects("er.entity.order"))
                            .build()

                    override fun run(request: RunRequest) =
                        flow {
                            requests += request
                            beforeRead()
                            val table =
                                if ("verdict_reason" in request.source) {
                                    Table(
                                        listOf(
                                            ManifestColumn("order_number", "text"),
                                            ManifestColumn("route", "text"),
                                            ManifestColumn("verdict_reason", "text"),
                                        ),
                                        listOf(listOf("4711", "release", "approved writer fixture")),
                                    )
                                } else {
                                    Table(listOf(ManifestColumn("order_number", "text")), listOf(listOf("4711")))
                                }
                            emit(
                                ResultBatch
                                    .newBuilder()
                                    .setContext(
                                        request.context.toBuilder().apply {
                                            if (restrictReads) {
                                                addWarnings(Warning.newBuilder().setCode("security_predicate_applied"))
                                            }
                                        },
                                    ).setBatchRowCount(table.rows.size.toLong())
                                    .setArrowIpc(ByteString.copyFrom(ArrowTables.encode(table)))
                                    .build(),
                            )
                        }
                },
            ).build()
            .start()

    init {
        val world = source.resolve("model/worlds/demo.ttrm")
        if (!namedIdentity) {
            world.writeText(world.readText().replace("run_as: identity.automation_decider", "run_as: caller"))
        }
        if (offlineDeployment) {
            world.writeText(
                world.readText().replace(
                    "def executor native",
                    "def executor offline { extends: python_offline }\n" +
                        "    def deployment release_offline { program: release_on_placement, target: offline, " +
                        "run_as: caller, ungoverned: true }\n    def executor native",
                ),
            )
        }
        // ⚑AU-S31-4: an on-event run lives by its sync budget. These specs drive the async (202) path with a 50 ms
        // sync wait and a batch deadline, so their keyed program runs in batch mode.
        val programs = source.resolve("automation/programs.ttrm")
        programs.writeText(
            programs.readText().replace(
                "release_on_placement   { recipe: release_order,   port: key,  mode: on_event",
                "release_on_placement   { recipe: release_order,   port: key,  mode: batch",
            ),
        )
        commit =
            Git.init().setDirectory(source.toFile()).setInitialBranch("master").call().use { git ->
                git.add().addFilepattern(".").call()
                git
                    .commit()
                    .setMessage(
                        "released writer runtime fixture",
                    ).setAuthor(author)
                    .setCommitter(author)
                    .call()
                    .name
            }
        bundle =
            BundleLoader(
                AuthorMap(emptyMap()),
            ).load(Checkout(source, "master", commit, author.name, author.emailAddress), BundleKind.SERVED)
        val recipe = bundle.recipes.getValue("release_order").recipe
        approve("recipe", "release_order", recipe.fingerprints.text)
        approve("values", "release_order", recipe.fingerprints.values)
        approve("program", "release_on_placement", bundle.programFps.getValue("release_on_placement"))
        approve("deployment", "release_native_event", bundle.deploymentFps.getValue("release_native_event"))
    }

    private fun approve(
        kind: String,
        obj: String,
        fp: String,
    ) = transaction {
        Approvals.insert {
            it[id] = UUID.randomUUID()
            it[objectKind] = if (kind == "values") "recipe" else kind
            it[Approvals.obj] = obj
            when (kind) {
                "recipe" -> it[fpText] = fp
                "values" -> it[fpValues] = fp
                else -> it[Approvals.fp] = fp
            }
            it[Approvals.kind] = kind
            it[approver] = "fixture-owner"
            it[at] = Instant.now().atOffset(ZoneOffset.UTC)
            it[status] = "approved"
        }
    }

    fun changeVerdictCatalog(change: (String) -> String): String {
        val catalog = source.resolve("automation/release_order/release_order.bundle/catalog/release_order_verdict.ttrm")
        catalog.writeText(change(catalog.readText()))
        return Git.open(source.toFile()).use { git ->
            git.add().addFilepattern(".").call()
            git
                .commit()
                .setMessage("writer catalog change")
                .setAuthor(author)
                .setCommitter(author)
                .call()
                .name
        }
    }

    fun previewColumn(branch: String): String {
        Git.open(source.toFile()).use { git ->
            git
                .checkout()
                .setCreateBranch(true)
                .setName(branch)
                .call()
        }
        val head =
            changeVerdictCatalog {
                it.replace(
                    "def attribute written_at",
                    "def attribute preview_note { type: text, optional: true }, def attribute written_at",
                )
            }
        Git.open(source.toFile()).use { it.checkout().setName("master").call() }
        return head
    }

    fun duplicateErpHost() {
        val file = source.resolve("model/worlds/demo.ttrm")
        file.writeText(
            file.readText().replace(
                "def storage stage",
                "def storage erp_other { type: postgres, via: erp, hosts: [hartland] }\n    def storage stage",
            ),
        )
        Git.open(source.toFile()).use { git ->
            git.add().addFilepattern(".").call()
            git
                .commit()
                .setMessage("ambiguous ERP placement")
                .setAuthor(author)
                .setCommitter(author)
                .call()
        }
    }

    fun request(key: String) =
        """{"deployment":"release_native_event","port":{"key":"4711"},"dryRun":true,"idempotencyKey":"$key"}"""

    suspend fun open(
        api: ApplicationTestBuilder,
        key: String = "preview",
        bearer: String = token,
    ): String {
        val response =
            api.client.post("/automation/recipes/release_order/runs") {
                bearerAuth(bearer)
                contentType(ContentType.Application.Json)
                setBody(request(key))
            }
        response.status shouldBe HttpStatusCode.Created
        return Json
            .parseToJsonElement(response.bodyAsText())
            .jsonObject
            .getValue("runId")
            .jsonPrimitive.content
    }

    fun stagedRun(id: String): Path = root.resolve("staging/runs/$id")

    suspend fun evaluate(
        api: ApplicationTestBuilder,
        id: String,
        bearer: String = token,
    ) {
        withTimeout(10_000) {
            while (true) {
                val response = api.client.post("/automation/runs/$id/evaluate") { bearerAuth(bearer) }
                if (response.status == HttpStatusCode.OK) return@withTimeout
                response.status shouldBe HttpStatusCode.Accepted
                delay(20)
            }
        }
    }

    suspend fun afterBudget(id: String) {
        val deadline =
            transaction {
                val row = Runs.selectAll().single { it[Runs.id] == UUID.fromString(id) }
                row[Runs.startedAt].toInstant().plusMillis(row[Runs.budgetBatch]!!)
            }
        // The configured production clock is system UTC minus 30 days. Do not rewrite ledger timestamps.
        val remaining = Duration.between(Instant.now().minus(Duration.ofDays(30)), deadline).toMillis()
        if (remaining > 0) delay(remaining + 10)
    }

    suspend fun api(
        batchBudget: String = "30m",
        graceHours: Long = 1,
        previewAuthorityOrigin: String? = null,
        previewTokenUrl: String? = null,
        previewAuthorityCa: Path? = null,
        previewTokenCa: Path? = null,
        extraConfig: String = "",
        block: suspend ApplicationTestBuilder.(Application) -> Unit,
    ) {
        val db = LedgerTestDb.db
        val jdbc = db.getConnection().use { URI(it.metaData.url.removePrefix("jdbc:")) }
        val config =
            ConfigFactory
                .parseString(
                    """
            automation.db { host = "${jdbc.host}", port = "${jdbc.port}", database = "automation", user = "automation", password = "automation" }
            automation.door.queryUrl = "127.0.0.1:${server.port}"
            automation.door.metadataUrl = "127.0.0.1:1"
            automation.door.routes = "demo/erp_db=fixture-erp,demo/automation_db=fixture-automation"
            automation.pgSchemas = "demo=cz"
            automation.bundle.previews.allowedBranches = ["model/*"]
            automation.auth.jwksUrl = "${realm.jwksUrl}"
            automation.auth.issuer = "${TestRealm.ISSUER}"
            automation.auth.audience = "${TestRealm.AUDIENCE}"
            automation.bundle.git.url = "${source.toUri()}"
            automation.bundle.git.checkoutDir = "${root.resolve("checkout")}"
            automation.staging.path = "${root.resolve("staging")}"
            automation.runner.workers = 1
            automation.clock.skew = -720h
            automation.budgets.syncDefault = 50ms
            automation.budgets.batchDefault = $batchBudget
            automation.retention.graceHours = $graceHours
            """,
                ).let { base ->
                    val preview =
                        previewAuthorityOrigin?.let { origin ->
                            ConfigFactory.parseMap(
                                buildMap {
                                    put("automation.bundle.previews.authority.url", origin)
                                    put("automation.bundle.previews.authority.repositoryId", "17")
                                    put("automation.bundle.previews.authority.credential", "change-verifier:synthetic")
                                    previewAuthorityCa?.let {
                                        put("automation.bundle.previews.authority.caFile", it.toString())
                                    }
                                    previewTokenCa?.let {
                                        put("automation.bundle.previews.authority.tokenCaFile", it.toString())
                                    }
                                    put(
                                        "automation.bundle.previews.authority.tokenUrl",
                                        requireNotNull(previewTokenUrl),
                                    )
                                    put("automation.auth.tokenUrl", "$origin/token")
                                    if (namedIdentity) {
                                        put(
                                            "automation.connections.AUTOMATION_DECIDER",
                                            "svc-hartland-automation:named-fixture",
                                        )
                                    }
                                },
                            )
                        } ?: ConfigFactory.empty()
                    ConfigFactory
                        .parseString(extraConfig)
                        .withFallback(preview)
                        .withFallback(base)
                        .withFallback(ConfigFactory.parseResources("application.conf"))
                        .resolve()
                }
        try {
            testApplication {
                lateinit var installed: Application
                application {
                    module(config)
                    installed = this
                }
                startApplication()
                withTimeout(15_000) {
                    while (true) {
                        val health = client.get("/automation/health").bodyAsText()
                        if (health.contains(commit)) break
                        delay(20)
                    }
                }
                block(installed)
            }
        } finally {
            Database.connect(db.getDataSource())
        }
    }

    override fun close() {
        server.shutdownNow()
        server.awaitTermination(10, TimeUnit.SECONDS)
    }
}

private fun errorCode(body: String): String =
    Json
        .parseToJsonElement(body)
        .jsonObject
        .getValue("error")
        .jsonObject
        .getValue("code")
        .jsonPrimitive.content
