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
import org.tatrman.automation.api.RoleGate
import org.tatrman.automation.MutableClock
import org.tatrman.automation.api.DecisionReaders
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
import org.tatrman.automation.staging.StagingRefused
import org.tatrman.automation.staging.StagingStore
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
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
        val operator = realm.person("olga", listOf(OPS))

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
            keep: Long = 1_000_000,
            block: (BundleReplica) -> Unit,
        ) {
            val door = Answering(parts)
            val decide = DecideStep(Decisions(door, 1_000, keep, Long.MAX_VALUE), staging, Duration.ofSeconds(60))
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

        /** The status with the code, the body and the `Retry-After`; an operator asks unless it is somebody else. */
        fun BundleReplica.case(
            run: Any,
            token: String = operator,
            user: String? = null,
            most: Long = 1_000_000,
            rows: KeptRows = KeptRows { null },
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
                        ) {
                            val readers = DecisionReaders(setOf(OPS), RoleGate({ bundles.served }, verifier))
                            caseRoutes(RunCases(rig.db, staging, most, rows), protocol, readers)
                        }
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
                    case.jsonObject.keys shouldBe setOf("piece", "request", "asOf", "responses", "result")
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
                    // As the decisions had it.
                    val started =
                        b.rig
                            .rows("SELECT started_at FROM automation.runs WHERE id = ?", run) {
                                it.getObject(1, OffsetDateTime::class.java).toInstant()
                            }.single()
                    case.at("asOf") shouldBe json("\"$started\"")
                    b.rig
                        .protocol(run)
                        .mapNotNull { it["asOf"] }
                        .distinct() shouldBe listOf(case.at("asOf"))
                    case.at("responses").jsonObject.keys shouldBe setOf("blocks", "verdict", "release", "lines")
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
                    // The write before it was not sent.
                    case.at("responses", "lines", "afterSkippedWrite") shouldBe json("true")
                    listOf(
                        "blocks",
                        "verdict",
                    ).map { "afterSkippedWrite" in case.at("responses", it).jsonObject } shouldBe
                        listOf(false, false)
                    case.at("result").jsonObject.keys shouldBe
                        setOf("status", "returned", "decisions", "refused", "effects", "failure")
                    case.at("result").jsonObject.forEach { (name, value) -> value shouldBe sealed.getValue(name) }
                    case.at("result", "status") shouldBe json("\"partial\"")
                    case.at("result", "returned", "route") shouldBe json("\"active\"")
                }
            }
        }

        "the set that a decision is given stands in the case under the step that read it, and there alone" {
            val rows = parts().rows.toList() + (AGREED to listOf(listOf(5L, false)))
            for (keyed in listOf(false, true)) {
                WorkflowRig.reset()
                if (keyed) {
                    dir.resolve(WorkflowBundles.manifest("decide_given")).let {
                        it.writeText(
                            it.readText().replace(
                                Regex("\"key\": *\\{ *}"),
                                "\"key\": {\"block_id\": \"lines.block_id\"}",
                            ),
                        )
                    }
                }
                served(PartsDoor(*rows.toTypedArray())) { b ->
                    val run = b.done(GIVEN, """{"order": 3}""", id = "given-$keyed")
                    val (status, text) = b.case(run)
                    withClue(text) {
                        status shouldBe "200"
                        json(text).at("responses", "lines") shouldBe
                            json("""{"rows": [{"block_id": 5, "short_quantity": 2}]}""")
                        val reads = json(text).at("responses", "verdicts", "reads").jsonObject
                        reads.values.single() shouldBe
                            json("""[{"block_id": 5, "substitute_agreed": false}]""")
                        "${json(text).at("result", "decisions")}" shouldContain "2 pieces short"
                    }
                    b.rig.execute("UPDATE automation.runs SET staging_released_at = clock_timestamp()")
                    b.case(run).first shouldBe "410 staging-released"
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

        "a run that was cancelled, ran out of its time or was paused has no case, although its rows are there" {
            val parts = parts()
            served(parts) { b ->
                for (key in listOf("""{"block_id": 7}""", "{}")) {
                    for ((how, stop) in mapOf<String, (UUID) -> Unit>(
                        "was cancelled" to { b.rig.runs.cancel(chat, RunRef.ByRun("$it")) },
                        "ran out of its time" to { b.rig.expire(it) },
                    )) {
                        val at = CountDownLatch(1)
                        val go = CountDownLatch(1)
                        parts.onRead = {
                            at.countDown()
                            go.await(30, TimeUnit.SECONDS)
                        }
                        val run = b.ask(STATE, key, id = "$how $key".filter { it.isLetterOrDigit() })
                        try {
                            at.await(30, TimeUnit.SECONDS) shouldBe true
                            stop(run)
                        } finally {
                            go.countDown()
                        }
                        val failure = b.sealed(run).getValue("failure").jsonObject
                        withClue("$how $key: $failure") {
                            // The step itself has its answer: only the run's end tells.
                            b.rig.journal(run).single() shouldContain " ok "
                            val (status, text) = b.case(run)
                            status shouldBe "409 case_not_available"
                            text shouldContain how
                        }
                    }
                }
                parts.onRead = {}
                val paused = b.done(STATE, """{"block_id": 7}""", id = "paused")
                b.case(paused).first shouldBe "200"
                b.rig.execute(
                    "UPDATE automation.runs SET result = jsonb_set(result, '{failure}', " +
                        "'{\"step\": null, \"kind\": \"paused\", \"message\": \"paused\"}') WHERE id = ?",
                    paused,
                )
                b.case(paused).let { (status, text) ->
                    status shouldBe "409 case_not_available"
                    text shouldContain "the pause"
                }
            }
        }

        "a run that failed by something else than the piece's own word has no case, though all steps were answered" {
            val own = staging

            fun BundleReplica.none(
                run: UUID,
                step: String,
            ) {
                val failure = sealed(run).getValue("failure").jsonObject
                withClue("$failure") { failure.text("kind") to failure.text("step") shouldBe ("step" to step) }
                val (status, text) = case(run)
                status shouldBe "409 case_not_available"
                text shouldContain "the step $step failed, and that is not what the piece decides"
            }
            // The store takes the rows that a decision was made from, and not its verdicts.
            staging =
                object : StagingStore by own {
                    override fun putIfAbsent(
                        path: String,
                        bytes: ByteArray,
                    ): Boolean {
                        if (path.endsWith("lines.1.arrow")) throw StagingRefused("no space left")
                        return own.putIfAbsent(path, bytes)
                    }
                }
            served { it.none(it.done(), "lines") }
            // The memory runs out where the run returns its values: every step has its answer.
            WorkflowRig.reset()
            var reads = 0
            staging =
                object : StagingStore by own {
                    override fun get(path: String): ByteArray =
                        if (++reads == 4) throw OutOfMemoryError("Java heap space") else own.get(path)
                }
            served { it.none(it.done(ONE, """{"order": 3}"""), "ttr_return_1") }
            // Nor has one that asks for the one value of a set with two rows.
            WorkflowRig.reset()
            staging = own
            served { it.none(it.done(ONE, """{"order": 4}"""), "block") }
        }

        "a run that failed by the text's own word is a case, and a failure of a kind that nobody knows yet is none" {
            served { b ->
                val run = b.done(CHECKED, """{"block": -1}""")
                val (status, text) = b.case(run)
                withClue(text) {
                    status shouldBe "200"
                    json(text).at("result", "failure", "kind") shouldBe json("\"fail\"")
                }
                b.rig.execute(
                    "UPDATE automation.runs SET result = jsonb_set(result, '{failure,kind}', '\"later\"') WHERE id = ?",
                    run,
                )
                b.case(run).first shouldBe "409 case_not_available"
            }
        }

        "one case is made at a time, and one over many rows needs the place of a large evaluation too" {
            val long = "x".repeat(600_000)
            val door =
                PartsDoor(BLOCKS to listOf(listOf(7L, 10L, long + long), listOf(8L, 20L, "active")))
            served(door, keep = 4_000_000) { b ->
                val few = b.done(STATE, """{"block_id": 8}""", id = "few")
                val asked = mutableListOf<String>()
                var closed = 0
                val rows =
                    KeptRows {
                        asked += it
                        AutoCloseable { closed++ }
                    }
                b.case(few, rows = rows).first shouldBe "200"
                asked shouldBe emptyList()
                for ((id, key) in listOf("key" to """{"block_id": 7}""", "all" to "{}")) {
                    val run = b.done(STATE, key, id = id)
                    b.case(run, most = 4_000_000).let { (status, _, again) ->
                        status to again shouldBe ("503 why_busy" to "1")
                    }
                    b.case(run, most = 4_000_000, rows = rows).first shouldBe "200"
                    asked.last() shouldContain "$run"
                }
                asked.size to closed shouldBe (2 to 2)
                // While somebody has a question of that kind, nobody else gets an answer.
                rows.alone { b.case(few, rows = rows) }.let { (status, _, again) ->
                    status to again shouldBe ("503 why_busy" to "1")
                }
                b.case(few, rows = rows).first shouldBe "200"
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

        "a batch whose rows were not kept has no case, nor one whose record does not say what an LLM answered" {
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
                // What is left of the calls names the relation that an LLM answered.
                val calls = """[{"relation": "typing", "call": "order_remark_type", "form": "sha256:0"}]"""
                with("""{"llmCalls": {"notKept": true, "bytes": 2000000, "calls": $calls}}""", "typed").first shouldBe
                    "409 inputs_not_kept"
            }
        }

        "a case is for who may ask why: an operator, and of a trial its person, but not the client that asked" {
            served { b ->
                val run = b.done()
                val shy = realm.service("shy", listOf(DESK))
                val unknown = "404 request_unknown"
                val refused = "403 identity"
                b.case(run).first shouldBe "200"
                // The same for a run that is not there, and for one without any rows.
                for (token in listOf(chat.token, shy, maya)) {
                    listOf(run, UUID.randomUUID())
                        .map {
                            b.case(it, token = token).let { (a, text) ->
                                a to text
                            }
                        }.toSet()
                        .let {
                            it.single().first shouldBe refused
                        }
                }
                b.case(run, token = chat.token, user = maya).first shouldBe unknown
                b.case(UUID.randomUUID()).first shouldBe refused
                b.case("nothing").first shouldBe "400 bad-request"
                runBlocking { b.bundles.refresh(SLOT, checkNotNull(Caller.of(maya))) }
                val trial = b.ask(more = """$DRY, "slot": "$SLOT"""", id = "trial", user = maya)
                await("the trial is sealed") {
                    b.rig.runs
                        .read(chat, RunRef.ByRun("$trial"), maya)
                        .result
                }
                b.case(trial, token = chat.token).first shouldBe refused
                b.case(trial, token = shy, user = maya).first shouldBe "403 client_unknown"
                b.case(trial, token = chat.token, user = realm.person("karel", listOf(DESK))).first shouldBe unknown
                val (status, text) = b.case(trial, token = chat.token, user = maya)
                status shouldBe "200"
                b.case(trial).second shouldBe text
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
    override suspend fun query(query: DoorQuery): QueryAnswer {
        val asked =
            query.bindings.values
                .single()
                .value
                .toString()
        val table =
            when {
                "remark" in query.sql ->
                    table(listOf("block_type" to "text", "remark" to "text"), listOf(listOf("payment", null)))
                // For one of a set, and of the order 4 there are two.
                asked == "3" || asked == "4" ->
                    table(
                        listOf("block_id" to "int", "short_quantity" to "int"),
                        listOf(listOf(5L, 2L), listOf(6L, 2L)).take(if (asked == "4") 2 else 1),
                    )
                else ->
                    table(
                        listOf("block_id" to "int", "block_type" to "text"),
                        listOf(listOf(1L, "payment"), listOf(2L, "a \"stock\" ž")),
                    )
            }
        return QueryAnswer(table, false, emptySet(), "hero_world")
    }

    private fun table(
        columns: List<Pair<String, String>>,
        rows: List<List<Any?>>,
    ) = Table(columns.map { (name, type) -> ManifestColumn(name, type) }, rows)
}

private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

/** Stands for what the installation has set up, and no caller may read. */
private const val HOST = "store.internal"
private const val DESK = "hartland-order-desk"
private const val OPS = "hartland-ops"
private val BLOCKS = listOf("block_id", "order_number", "state")
private const val SLOT = "model/maya/1"
private const val DRY = """, "dryRun": true"""
private const val TRY = """"workflow": "try_block""""
private const val ONE = """"workflow": "one_of_a_set""""
private const val GIVEN = """"workflow": "decide_given""""
private val AGREED = listOf("block_id", "substitute_agreed")
private const val CHECKED = """"workflow": "checked_block""""
private const val STATE = """"recipe": "still_blocked""""

private val WORLD =
    """
    def client chat {
        keycloak_client: "chat", delivery: callback, callback_format: webhook, callback_addresses: ["https://shop.example/done"],
        may_impersonate: true, user_roles: [role.order_desk]
    }
    def grant { who: role.order_desk, recipe: *, as: caller }
    def grant { who: role.order_desk, workflow: *, as: caller }
    def deployment state { recipe: still_blocked, run_as: caller }
    def deployment lines { recipe: line_fits, run_as: caller }
    def deployment tried { workflow: try_block, run_as: caller }
    def deployment one { workflow: one_of_a_set, run_as: caller }
    def deployment checked { workflow: checked_block, run_as: caller }
    def deployment given { workflow: decide_given, run_as: caller }
    """
