// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.MutableClock
import org.tatrman.automation.api.ON_BEHALF_OF
import org.tatrman.automation.api.caseRoutes
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.installRequestErrors
import org.tatrman.automation.bundle.ApprovalReader
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.PreviewPerson
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.protocol.ProtocolRecorder
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorQuery
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.runner.QueryAnswer
import org.tatrman.automation.runner.Table
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.automation.staging.StagingStore
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** A dry run read back as a golden case: what was asked, what every read answered, and what came of it. */
class RunCaseSpec :
    StringSpec({
        val realm = TestRealm()
        afterSpec { realm.close() }
        val verifier =
            CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER))
        val chat = checkNotNull(Caller.of(realm.service("chat", listOf(DESK))))
        val maya = realm.person("maya", listOf(DESK, Changes.REFRESHER))

        lateinit var dir: Path
        lateinit var staging: StagingStore
        beforeEach {
            WorkflowRig.reset()
            staging = LocalStagingStore(Files.createTempDirectory("run-case"))
            dir = WorkflowBundles.compiledNow()
            dir.resolve("model/worlds/hero.ttrm").let {
                it.writeText(it.readText().trimEnd().removeSuffix("}") + WORLD + "\n}\n")
            }
        }
        afterEach { dir.toFile().deleteRecursively() }

        fun parts() =
            PartsDoor(
                listOf("block_id", "order_number", "state") to
                    listOf(listOf(7L, 10L, "active"), listOf(8L, 20L, "removed")),
                listOf("line_id", "quantity", "item") to listOf(listOf(1L, 5L, 1L), listOf(2L, 5L, 2L)),
                listOf("line_id", "low", "high") to listOf(listOf(1L, 6L, 9L)),
            )

        fun served(
            parts: PartsDoor = parts(),
            block: (BundleReplica) -> Unit,
        ) {
            val door = Answering(parts)
            val decide = DecideStep(Decisions(door, 1_000, 1_000_000), staging, Duration.ofSeconds(60))
            val performers =
                ServicePerformers(
                    QueryCall(door, setOf("hero/erp"), staging, 100),
                    CallDefaults(),
                    decide,
                    ProcedureCall(door, emptyMap()),
                )
            val changes = Changes(dir, PreviewPerson(TestRealm.ISSUER, "sub-maya"))
            BundleReplica("r0", { WorkflowBundles.checkout(dir) }, performers, changes, verifier) { bundles ->
                ServedAdmission(
                    { bundles.served },
                    performers,
                    ApprovalReader { _, _, _ -> true },
                    verifier,
                    bundles::previewAt,
                )
            }.use {
                it.refresh()
                it.rig.engine.start()
                block(it)
            }
        }

        fun BundleReplica.ask(
            of: String = TRY,
            key: String = """{"block": 7}""",
            more: String = DRY,
            id: String = "one",
            user: String? = null,
        ): UUID = rig.runs.request(chat, """{$of, "requestId": "$id", "key": $key$more}""", user).id

        fun BundleReplica.done(
            of: String = TRY,
            key: String = """{"block": 7}""",
            more: String = DRY,
            id: String = "one",
        ): UUID = ask(of, key, more, id).also { sealed(it) }

        val clock = MutableClock(Instant.now())
        beforeEach { clock.now = Instant.now() }

        /** The status with the code, the body and the `Retry-After`. */
        fun BundleReplica.case(
            run: Any,
            token: String = chat.token,
            user: String? = null,
            most: Long = 1_000_000,
        ): Triple<String, String, String?> {
            lateinit var answer: Triple<String, String, String?>
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    install(Authentication) { AutomationBearerProvider.register(this, verifier) }
                    install(StatusPages) {
                        installAutomationErrors()
                        installRequestErrors()
                    }
                    val protocol = ProtocolRecorder(Ledger(Duration.ofMinutes(30), clock, Duration.ofDays(30)))
                    routing {
                        authenticate(
                            AUTOMATION_AUTH,
                        ) { caseRoutes(rig.runs, RunCases(rig.db, staging, most), protocol) }
                    }
                }
                val got =
                    client.get("/automation/requests/$run/case") {
                        bearerAuth(token)
                        user?.let { header(ON_BEHALF_OF, it) }
                    }
                val body = got.bodyAsText()
                val code = (json(body).jsonObject["error"] as? JsonObject)?.text("code").orEmpty()
                answer = Triple("${got.status.value} $code".trim(), body, got.headers["Retry-After"])
            }
            return answer
        }

        fun JsonElement.at(vararg path: String): JsonElement =
            path.fold(this) { there, name -> there.jsonObject.getValue(name) }

        "a dry run with a read, a decision by a key, a batch and a write is a case with every answer it was given" {
            served { b ->
                // The callback is no part of the case: its address can hold a secret.
                val callback = """{"address": "https://shop.example/done?token=s3cret", "correlation": "c-1"}"""
                val run = b.done(more = """$DRY, "origin": "a spec", "callback": $callback""")
                val sealed =
                    b.rig.runs
                        .read(chat, RunRef.ByRun("$run"))
                        .result!!
                val (status, text) = b.case(run)
                val case = json(text)
                withClue(text) {
                    status shouldBe "200"
                    case.jsonObject.keys shouldBe setOf("piece", "request", "responses", "result")
                    case.at("piece") shouldBe
                        json(
                            """{"kind": "workflow", "name": "try_block", "fingerprint": "${
                                b.bundles.served!!.pieces.getValue("try_block").manifest.fingerprints.text
                            }"}""",
                        )
                    case.at("request") shouldBe
                        json(
                            """{"requestId": "one", "workflow": "try_block", "key": {"block": 7}, "origin": "a spec",
                                "dryRun": true}""",
                        )
                    case.at("responses").jsonObject.keys shouldBe setOf("blocks", "verdict", "lines", "release")
                    case.at("responses", "blocks") shouldBe
                        json(
                            """{"rows": [{"block_id": 1, "block_type": "payment"},
                                         {"block_id": 2, "block_type": "a \"stock\" ž"}]}""",
                        )
                    case
                        .at("responses", "verdict", "reads")
                        .jsonObject.values
                        .single() shouldBe
                        json("""[{"block_id": 7, "order_number": 10, "state": "active"}]""")
                    case
                        .at("responses", "lines", "reads")
                        .jsonObject.values
                        .toSet() shouldBe
                        setOf(
                            json(
                                """[{"line_id": 1, "quantity": 5, "item": 1}, {"line_id": 2, "quantity": 5, "item": 2}]""",
                            ),
                            json("""[{"line_id": 1, "low": 6, "high": 9}]"""),
                        )
                    case.at("responses", "release") shouldBe json("""{"outcome": null}""")
                    case.at("result").jsonObject.keys shouldBe
                        setOf("status", "returned", "decisions", "refused", "effects", "failure")
                    case.at("result").jsonObject.forEach { (name, value) -> value shouldBe sealed.getValue(name) }
                    case.at("result", "status") shouldBe json("\"partial\"")
                    case.at("result", "returned", "route") shouldBe json("\"active\"")
                }
            }
        }

        "a case of a recipe, for a key and for all candidates" {
            served { b ->
                val fingerprint =
                    b.bundles.served!!
                        .pieces
                        .getValue("still_blocked")
                        .manifest.fingerprints.text
                val rows =
                    listOf(
                        """{"block_id": 7, "order_number": 10, "state": "active"}""",
                        """{"block_id": 8, "order_number": 20, "state": "removed"}""",
                    )
                for ((key, read) in listOf("""{"block_id": 8}""" to rows.drop(1), "{}" to rows)) {
                    val run = b.done(STATE, key, id = "read-${read.size}")
                    val (status, text) = b.case(run)
                    withClue(text) {
                        status shouldBe "200"
                        json(text).at("piece") shouldBe
                            json("""{"kind": "recipe", "name": "still_blocked", "fingerprint": "$fingerprint"}""")
                        json(text).at("request", "recipe") shouldBe json("\"still_blocked\"")
                        json(text)
                            .at("responses", "decide", "reads")
                            .jsonObject.values
                            .single() shouldBe
                            json("[${read.joinToString()}]")
                    }
                }
            }
        }

        "a decision that ended in a refusal, or in no candidate, is a case too: it has the rows it was made from" {
            served { b ->
                for ((line, read) in listOf(2 to 1, 9 to 0)) {
                    val run = b.done(""""recipe": "line_fits"""", """{"line_id": $line}""", id = "$line")
                    val (status, text) = b.case(run)
                    withClue(text) {
                        status shouldBe "200"
                        json(text).at("result", "status") shouldBe json("\"failed\"")
                        json(text)
                            .at("responses", "decide", "reads")
                            .jsonObject.values
                            .sumOf { (it as kotlinx.serialization.json.JsonArray).size } shouldBe read
                    }
                }
            }
        }

        "a run that wrote, one that has not ended and one with a read that failed have no case, and each is told why" {
            val parts = parts()
            served(parts) { b ->
                val real = b.done(STATE, """{"block_id": 7}""", more = "", id = "real")
                b.case(real).let { (status, text) ->
                    status shouldBe "409 case_not_available"
                    text shouldContain "was not a dry one"
                }
                val at = CountDownLatch(1)
                val go = CountDownLatch(1)
                parts.onRead = {
                    at.countDown()
                    go.await(30, TimeUnit.SECONDS)
                    error("the read failed")
                }
                val run = b.ask(id = "held")
                try {
                    at.await(30, TimeUnit.SECONDS) shouldBe true
                    b.case(run).let { (status, text) ->
                        status shouldBe "409 case_not_available"
                        text shouldContain "has not ended"
                    }
                } finally {
                    go.countDown()
                }
                b.sealed(run).text("status") shouldBe "failed"
                b.case(run).let { (status, text) ->
                    status shouldBe "409 case_not_available"
                    text shouldContain "the step verdict"
                }
            }
        }

        "a case larger than a staged output may be is told by its size, which is that of its text" {
            served { b ->
                val run = b.done()
                val size =
                    b
                        .case(run)
                        .second
                        .toByteArray()
                        .size
                        .toLong()
                b.case(run, most = size).first shouldBe "200"
                val (status, text) = b.case(run, most = size - 1)
                status shouldBe "409 case_not_available"
                text shouldContain "$size bytes"
                b.case(run, most = 1).second shouldContain "$size bytes"
            }
        }

        "a case is there as long as its rows are" {
            served { b ->
                val run = b.done()
                val store = staging
                staging =
                    object : StagingStore by store {
                        override fun get(path: String): ByteArray = error("$HOST is away")
                    }
                b.case(run).let { (status, text, again) ->
                    status to again shouldBe ("503 connector-unavailable" to "1")
                    text shouldNotContain HOST
                }
                staging = store
                b.case(run).first shouldBe "200"
                store.deleteRun(run)
                b.case(run).first shouldBe "410 staging-released"
                // A decision by a key has its rows in the protocol, and needs nothing that was staged.
                val own = b.done(STATE, """{"block_id": 7}""", id = "own")
                b.rig.execute("UPDATE automation.runs SET staging_released_at = clock_timestamp()")
                b.case(run).first shouldBe "410 staging-released"
                b.case(own).first shouldBe "200"
                clock.now = Instant.now().plus(Duration.ofDays(31))
                b.case(own).first shouldBe "410 protocol-expired"
            }
        }

        "a batch whose rows were not kept has no case, and neither has a run that asked an LLM" {
            served { b ->
                fun with(
                    more: String,
                    id: String,
                ): Triple<String, String, String?> {
                    val run = b.done(STATE, "{}", id = id)
                    b.case(run).first shouldBe "200"
                    b.rig.execute(
                        "INSERT INTO automation.run_protocol (run, section, seq, payload) " +
                            "SELECT run, section, seq + 100, payload || '$more' " +
                            "FROM automation.run_protocol WHERE run = ? AND section = 'step'",
                        run,
                    )
                    return b.case(run)
                }
                with("""{"inputsRef": {"notKept": true, "why": "too large"}}""", "large").first shouldBe
                    "409 inputs_not_kept"
                val (status, text) = with("""{"llmCalls": [{"relation": "typing", "asked": []}]}""", "typed")
                status shouldBe "409 case_not_available"
                text shouldContain "the step decide asked an LLM"
            }
        }

        "a case is for who may read the run: another client has none, and a trial's is its person's alone" {
            served { b ->
                val run = b.done()
                val shy = realm.service("shy", listOf(DESK))
                val unknown = "404 request_unknown"
                b.case(run, token = shy).first shouldBe unknown
                b.case(UUID.randomUUID()).first shouldBe unknown
                b.case("nothing").first shouldBe unknown
                runBlocking { b.bundles.refresh(SLOT, checkNotNull(Caller.of(maya))) }
                val trial = b.ask(more = """$DRY, "slot": "$SLOT"""", id = "trial", user = maya)
                await("the trial is sealed") {
                    b.rig.runs
                        .read(chat, RunRef.ByRun("$trial"), maya)
                        .result
                }
                b.case(trial).first shouldBe unknown
                b.case(trial, user = realm.person("karel", listOf(DESK))).first shouldBe unknown
                val (status, text) = b.case(trial, user = maya)
                status shouldBe "200"
                json(text).at("request") shouldBe
                    json(
                        """{"requestId": "trial", "workflow": "try_block", "key": {"block": 7}, "slot": "$SLOT",
                            "dryRun": true}""",
                    )
                text shouldNotContain "sub-maya"
            }
        }
    })

/** [parts], and for the query of the workflow the blocks of an order. */
private class Answering(
    private val parts: PartsDoor,
) : Door by parts {
    override suspend fun query(query: DoorQuery): QueryAnswer =
        QueryAnswer(
            Table(
                listOf(ManifestColumn("block_id", "int"), ManifestColumn("block_type", "text")),
                listOf(listOf(1L, "payment"), listOf(2L, "a \"stock\" ž")),
            ),
            false,
            emptySet(),
            "hero_world",
        )
}

private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

/** Stands for what the installation has set up, and no caller may read. */
private const val HOST = "store.internal"
private const val DESK = "hartland-order-desk"
private const val SLOT = "model/maya/1"
private const val DRY = """, "dryRun": true"""
private const val TRY = """"workflow": "try_block""""
private const val STATE = """"recipe": "still_blocked""""

private val WORLD =
    """
    def client chat {
        keycloak_client: "chat", delivery: callback, callback_format: webhook, callback_addresses: ["https://shop.example/done"],
        may_impersonate: true, user_roles: [role.order_desk]
    }
    def grant { who: role.order_desk, recipe: *, as: caller }
    def grant { who: role.order_desk, workflow: try_block, as: caller }
    def deployment state { recipe: still_blocked, run_as: caller }
    def deployment lines { recipe: line_fits, run_as: caller }
    def deployment tried { workflow: try_block, run_as: caller }
    """
