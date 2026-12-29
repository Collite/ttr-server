// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import com.typesafe.config.ConfigFactory
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.cibseven.bpm.engine.ProcessEngines
import org.cibseven.bpm.engine.impl.cfg.ProcessEngineConfigurationImpl
import org.cibseven.bpm.engine.impl.interceptor.Command
import org.cibseven.bpm.engine.impl.interceptor.CommandExecutor
import org.jetbrains.exposed.v1.jdbc.Database
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.workflow.ProcedureStandIn
import org.tatrman.automation.workflow.WorkflowRig
import org.tatrman.automation.workflow.text
import org.tatrman.query.v1.QueryServiceGrpcKt
import org.tatrman.query.v1.RunRequest
import org.tatrman.worker.v1.ResultBatch
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.sql.Types
import kotlin.time.Duration.Companion.seconds

/**
 * A raw call on the whole service, over HTTP and through its own door to a `query` that is reached by gRPC. That one is a
 * stand-in: it makes the call in the test's PostgreSQL.
 */
class DirectStartedSpec :
    StringSpec({
        val db = LedgerTestDb.ready().getDataSource()
        val realm = TestRealm()
        val staging = Files.createTempDirectory("direct-started-")
        val standIn = ProcedureStandIn()
        val server =
            NettyServerBuilder
                .forAddress(InetSocketAddress("127.0.0.1", 0))
                .addService(
                    object : QueryServiceGrpcKt.QueryServiceCoroutineImplBase() {
                        override fun run(request: RunRequest): Flow<ResultBatch> = standIn.run(request)
                    },
                ).build()
                .start()
        beforeSpec {
            WorkflowRig.reset()
            db.readCommitted { c ->
                c.exec("CREATE SCHEMA demo")
                c.exec("CREATE TABLE demo.notes (block_id bigint, action_id text)")
                c.exec(
                    "CREATE PROCEDURE demo.note_block(IN block_id bigint, IN action_id text, " +
                        "OUT result_code integer) " +
                        "LANGUAGE sql AS 'INSERT INTO demo.notes VALUES (block_id, action_id); SELECT 0'",
                )
            }
        }
        afterSpec {
            db.readCommitted { it.exec("DROP SCHEMA demo CASCADE") }
            server.shutdownNow().awaitTermination()
            realm.close()
            staging.toFile().deleteRecursively()
        }

        suspend fun started(
            more: String = "",
            block: suspend ApplicationTestBuilder.() -> Unit,
        ) {
            val jdbc = db.connection.use { URI(it.metaData.url.removePrefix("jdbc:")) }
            val config =
                ConfigFactory
                    .parseString(
                        """
                        $more
                        automation.db {
                            host = "${jdbc.host}"
                            port = "${jdbc.port}"
                            database = "automation"
                            user = "automation"
                            password = "automation"
                        }
                        automation.door.queryUrl = "127.0.0.1:${server.port}"
                        automation.door.metadataUrl = "127.0.0.1:1"
                        automation.door.procedureRoutes = "hero/hartland_erp=erp-write/erp-main"
                        automation.auth.jwksUrl = "${realm.jwksUrl}"
                        automation.auth.issuer = "${TestRealm.ISSUER}"
                        automation.auth.audience = "${TestRealm.AUDIENCE}"
                        automation.ops.roles = ["ops"]
                        automation.staging.path = "$staging"
                        telemetry.enabled = false
                        """.trimIndent(),
                    ).withFallback(ConfigFactory.parseResources("application.conf"))
                    .resolve()
            try {
                testApplication {
                    application { module(config) }
                    startApplication()
                    block()
                }
            } finally {
                Database.connect(db)
            }
        }

        val own = mapOf(TestRealm.AUDIENCE to listOf("raw-write"))
        val caller = realm.service("chat", listOf("hartland-order-desk"), clientRoles = own)

        suspend fun ApplicationTestBuilder.call(id: String) =
            client.post("/automation/raw/procedure") {
                bearerAuth(caller)
                setBody(
                    """{"world": "hero", "connection": "hartland_erp", "procedure": "demo.note_block", "code": "result_code",
                        "args": {"block_id": 7, "action_id": null}, "idempotency": "action_id", "returns": {"0": "done"},
                        "requestId": "$id"}""",
                )
            }

        suspend fun HttpResponse.answered(): JsonObject {
            val text = bodyAsText()
            withClue(text) { status shouldBe HttpStatusCode.OK }
            return Json.parseToJsonElement(text).jsonObject
        }

        "the probe of the whole service tells an engine that has lost its thread" {
            started {
                client.get("/health").status shouldBe HttpStatusCode.OK
                val engine = ProcessEngines.getProcessEngine("automation").processEngineConfiguration
                (engine as ProcessEngineConfigurationImpl).commandExecutorTxRequired =
                    object : CommandExecutor {
                        override fun <T> execute(command: Command<T>): T = throw OutOfMemoryError("Java heap space")
                    }
                // The thread asks for jobs again after `engine.acquireMaxWaitMs` at the latest.
                eventually(30.seconds) { client.get("/health").status shouldBe HttpStatusCode.ServiceUnavailable }
                Json.parseToJsonElement(client.get("/health").bodyAsText()).jsonObject.text("status") shouldBe "DOWN"
            }
        }

        "a raw call writes once, its caller reads what became of it, and an operator reads its protocol" {
            standIn.answers({ asked ->
                val code =
                    db.readCommitted { c ->
                        c.prepareCall("CALL ${asked.node.procedure}(?, ?, ?)").use { s ->
                            s.setObject(1, asked.args["block_id"])
                            s.setObject(2, asked.args["action_id"])
                            s.registerOutParameter(3, Types.INTEGER)
                            s.execute()
                            s.getInt(3)
                        }
                    }
                ProcedureStandIn.row(code)(asked)
            })
            started {
                val answer = call("a").answered()
                answer.text("status") shouldBe "done"
                answer.getValue("effect").jsonObject.text("effect") shouldBe "done_confirmed"
                call("a").answered() shouldBe answer
                val run = answer.text("runId")
                db.readCommitted { c ->
                    c.query("SELECT block_id, action_id FROM demo.notes") { it.getLong(1) to it.getString(2) }
                } shouldBe listOf(7L to "$run/call")
                val result = client.get("/automation/requests/$run") { bearerAuth(caller) }.answered()
                result.text("raw") shouldBe "demo.note_block"
                val operator = realm.person("olga", listOf("ops"))
                val document = client.get("/automation/runs/$run/protocol") { bearerAuth(operator) }.answered()
                val sections = document.getValue("sections").jsonObject
                for (section in listOf("request", "admission", "result")) {
                    withClue(section) { sections.getValue(section).jsonArray.size shouldBe 1 }
                }
            }
        }

        "the raw route is not there when the installation switches it off" {
            started("automation.raw.enabled = false") {
                call("b").status shouldBe HttpStatusCode.NotFound
            }
        }
    })
