// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import com.google.protobuf.ByteString
import com.typesafe.config.ConfigFactory
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.PersonIdent
import org.jetbrains.exposed.v1.jdbc.Database
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.bundle.ApprovalBook
import org.tatrman.automation.bundle.ApprovalFps
import org.tatrman.automation.bundle.Approver
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.Bundles
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.config.PreviewsConfig
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.journal.Pause
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.ledger.LedgerBundles
import org.tatrman.automation.llm.LlmConfig
import org.tatrman.automation.llm.LlmGateway
import org.tatrman.automation.llm.StandInGateway
import org.tatrman.automation.module
import org.tatrman.automation.runner.ArrowTables
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.runner.Table
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ValuesNode
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.QueryServiceGrpcKt
import org.tatrman.query.v1.RunRequest
import org.tatrman.worker.v1.ResultBatch
import shared.libs.db.common.DatabaseConnection
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/** A workflow whose recipe has an LLM type a customer's remarks, with a stand-in for the gateway. */
class TypingStepsSpec :
    StringSpec({
        beforeEach { WorkflowRig.reset() }

        fun <T> ledger(work: (java.sql.Connection) -> T): T = LedgerTestDb.ready().getDataSource().readCommitted(work)

        "on the started service a request gets the route, the remarks with their types, and an account of the calls" {
            val db = LedgerTestDb.ready().getDataSource()
            val dir = served()
            val own = Files.createTempDirectory("typing-service-")
            val realm = TestRealm()
            val gateway = StandInGateway()
            val query =
                NettyServerBuilder
                    .forAddress(InetSocketAddress("127.0.0.1", 0))
                    .addService(Rows)
                    .build()
                    .start()
            try {
                commit(dir)
                WorkflowBundles.load(dir).approve("decide_typed")
                gateway.answering = { """{"remark_type": "${if ("quickly" in it) "release_now" else "no_request"}"}""" }
                val config =
                    """
                    telemetry.enabled = false
                    automation.door.queryUrl = "127.0.0.1:${query.port}"
                    automation.door.metadataUrl = "127.0.0.1:1"
                    automation.door.routes = "hero/erp_db=erp"
                    automation.auth.jwksUrl = "${realm.jwksUrl}"
                    automation.auth.issuer = "${TestRealm.ISSUER}"
                    automation.pgSchemas = "hero=typing_hero"
                    automation.verdicts.sink = direct
                    automation.auth.audience = "${TestRealm.AUDIENCE}"
                    automation.ops.roles = ["ops"]
                    automation.llm { gatewayUrl = "${gateway.url}", gatewayKey = "ttrk-key", costCenter = "orders-1" }
                    automation.staging.path = "${own.resolve("staging")}"
                    automation.bundle.git { url = "${dir.toUri()}", checkoutDir = "${own.resolve("checkout")}" }
                    automation.db { ${LedgerTestDb.config.root().render().trim().removeSurrounding("{", "}")} }
                    """.trimIndent()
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
                    withTimeout(30_000) {
                        while (ledger { c -> c.query("SELECT 1 FROM automation.served_bundles") { 1 } }.isEmpty()) {
                            delay(50)
                        }
                    }
                    val token = realm.service("chat", listOf("hartland-order-desk"))
                    val asked =
                        client.post("/automation/requests") {
                            bearerAuth(token)
                            contentType(ContentType.Application.Json)
                            setBody("""{"workflow": "decide_typed", "key": {"block": 1}, "requestId": "r-1"}""")
                        }
                    withClue(asked.bodyAsText()) { asked.status.value shouldBe 202 }
                    val result = ended(checkNotNull(asked.headers["Location"]), token)
                    withClue("$result") {
                        result.text("status") shouldBe "done"
                        result.getValue("returned") shouldBe
                            json("""{"route": "release", "because": "2 remarks, none asks for a change"}""")
                        result.getValue("decisions") shouldBe
                            json(
                                """[{"step": "verdict", "recipe": "release_comment_block", "candidate": {"block_id": 1},
                                    "route": "release", "because": "2 remarks, none asks for a change",
                                    "values": {"remarks_read": null},
                                    "remarks": [{"text": "come quickly", "type": "release_now"},
                                                {"text": "thanks", "type": "no_request"}]}]""",
                            )
                    }
                    val run = result.text("runId")
                    gateway.asked.map { it.headers["x-turn-ref"] } shouldBe listOf(run, run)
                    val document =
                        client.get("/automation/runs/$run/protocol") {
                            bearerAuth(realm.person("olga", listOf("ops")))
                        }
                    val text = document.bodyAsText()
                    withClue(text) { document.status.value shouldBe 200 }
                    val calls =
                        json(text)
                            .find("llmCalls")!!
                            .jsonArray
                            .single()
                            .jsonObject
                    calls.text("model") shouldBe "typing-small"
                    gateway.asked.map { it.form }.toSet() shouldBe setOf(calls.text("form"))
                    calls
                        .getValue(
                            "asked",
                        ).jsonArray
                        .map {
                            it.jsonObject
                                .text("prompt")
                                .lines()
                                .first()
                        } shouldContainExactlyInAnyOrder
                        listOf("come quickly", "thanks").map { "A customer wrote this remark on an order: $it" }
                    val why =
                        client.get("/automation/runs/$run/steps/verdict/why") {
                            bearerAuth(realm.person("olga", listOf("ops")))
                            url.parameters.append("key", """{"block_id": 1}""")
                        }
                    withClue(why.bodyAsText()) { why.status.value shouldBe 200 }
                    why.bodyAsText() shouldContain "none asks for a change"
                    gateway.asked shouldHaveSize 2
                }
            } finally {
                Database.connect(db)
                ledger { it.exec("DROP SCHEMA IF EXISTS typing_hero CASCADE") }
                query.shutdownNow().awaitTermination()
                gateway.close()
                realm.close()
                for (folder in listOf(dir, own)) folder.toFile().deleteRecursively()
            }
        }

        "a process is killed during a call: the next one asks again, and the result is the normal one" {
            val dir = WorkflowBundles.compiledNow()
            val gateway = StandInGateway()
            ledger { c ->
                c.exec(
                    "CREATE OR REPLACE FUNCTION automation.as_caller() RETURNS trigger LANGUAGE plpgsql AS " +
                        "'BEGIN NEW.deployment := ''release_blocked_order''; NEW.mode := ''caller''; RETURN NEW; END'",
                )
                c.exec(
                    "CREATE OR REPLACE TRIGGER as_caller BEFORE INSERT ON automation.runs " +
                        "FOR EACH ROW EXECUTE FUNCTION automation.as_caller()",
                )
            }
            try {
                val held = Files.createTempDirectory("killed-typing")
                gateway.stays(Duration.ofMinutes(2))
                gateway.answering = { """{"remark_type": "no_request"}""" }
                BundleReplica(
                    "r0",
                    { WorkflowBundles.checkout(dir) },
                    KilledTyping.performers(gateway.client, held),
                ).use { r ->
                    r.refresh()
                    r.rig.workflows
                        .all()
                        .forEach(r.rig.engine::deploy)
                    val run =
                        r.rig.runs
                            .request(
                                WorkflowRig.CALLER,
                                """{"workflow": "decide_typed", "requestId": "one", "key": {"block": 1}}""",
                            ).id
                    HeldProcess(held, gateway.url, KilledTyping::class.java).use { process ->
                        process.awaiting("a call has left") { gateway.asked.firstOrNull() }
                        process.kill()
                    }
                    val before = gateway.asked.size
                    r.rig.engine.start()
                    val result = r.rig.sealed(run)
                    withClue("$result") {
                        result.text("status") shouldBe "done"
                        result
                            .getValue("decisions")
                            .jsonArray
                            .single()
                            .jsonObject
                            .getValue("remarks") shouldBe
                            json(
                                """[{"text": "come quickly", "type": "no_request"}, {"text": "thanks", "type": "no_request"}]""",
                            )
                    }
                    r.rig.journal(run).first() shouldBe "verdict finished ok - 2"
                    // Each of the two texts again.
                    gateway.asked.size shouldBe before + 2
                    ledger { c ->
                        c.query("SELECT count(*) FROM automation.verdict_rows WHERE run_id = ?", run) { it.getInt(1) }
                    } shouldBe listOf(1)
                }
            } finally {
                ledger { it.exec("DROP FUNCTION automation.as_caller() CASCADE") }
                gateway.close()
                dir.toFile().deleteRecursively()
            }
        }
    }) {
    /** The database behind `query`: one order with an active block and two remarks. */
    private object Rows : QueryServiceGrpcKt.QueryServiceCoroutineImplBase() {
        /** The door has every statement checked before it reads: this one reads what it may. */
        override suspend fun compile(request: RunRequest): CompileResponse =
            CompileResponse
                .newBuilder()
                .setPlan(PlanNode.newBuilder().setValues(ValuesNode.getDefaultInstance()))
                .setErReads(request.allowedErReads)
                .build()

        override fun run(request: RunRequest): Flow<ResultBatch> {
            val table =
                if ("order_remark" in request.source) {
                    Table(columns("block_id" to "int", "remark" to "varchar"), REMARKS)
                } else {
                    Table(columns("block_id" to "int", "order_number" to "int", "state" to "varchar"), listOf(BLOCK))
                }
            return flowOf(ResultBatch.newBuilder().setArrowIpc(ByteString.copyFrom(ArrowTables.encode(table))).build())
        }

        private fun columns(vararg of: Pair<String, String>) = of.map { (name, type) -> ManifestColumn(name, type) }
    }

    internal companion object {
        val BLOCK = listOf(1L, 10L, "active")
        val REMARKS = listOf(listOf(1L, "come quickly"), listOf(1L, "thanks"))
        private val WORLD =
            """
            |    def client chat { keycloak_client: "chat", delivery: poll, user_roles: [role.order_desk] }
            |    def grant { who: role.order_desk, workflow: decide_typed, as: caller }
            |    def deployment typed { workflow: decide_typed, run_as: caller }
            """.trimMargin()

        private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

        /** The first value under [name], wherever it stands. */
        private fun JsonElement.find(name: String): JsonElement? =
            when (this) {
                is JsonObject -> this[name] ?: values.firstNotNullOfOrNull { it.find(name) }
                is JsonArray -> firstNotNullOfOrNull { it.find(name) }
                else -> null
            }

        private suspend fun ApplicationTestBuilder.ended(
            at: String,
            token: String,
        ): JsonObject =
            withTimeout(110_000) {
                val read: suspend () -> HttpResponse = { client.get(at) { bearerAuth(token) } }
                var now = json(read().bodyAsText()).jsonObject
                while (now.text("status") == "running") {
                    delay(50)
                    now = json(read().bodyAsText()).jsonObject
                }
                now
            }

        private fun commit(dir: Path) {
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
        }

        /** The commit with a client that may ask for the workflow, and with the golden case that an approval asks for. */
        fun served(): Path =
            WorkflowBundles.compiledNow().also { dir ->
                val golden = "\"tests\": [\"two_remarks\"]"
                for ((file, change) in listOf(
                    "model/worlds/hero.ttrm" to ("    def grant {" to "$WORLD\n    def grant {"),
                    WorkflowBundles.manifest("release_comment_block") to ("\"tests\": []" to golden),
                )) {
                    dir.resolve(file).let { it.writeText(it.readText().replaceFirst(change.first, change.second)) }
                }
            }

        /** The workflow, its recipe, what the recipe uses, and the deployment. */
        fun Bundle.approve(
            workflow: String,
            book: ApprovalBook = LedgerBundles(),
        ) {
            val recipe =
                pieces
                    .getValue(workflow)
                    .manifest.uses
                    .single { it.kind == "recipe" }
                    .name

            val bundle = this
            val approver = Approver({ bundle }, book, Instant::now)
            for (piece in listOf(workflow, recipe).map { pieces.getValue(it).manifest }) {
                val fps = ApprovalFps(piece.fingerprints.text, piece.fingerprints.values)
                for (kind in listOf(piece.kind, "values")) approver.approve(piece.kind, piece.name, fps, kind, "olga")
                for (use in piece.uses.filter { it.kind == "rule_set" || it.kind == "llm_call" }) {
                    approver.approve(use.kind, use.name, ApprovalFps(fp = use.fingerprint), use.kind, "olga")
                }
            }
            val typed = ApprovalFps(fp = deploymentFps.getValue("typed"))
            approver.approve("deployment", "typed", typed, "deployment", "olga")
        }
    }
}

