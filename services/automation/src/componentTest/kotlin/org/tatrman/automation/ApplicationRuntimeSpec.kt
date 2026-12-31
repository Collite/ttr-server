// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import kotlinx.serialization.json.JsonArray
import com.google.protobuf.ByteString
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import com.typesafe.config.ConfigFactory
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.application.Application
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.PersonIdent
import org.jetbrains.exposed.v1.core.eq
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
import org.tatrman.query.v1.*
import org.tatrman.worker.v1.ResultBatch
import java.net.URI
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.io.path.readText
import kotlin.io.path.writeText
import org.tatrman.automation.writer.ApplyRow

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
        ) = ApplicationRuntimeFixture(
            tempdir(prefix = "application-runtime-").toPath(),
            realm,
            namedIdentity,
            offlineDeployment,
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
            val operator = realm.person(username = "operator", roles = listOf("ops"))
            val config =
                """
                automation.ops.roles = ["ops"]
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
                    for (bearer in listOf(peer, uploader)) {
                        client.get("/automation/runs/$runId/protocol") { bearerAuth(bearer) }.status shouldBe
                            HttpStatusCode.Forbidden
                    }
                    client.get("/automation/runs/$runId") { bearerAuth(peer) }.status shouldBe HttpStatusCode.Forbidden
                    client.get("/automation/runs/$runId") { bearerAuth(uploader) }.status shouldBe HttpStatusCode.OK
                    val protocol = client.get("/automation/runs/$runId/protocol") { bearerAuth(operator) }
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

        "a refresh names the bundles it passes over, and a deployment of one is answered as an unknown one" {
            val f = fixture()
            val operator = realm.person(roles = listOf("ops"))
            try {
                f.api(asShipped = true) { _ ->
                    val refreshed = client.post("/automation/refresh") { bearerAuth(operator) }
                    refreshed.status shouldBe HttpStatusCode.OK
                    refreshed.bodyAsText() shouldContain
                        "bundle release_order: manifest schemaVersion 3, this Server reads 5; it is not loaded"

                    suspend fun answer(deployment: String) =
                        client.get("/automation/deployments/$deployment") { bearerAuth(operator) }.let {
                            it.status to it.bodyAsText().replace(deployment, "<name>")
                        }
                    answer("release_native_event").first shouldBe HttpStatusCode.NotFound
                    answer("release_native_event") shouldBe answer("no_such_deployment")
                    Json
                        .parseToJsonElement(client.get("/automation/") { bearerAuth(operator) }.bodyAsText())
                        .jsonObject["deployments"] shouldBe JsonArray(emptyList())
                }
            } finally {
                f.close()
            }
        }

        "the loader asks the ledger and the engine what is held under a key" {
            val f = fixture()
            lateinit var places: List<HeldFiles>
            try {
                f.api(held = { places = it }) { _ ->
                    places.size shouldBe 2
                    places.count { it is LedgerBundles } shouldBe 1
                    places.mapNotNull { it.under("(direct)", "ttr_direct")?.decodeToString() } shouldBe
                        listOf(checkNotNull(javaClass.getResource("/workflow/direct.bpmn")).readText())
                }
            } finally {
                f.close()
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
                val serviceProof = AtomicReference<ChangePreviewProof?>()
                lateinit var serving: String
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
                    val creator =
                        buildJsonObject {
                            put("issuer", TestRealm.ISSUER)
                            put("subject", "sub-maya")
                        }
                    val ofService = serviceProof.get()
                    if (ofService != null && request["fullRef"] == JsonPrimitive(ofService.fullRef)) {
                        val answer = Json.encodeToJsonElement(ofService).jsonObject
                        when (person) {
                            null -> call.json(200, JsonObject(answer + ("creator" to creator)).toString())
                            creator -> call.json(200, answer.toString())
                            else -> call.json(403, "{}")
                        }
                    } else if (call.requestHeaders.getFirst("Authorization") == "Bearer $verifier" &&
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
                    columns() shouldBe before
                    // Force a new served commit, so the check exercises DDL rather than the same-commit shortcut.
                    serving = f.changeVerdictCatalog { it + "\n// served refresh after preview\n" }
                    client.post("/automation/refresh") { bearerAuth(operator) }.status shouldBe HttpStatusCode.OK
                    columns() shouldBe before
                }

                val second = "model/maya/2"
                serviceProof.set(
                    proof.copy(
                        changeId = "00000000-0000-0000-0000-000000000002",
                        fullRef = "refs/heads/$second",
                        head = f.previewColumn(second),
                    ),
                )
                f.api(
                    previewAuthorityOrigin = origin,
                    previewTokenUrl = tokenUrl,
                    extraConfig = """automation.previews.refreshRoles = "analysts"""",
                    serving = serving,
                ) { _ ->
                    val studio = realm.service(clientId = "studio", roles = listOf("analysts"))
                    val maya = realm.person(roles = emptyList())

                    suspend fun previews(token: String) =
                        Json
                            .parseToJsonElement(client.get("/automation/") { bearerAuth(token) }.bodyAsText())
                            .jsonObject
                            .getValue("previews")
                            .jsonArray
                            .map { it.jsonObject["branch"] }
                    client.post("/automation/refresh?branch=$second") { bearerAuth(operator) }.status shouldBe
                        HttpStatusCode.Forbidden
                    client.post("/automation/refresh") { bearerAuth(studio) }.status shouldBe HttpStatusCode.Forbidden
                    client.post("/automation/refresh?branch=$second") { bearerAuth(studio) }.status shouldBe
                        HttpStatusCode.OK
                    previews(maya) shouldContain JsonPrimitive(second)
                    previews(studio) shouldBe emptyList()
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

        "no route of a run its caller drives answers any more" {
            val f = fixture()
            val operator = realm.person(roles = listOf("ops", "hartland-ops"))
            val run = "/automation/runs/${UUID.randomUUID()}"
            try {
                f.api(extraConfig = "automation.devRoutes = true") { _ ->
                    for (path in listOf(
                        "/automation/recipes/release_order/runs",
                        "$run/parts/candidates",
                        "$run/islands/verdict",
                        "$run/evaluate",
                        "$run/actions/release/perform",
                        "$run/actions/release/outcome",
                        "$run/revert",
                        "$run/close",
                        "/automation/deployments/release_native_event/actions/release/perform",
                        run.replace("/automation/", "/automation/dev/") + "/held/4711/commit",
                        run.replace("/automation/", "/automation/dev/") + "/held/4711/reject",
                    )) {
                        val response =
                            client.post(path) {
                                bearerAuth(operator)
                                contentType(ContentType.Application.Json)
                                setBody("{}")
                            }
                        withClue(path) { response.status shouldBe HttpStatusCode.NotFound }
                        withClue(path) { response.bodyAsText() shouldBe "" }
                    }
                    for (path in listOf("$run/digest", "$run/outputs/verdict", "$run/routes/release/details/order")) {
                        val response = client.get(path) { bearerAuth(operator) }
                        withClue(path) { response.status shouldBe HttpStatusCode.NotFound }
                        withClue(path) { response.bodyAsText() shouldBe "" }
                    }
                }
            } finally {
                f.close()
            }
        }

        "a past run's status, batch, protocol and route rows still read, also after a restart" {
            val f = fixture()
            try {
                val id = pastRun()
                val reads = listOf("", "/batch", "/protocol", "/routes/release")
                val operator = realm.person(username = "operator", roles = listOf("ops"))
                val roles = """automation.ops.roles = ["ops"]"""

                suspend fun ApplicationTestBuilder.read(path: String): JsonObject {
                    val reader = if (path == "/protocol") operator else f.token
                    val response = client.get("/automation/runs/$id$path") { bearerAuth(reader) }
                    withClue(path) { response.status shouldBe HttpStatusCode.OK }
                    client
                        .get("/automation/runs/$id$path") { bearerAuth(realm.person(subject = "another-subject")) }
                        .status shouldBe HttpStatusCode.Forbidden
                    return Json.parseToJsonElement(response.bodyAsText()).jsonObject
                }
                lateinit var first: List<JsonObject>
                f.api(extraConfig = roles) { _ ->
                    first = reads.map { read(it) }
                    val (status, batch, protocol, route) = first
                    status["status"] shouldBe JsonPrimitive("closed")
                    status["routeHistory"] shouldBe JsonPrimitive("available")
                    batch["mode"] shouldBe JsonPrimitive("preview")
                    batch.getValue("rows").jsonArray.size shouldBe 1
                    protocol
                        .getValue("sections")
                        .jsonObject
                        .getValue("automation")
                        .jsonArray
                        .isEmpty() shouldBe false
                    route["rowCount"] shouldBe JsonPrimitive(1)
                    route
                        .getValue("rows")
                        .jsonArray
                        .single()
                        .jsonObject["order_number"] shouldBe JsonPrimitive("4711")
                }
                f.api(extraConfig = roles) { _ -> reads.map { read(it) } shouldBe first }
            } finally {
                f.close()
            }
        }

        "the upkeep ends the runs an older version left open or waiting, and purges old route rows after a week" {
            val f = fixture()
            try {
                val old = Ledger(Duration.ofMinutes(30), Clock.offset(appClock, Duration.ofHours(-2)))
                val open = old.claimRun(RunOpen("release_order", callerSubject = "sub-maya")).runId
                val waiting = waitingRun(old)
                val history = pastRun(Clock.offset(appClock, Duration.ofDays(-401)))
                val closed = pastRun(Clock.offset(appClock, Duration.ofDays(-2)))
                val staged = f.stagedRun(closed.toString()).resolve("rows.arrow")
                val sibling = f.stagedRun(UUID.randomUUID().toString()).resolve("keep.arrow")
                for (path in listOf(staged, sibling)) {
                    Files.createDirectories(path.parent)
                    Files.writeString(path, "rows")
                }
                f.api { _ ->
                    withTimeout(25_000) {
                        while (Files.exists(staged)) delay(25)
                    }
                    runStatus(open) shouldBe RunStatus.ABANDONED
                    runStatus(waiting) shouldBe RunStatus.FAILED
                    Files.readString(sibling) shouldBe "rows"
                }
                // The first start keeps the number of days, and nothing goes before that has stood for seven days.
                routeRows(history) shouldBe 1L
                LedgerTestDb.ranUntil(Instant.now().minus(Duration.ofHours(528)))
                f.api(extraConfig = "automation.clock.skew = -528h") { _ ->
                    withTimeout(25_000) {
                        while (routeRows(history) > 0) delay(25)
                    }
                    runStatus(history) shouldBe RunStatus.CLOSED
                    routeRows(closed) shouldBe 1L
                }
            } finally {
                f.close()
            }
        }
    })

/** The clock of the service under test: [ApplicationRuntimeFixture] sets it 30 days back. */
private val appClock = Clock.offset(Clock.systemUTC(), Duration.ofHours(-720))

/** A run of `sub-maya` whose close held one row for a decision that nobody made. */
private fun waitingRun(ledger: Ledger): UUID {
    val id = ledger.claimRun(RunOpen("release_order", callerSubject = "sub-maya")).runId
    val key = buildJsonObject { put("order_number", "4711") }
    val held =
        ApplyRow(
            1,
            "er.entity.order",
            "update",
            key,
            set = buildJsonObject { put("held_for", "Sales") },
            group = key,
        )
    OldRuns.evaluated(
        id,
        EvaluationResult(VerdictSummary(mapOf("hold" to RouteSummary(1, "saved")), 0), emptyList()),
        appClock.instant(),
        OldBatch(listOf(held)),
    )
    OldRuns.close(id, "held", appClock.instant())
    return id
}

/** A closed dry run of `sub-maya` with one proposed row and one row of route `release`, as the ledger kept it. */
private fun pastRun(clock: Clock = appClock): UUID {
    val ledger = Ledger(Duration.ofMinutes(30), clock)
    val id =
        ledger
            .claimRun(
                RunOpen(
                    "release_order",
                    callerSubject = "sub-maya",
                    dryRun = true,
                    openingProtocol = buildJsonObject { put("event", "opened") },
                ),
            ).runId
    val key = buildJsonObject { put("order_number", "4711") }
    OldRuns.evaluated(
        id,
        EvaluationResult(VerdictSummary(mapOf("release" to RouteSummary(1, "saved")), 0), emptyList()),
        clock.instant(),
        OldBatch(listOf(ApplyRow(1, "er.entity.release_order_verdict", "insert", key, row = key))),
        mapOf("release" to listOf(key)),
    )
    OldRuns.close(id, "preview", clock.instant())
    return id
}

private fun routeRows(run: UUID): Long =
    transaction { RunRouteRows.selectAll().where { RunRouteRows.run eq run }.count() }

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
) : AutoCloseable {
    val token = realm.person()

    val requests = CopyOnWriteArrayList<RunRequest>()
    private val source = ApprovalFixture.copyTo(root.resolve("source")).also(::completeWriterCatalogs)
    private val author = PersonIdent("Fixture Owner", "owner@example.org")
    private val commit: String
    val bundle: Bundle
    private val server =
        // Not forPort(0): macOS can hand out a port that is held on 127.0.0.1, and that process answers then.
        NettyServerBuilder
            .forAddress(InetSocketAddress("127.0.0.1", 0))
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
                                        request.context,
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
        val programs = source.resolve("automation/programs.json")
        if (!namedIdentity) {
            programs.writeText(
                programs.readText().replace(
                    "\"run_as\": \"identity.automation_decider\"",
                    "\"run_as\": \"caller\"",
                ),
            )
        }
        if (offlineDeployment) {
            world.writeText(
                world.readText().replace(
                    "def executor native",
                    "def executor offline { extends: python_offline }\n    def executor native",
                ),
            )
            programs.writeText(
                programs.readText().replace(
                    "\"deployments\": {",
                    "\"deployments\": {\n                \"release_offline\": { " +
                        "\"program\": \"release_on_placement\", \"target\": \"offline\", \"run_as\": \"caller\", \"ungoverned\": true },",
                ),
            )
        }
        // ⚑AU-S31-4: an on-event run lives by its sync budget. These specs drive the async (202) path with a 50 ms
        // sync wait and a batch deadline, so their keyed program runs in batch mode.
        programs.writeText(
            programs.readText().replace(
                "\"release_on_placement\": { \"recipe\": \"release_order\", \"port\": \"key\", \"mode\": \"on_event\"",
                "\"release_on_placement\": { \"recipe\": \"release_order\", \"port\": \"key\", \"mode\": \"batch\"",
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
            RecipeLoader(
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

    fun stagedRun(id: String): Path = root.resolve("staging/runs/$id")

    suspend fun api(
        graceHours: Long = 1,
        previewAuthorityOrigin: String? = null,
        previewTokenUrl: String? = null,
        previewAuthorityCa: Path? = null,
        previewTokenCa: Path? = null,
        extraConfig: String = "",
        /** The service's own loader, which passes the recipes of the fixture over. */
        asShipped: Boolean = false,
        /** The commit that is served once the service is up. */
        serving: String = commit,
        /** The places that the service gives its loader. */
        held: (List<HeldFiles>) -> Unit = {},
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
            automation.clock.skew = -720h
            automation.budgets.syncDefault = 50ms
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
                    if (asShipped) {
                        module(config)
                    } else {
                        module(
                            config,
                            loaderOf = { _, clock, places ->
                                held(places)
                                RecipeLoader(AuthorMap(emptyMap()), clock)
                            },
                        )
                    }
                    installed = this
                }
                startApplication()
                withTimeout(15_000) {
                    while (true) {
                        val health = client.get("/automation/health").bodyAsText()
                        if (health.contains(serving)) break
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
