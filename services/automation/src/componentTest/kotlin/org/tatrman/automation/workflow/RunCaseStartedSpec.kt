// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import com.google.protobuf.ByteString
import com.typesafe.config.ConfigFactory
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.PersonIdent
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.bundle.ApprovalFps
import org.tatrman.automation.bundle.ApprovalRecord
import org.tatrman.automation.bundle.Approver
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.delivery.Receiver
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.ledger.LedgerBundles
import org.tatrman.automation.module
import org.tatrman.automation.runner.ArrowTables
import org.tatrman.automation.runner.Table
import org.tatrman.plan.v1.PlanNode
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.ErReadScope
import org.tatrman.query.v1.QueryServiceGrpcKt
import org.tatrman.query.v1.RunRequest
import org.tatrman.worker.v1.ResultBatch
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * A dry run on the whole service, over HTTP and through its own door to a `query` that is a stand-in: what the run
 * read is in the service's own staging store, and the case has it from there.
 */
class RunCaseStartedSpec :
    StringSpec({
        val realm = TestRealm()
        val columns = listOf("block_id" to "int", "order_number" to "int", "state" to "text")
        val blocks =
            Table(
                columns.map { (name, type) -> ManifestColumn(name, type) },
                listOf(listOf(7L, 10L, "active"), listOf(8L, 20L, "removed")),
            )
        val server =
            NettyServerBuilder
                .forAddress(InetSocketAddress("127.0.0.1", 0))
                .addService(
                    object : QueryServiceGrpcKt.QueryServiceCoroutineImplBase() {
                        override suspend fun compile(request: RunRequest): CompileResponse =
                            CompileResponse
                                .newBuilder()
                                .setPlan(PlanNode.getDefaultInstance())
                                .setErReads(ErReadScope.getDefaultInstance())
                                .build()

                        override fun run(request: RunRequest): Flow<ResultBatch> =
                            flowOf(
                                ResultBatch
                                    .newBuilder()
                                    .setBatchRowCount(blocks.rows.size.toLong())
                                    .setArrowIpc(ByteString.copyFrom(ArrowTables.encode(blocks)))
                                    .build(),
                            )
                    },
                ).build()
                .start()
        val dir = WorkflowBundles.compiledNow()
        val own = Files.createTempDirectory("case-started-")
        val receiver = Receiver()
        afterSpec {
            server.shutdownNow().awaitTermination()
            realm.close()
            receiver.close()
            listOf(dir, own).forEach { it.toFile().deleteRecursively() }
        }

        "the running service answers a dry run with the rows it read, explains its candidates and sends the result" {
            WorkflowRig.reset()
            dir.resolve("model/worlds/hero.ttrm").let {
                val text =
                    it.readText().replace(
                        "https://process-engine.hartland.example/engine-rest",
                        receiver.address,
                    )
                it.writeText(text.trimEnd().removeSuffix("}") + STATE + "\n}\n")
            }
            val owner = PersonIdent("Process Owner", "owner@example.org")
            Git.init().setDirectory(dir.toFile()).setInitialBranch("master").call().use {
                it.add().addFilepattern(".").call()
                it
                    .commit()
                    .setMessage("all")
                    .setAuthor(owner)
                    .setCommitter(owner)
                    .setSign(false)
                    .call()
            }
            val bundle = WorkflowBundles.load(dir)
            val approver = Approver({ bundle }, LedgerBundles(), Instant::now)
            val piece = bundle.pieces.getValue("still_blocked").manifest
            val fps = ApprovalFps(piece.fingerprints.text, piece.fingerprints.values)
            approver.approve(piece.kind, piece.name, fps, "values", "olga")
            // Its approval asks for a golden case, and this is how the first one is made: so the row alone.
            val approved = "${UUID.randomUUID()}"
            LedgerBundles().approve(
                ApprovalRecord(approved, piece.kind, piece.name, piece.kind, fps, "olga", "${Instant.now()}"),
            )
            for (use in piece.uses.filter { it.kind == "rule_set" }) {
                approver.approve(use.kind, use.name, ApprovalFps(fp = use.fingerprint), use.kind, "olga")
            }
            val deployed = ApprovalFps(fp = bundle.deploymentFps.getValue("state"))
            approver.approve("deployment", "state", deployed, "deployment", "olga")
            val config =
                """
                telemetry.enabled = false
                automation.door.queryUrl = "127.0.0.1:${server.port}"
                automation.door.metadataUrl = "127.0.0.1:1"
                automation.door.routes = "hero/erp_db=erp"
                automation.auth.jwksUrl = "${realm.jwksUrl}"
                automation.auth.issuer = "${TestRealm.ISSUER}"
                automation.auth.audience = "${TestRealm.AUDIENCE}"
                automation.ops.roles = ["$OPS"]
                automation.pgSchemas = "hero=case_hero"
                automation.verdicts.sink = direct
                automation.connections.PROCESS_ENGINE = "engine:word"
                automation.callbacks.credentials = "PROCESS_ENGINE"
                automation.staging.path = "${own.resolve("staging")}"
                automation.bundle.git.url = "${dir.toUri()}"
                automation.bundle.git.checkoutDir = "${own.resolve("checkout")}"
                automation.db { ${LedgerTestDb.config.root().render().trim().removeSurrounding("{", "}")} }
                """.trimIndent()
            val client = realm.service("process-engine", listOf("hartland-order-desk"))
            val operator = realm.person("olga", listOf(OPS))
            try {
                testApplication {
                    application {
                        module(
                            ConfigFactory
                                .parseString(config)
                                .withFallback(ConfigFactory.parseResources("application.conf"))
                                .resolve(),
                        )
                    }
                    startApplication()

                    suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject
                    withTimeout(30_000) {
                        val db = LedgerTestDb.ready().getDataSource()
                        while (
                            db
                                .readCommitted { c ->
                                    c.query("SELECT 1 FROM automation.served_bundles") { it.getInt(1) }
                                }.isEmpty()
                        ) {
                            delay(50)
                        }
                    }
                    val asked =
                        this.client.post("/automation/requests") {
                            bearerAuth(client)
                            contentType(ContentType.Application.Json)
                            setBody(
                                """{"recipe": "still_blocked", "requestId": "one", "key": {}, "dryRun": true,
                                    "callback": {"address": "${receiver.address}", "correlation": "p-1"}}""",
                            )
                        }
                    withClue(asked.bodyAsText()) { asked.status.value shouldBe 202 }
                    val place = checkNotNull(asked.headers["Location"])
                    withTimeout(90_000) {
                        while (this@testApplication
                                .client
                                .get(place) { bearerAuth(client) }
                                .json()
                                .text("status") ==
                            "running"
                        ) {
                            delay(50)
                        }
                    }
                    val case = this.client.get("$place/case") { bearerAuth(operator) }
                    withClue(case.bodyAsText()) {
                        case.status.value shouldBe 200
                        val responses = case.json().getValue("responses").jsonObject
                        responses
                            .getValue("decide")
                            .jsonObject
                            .getValue("reads")
                            .jsonObject.values
                            .single() shouldBe
                            Json.parseToJsonElement(
                                """[{"block_id": 7, "order_number": 10, "state": "active"},
                                    {"block_id": 8, "order_number": 20, "state": "removed"}]""",
                            )
                    }
                    val run = place.substringAfterLast('/')
                    val why =
                        this.client.get("/automation/runs/$run/steps/decide/why") {
                            bearerAuth(operator)
                            parameter("key", """{"block_id": 8}""")
                        }
                    withClue(why.bodyAsText()) { why.status.value shouldBe 200 }
                    val sent = await("the result is sent") { receiver.got.firstOrNull() }
                    sent.path shouldBe "/back/message"
                    sent.headers["x-ttr-run-id"] shouldBe run
                    sent.headers["authorization"] shouldBe "Basic ZW5naW5lOndvcmQ="
                    sent.json().text("processInstanceId") shouldBe "p-1"
                }
            } finally {
                // The service has closed the pool it made; the other specs go on with theirs.
                Database.connect(LedgerTestDb.ready().getDataSource())
                transaction { exec("DROP SCHEMA IF EXISTS case_hero CASCADE") }
            }
        }
    })

private const val OPS = "hartland-ops"
private val STATE =
    """
    def grant { who: role.order_desk, recipe: still_blocked, as: caller }
    def deployment state { recipe: still_blocked, run_as: caller }
    """