/** The process that is killed: a replica that has the served bundle from the ledger. */
object KilledTyping {
    fun performers(
        gateway: LlmGateway,
        dir: Path,
    ): Performers {
        val door =
            PartsDoor(
                listOf("block_id", "order_number", "state") to listOf(TypingStepsSpec.BLOCK),
                listOf("block_id", "remark") to TypingStepsSpec.REMARKS,
            )
        val staging = LocalStagingStore(dir.resolve("staging"))
        val typist = Typist(gateway, 4, 500, 3)
        val decisions = Decisions(door, 1_000, 1_000_000, Long.MAX_VALUE, typist = typist)
        val decide = DecideStep(decisions, staging, Duration.ofSeconds(60))
        return ServicePerformers(QueryCall(door, emptySet(), staging, 100), CallDefaults(), decide, typist = typist)
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val (host, port, dir, gateway) = args
        val db = HeldProcess.database(host, port)
        val service = DatabaseConnection(db).also { it.init() }.getDataSource()
        val bundles =
            Bundles(
                "master",
                PreviewsConfig(emptyList(), 24),
                { error("this process reads no git") },
                WorkflowBundles.loader(),
                LedgerBundles(),
                deploy = {},
            )
        val asks = LlmGateway(checkNotNull(LlmConfig.of(gateway, "ttrk-key", "orders-1")))
        val workflows = ServedWorkflows(bundles, performers(asks, Path.of(dir)))
        WorkflowEngine(db, service, workflows, WorkflowConfig("r0"), Pause(service)).start()
        Thread.sleep(Long.MAX_VALUE)
    }
}
