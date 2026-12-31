// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.ktor.client.request.HttpRequestBuilder
import io.grpc.Status.Code.PERMISSION_DENIED
import io.grpc.Status.Code.UNAVAILABLE
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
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
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.api.ownRoles
import org.tatrman.automation.api.ON_BEHALF_OF
import org.tatrman.automation.api.directRoutes
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.installRequestErrors
import org.tatrman.automation.api.protocolRoutes
import org.tatrman.automation.api.requestRoutes
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.protocol.ProtocolRecorder
import org.tatrman.automation.workflow.ProcedureStandIn.Asked
import org.tatrman.automation.workflow.ProcedureStandIn.Companion.message
import org.tatrman.automation.workflow.ProcedureStandIn.Companion.row
import org.tatrman.automation.workflow.ProcedureStandIn.Companion.status
import org.tatrman.worker.v1.ResultBatch
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

/** The two direct routes over HTTP with verified tokens, on the product's own door over a stand-in `query`. */
class DirectRoutesSpec :
    StringSpec({
        lateinit var runs: ProcedureRuns
        beforeEach {
            WorkflowRig.reset()
            runs = ProcedureRuns()
        }
        afterEach { runs.close() }

        class Api(
            val http: ApplicationTestBuilder,
            val replica: BundleReplica,
        ) {
            suspend fun post(
                path: String,
                body: String,
                token: String? = runs.token(GUARDED, RAW_WRITE),
                vararg headers: Pair<String, String>,
            ): HttpResponse =
                http.client.post(path) {
                    token?.let { bearerAuth(it) }
                    headers.forEach { (name, value) -> header(name, value) }
                    setBody(body)
                }

            suspend fun get(path: String): HttpResponse = http.client.get(path) { bearerAuth(runs.token()) }

            fun count(): Int = replica.rig.rows("SELECT count(*) FROM automation.runs") { it.getInt(1) }.single()

            fun <T> of(
                run: UUID,
                column: String,
                read: (java.sql.ResultSet) -> T,
            ): T = replica.rig.rows("SELECT $column FROM automation.runs WHERE id = ?", run, read = read).single()
        }

        fun api(
            audience: String? = TestRealm.AUDIENCE,
            raw: Boolean = true,
            start: Boolean = true,
            mapped: Boolean = true,
            block: suspend Api.() -> Unit,
        ) {
            val routes =
                mapOf(
                    "hero/hartland_erp" to
                        org.tatrman.automation.runner
                            .ProcedureRoute("erp-write", "erp-main"),
                )
            runs.served(if (mapped) routes else emptyMap(), start) { r ->
                // As the engine's start does, which here comes later or not at all.
                if (!start) {
                    r.rig.workflows
                        .all()
                        .forEach(r.rig.engine::deploy)
                }
                testApplication {
                    application {
                        install(ContentNegotiation) { json() }
                        install(Authentication) { AutomationBearerProvider.register(this, runs.verifier) }
                        install(StatusPages) {
                            installAutomationErrors()
                            installRequestErrors()
                        }
                        routing {
                            authenticate(AUTOMATION_AUTH) {
                                directRoutes(runs.direct(r), audience, raw, r.rig.pause::holds)
                                requestRoutes(r.rig.runs, r.rig.pause::holds)
                                protocolRoutes(
                                    ProtocolRecorder(Ledger(Duration.ofMinutes(30))),
                                    setOf(OPS),
                                    ownRoles(runs.verifier),
                                )
                            }
                        }
                    }
                    Api(this, r).block()
                }
            }
        }

        suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

        suspend fun HttpResponse.answered(wanted: HttpStatusCode = HttpStatusCode.OK): JsonObject {
            val text = bodyAsText()
            withClue(text) { status shouldBe wanted }
            return json()
        }

        suspend fun HttpResponse.refused(
            wanted: HttpStatusCode,
            code: String,
        ) = withClue(bodyAsText()) {
            status shouldBe wanted
            json().getValue("error").jsonObject.text("code") shouldBe code
        }

        fun JsonObject.run(): UUID = UUID.fromString(text("runId"))

        fun JsonObject.effect(): Map<String, String>? =
            (get("effect") as? JsonObject)?.mapValues { (_, value) -> (value as? JsonPrimitive)?.content ?: "$value" }

        fun ask(
            args: String = """{"block_id": 7}""",
            id: String = "r-1",
        ) = """{"args": $args, "requestId": "$id"}"""

        fun raw(vararg changes: Pair<String, JsonElement?>): String =
            JsonObject(
                changes.fold(RAW_BODY.toMap()) { all, (name, value) ->
                    if (value == null) all - name else all + (name to value)
                },
            ).toString()

        fun json(text: String) = Json.parseToJsonElement(text)
        val key =
            arrayOf(
                "args" to json("""{"block_id": 7, "action_id": null}"""),
                "idempotency" to JsonPrimitive("action_id"),
            )
        val confirmed = mapOf("effect" to "done_confirmed", "code" to "0")

        "a call performs a modeled operation with its key, as its caller, and is recorded as a run" {
            runs.query.answers(row(0))
            api {
                val answer = post(call("release_order_block"), ask()).answered()
                val run = answer.run()
                answer.text("status") shouldBe "done"
                confirmed.forEach { (name, value) -> answer.effect()!![name] shouldBe value }
                val sent = runs.query.asked.single()
                sent.check shouldBe false
                sent.args shouldBe mapOf("block_id" to 7L, "action_id" to "$run/call")
                sent.node.connection shouldBe "erp-main"
                sent.request.world shouldBe "erp-write"
                sent.user shouldBe "chat"
                sent.roles shouldContainExactly listOf(ProcedureRuns.DESK)
                of(run, "kind") { it.getString(1) } shouldBe "call"
                of(run, "bundle_id") { it.getString(1) } shouldBe replica.bundles.served!!.id
                replica.rig.journal(run) shouldContainExactly listOf("call finished ok done_confirmed 1")
                val result = get("/automation/requests/$run").answered()
                result.text("schema") shouldBe "result/v1"
                result.text("call") shouldBe "release_order_block"
                result.keys shouldNotContain "workflow"
                result.keys shouldNotContain "returned"
                for (section in listOf("request", "admission", "result")) {
                    withClue(section) { replica.rig.protocol(run, section).size shouldBe 1 }
                }
                val step = replica.rig.protocol(run).last()
                step.getValue("route") shouldBe json("""{"world": "erp-write", "connection": "erp-main"}""")
                replica.rig.engineIsEmpty()
            }
        }

        "a raw call performs a procedure that no model names, and pins no bundle" {
            runs.query.answers(row(0))
            api {
                val answer = post(RAW, raw()).answered()
                val run = answer.run()
                confirmed.forEach { (name, value) -> answer.effect()!![name] shouldBe value }
                val sent = runs.query.asked.single()
                sent.node.procedure shouldBe "erp.release_order_block"
                sent.node.codeOut shouldBe "result_code"
                sent.args shouldBe mapOf("block_id" to 7L)
                sent.user shouldBe "chat"
                of(run, "kind") { it.getString(1) } shouldBe "raw"
                of(run, "bundle_id") { it.getString(1) } shouldBe null
                get("/automation/requests/$run").answered().text("raw") shouldBe "erp.release_order_block"
                replica.rig.engineIsEmpty()
            }
        }

        for ((path, other) in listOf(call("release_order_block") to RAW_WRITE, RAW to GUARDED)) {
            "a try at $path without its role is recorded, and makes no run" {
                api {
                    post(path, ask(), runs.token(other)).refused(HttpStatusCode.Forbidden, "identity")
                    replica.rig.rows(
                        "SELECT client, principal, request_id, workflow, code FROM automation.admission_refusals",
                    ) { row -> (1..5).map { row.getString(it) } } shouldBe
                        listOf(listOf("chat", "chat", null, path, "identity"))
                    count() shouldBe 0
                }
            }
        }

        /** What a raw call came to, by the answers to its sends. */
        class Row(
            val what: String,
            val answers: List<(Asked) -> Flow<ResultBatch>>,
            val effect: Map<String, String>?,
            val sends: Int = 1,
            val changes: List<Pair<String, JsonElement?>> = emptyList(),
        )

        fun unconfirmed(why: String) = mapOf("effect" to "done_not_confirmed", "why" to why)
        for (row in listOf(
            Row(
                "a code it calls a refusal",
                listOf(row(1)),
                mapOf("effect" to "refused", "refusedBy" to "target", "reason" to "released already", "code" to "1"),
            ),
            Row(
                "a code it declares nothing for",
                listOf(row(0)),
                unconfirmed("undeclared_code") + ("code" to "0"),
                changes = listOf("returns" to null),
            ),
            Row(
                "an error of the database",
                listOf(message("procedure_failed", HOST, "57014")),
                unconfirmed("target_error") + ("code" to "57014"),
            ),
            Row(
                "the policy's no",
                listOf(status(PERMISSION_DENIED, HOST)),
                mapOf(
                    "effect" to "refused",
                    "refusedBy" to "policy",
                    "whose" to "identity",
                    "reason" to "PERMISSION_DENIED: the policy does not allow it",
                ),
            ),
            Row("a lost answer without a key", listOf(status(UNAVAILABLE, HOST), row(0)), unconfirmed("no_answer")),
            Row(
                "a lost answer with a key",
                listOf(status(UNAVAILABLE, HOST), row(0)),
                confirmed,
                sends = 2,
                changes = key.toList(),
            ),
            Row("a call that does not fit", listOf(message("procedure_shape", HOST)), null),
        )) {
            "raw: ${row.what}" {
                runs.query.answers(*row.answers.toTypedArray())
                api {
                    val answer = post(RAW, raw(*row.changes.toTypedArray())).answered()
                    answer.effect() shouldBe row.effect
                    "$answer" shouldNotContain HOST
                    val run = answer.run()
                    runs.query.sent.size shouldBe row.sends
                    if (row.sends > 1) {
                        runs.query.sent
                            .map { it.args["action_id"] }
                            .toSet() shouldBe setOf("$run/call")
                    }
                }
            }
        }

        val settled =
            arrayOf(
                "balance" to "12.50",
                "due" to "2027-01-31",
                "booked_at" to OffsetDateTime.parse("2026-12-28T10:00:00.5Z"),
                "share" to 0.25,
                "closed" to true,
                "entries" to 3L,
                "said" to "thanks",
            )
        val read =
            """"balance": 12.50, "due": "2027-01-31", "booked_at": "2026-12-28T10:00:00.500Z", "share": 0.25,
                "closed": true, "entries": 3, "said": "thanks""""
        val tags =
            """{"balance": "decimal", "due": "date", "booked_at": "timestamp", "share": "float", "closed": "bool",
                "entries": "int", "said": "text"}"""
        for ((path, body, outputs) in listOf(
            Triple(call("settle_invoice"), ask(INVOICE), """{"result_code": 0, $read}"""),
            Triple(RAW, raw("outs" to json(tags)), "{$read}"),
        )) {
            "what the procedure put out is in the answer, the result and the protocol: $path" {
                runs.query.answers(row(0, *settled))
                api {
                    val answer = post(path, body).answered()
                    withClue("the answer") { answer.getValue("effect").jsonObject["outputs"] shouldBe json(outputs) }
                    val run = answer.run()
                    val result = get("/automation/requests/$run").answered()
                    val effect = result.getValue("effects").jsonArray.single()
                    withClue("the result") { effect.jsonObject["outputs"] shouldBe json(outputs) }
                    withClue("the protocol") {
                        val kept = replica.rig.protocol(run, "result").single()
                        kept.getValue("effects").jsonArray.single() shouldBe effect
                        replica.rig.protocol(run).last()["returned"] shouldBe json(outputs)
                    }
                }
            }

            "what came with a code that is no success is in the protocol only: $path" {
                runs.query.answers(row(9, *settled))
                api {
                    val answer = post(path, body).answered()
                    val effect = answer.getValue("effect").jsonObject
                    effect.text("effect") shouldBe "done_not_confirmed"
                    effect.keys shouldNotContain "outputs"
                    val kept = replica.rig.protocol(answer.run()).last()
                    kept.getValue("returned").jsonObject["said"] shouldBe JsonPrimitive("thanks")
                }
            }
        }

        "a database's error is a refusal where the raw body says so" {
            runs.query.answers(message("procedure_failed", HOST, "23505"))
            api {
                val answer = post(RAW, raw("onError" to JsonPrimitive("refused"))).answered()
                answer.effect()!!["effect"] shouldBe "refused"
                answer.effect()!!["code"] shouldBe "23505"
            }
        }

        "a raw call of a connection that is not mapped fails, and nothing is asked" {
            api(mapped = false) {
                val answer = post(RAW, raw()).answered()
                answer.text("status") shouldBe "failed"
                answer.effect() shouldBe null
                runs.query.asked shouldBe emptyList()
            }
        }

        "each route is opened by its own role of the service's client, and by nothing else" {
            api {
                val bodies = mapOf(call("release_order_block") to ask(), RAW to raw())
                for ((path, own, other) in listOf(
                    Triple(call("release_order_block"), GUARDED, RAW_WRITE),
                    Triple(RAW, RAW_WRITE, GUARDED),
                )) {
                    val tokens =
                        mapOf(
                            "no role" to runs.token(),
                            "the other route's" to runs.token(other),
                            "a realm role of the name" to runs.token(roles = listOf(ProcedureRuns.DESK, own)),
                            "a role of another client" to runs.token(own, of = "studio"),
                        )
                    for ((what, token) in tokens) {
                        withClue("$path, $what") {
                            post(path, bodies.getValue(path), token).refused(HttpStatusCode.Forbidden, "identity")
                        }
                    }
                }
                count() shouldBe 0
                runs.query.asked shouldBe emptyList()
            }
        }

        "without the service's own client nobody holds either role" {
            api(audience = null) {
                post(call("release_order_block"), ask()).refused(HttpStatusCode.Forbidden, "identity")
                post(RAW, raw()).refused(HttpStatusCode.Forbidden, "identity")
                count() shouldBe 0
            }
        }

        "the raw route is not there when it is switched off, and the call route is" {
            runs.query.answers(row(0))
            api(raw = false) {
                post(RAW, raw()).status shouldBe HttpStatusCode.NotFound
                count() shouldBe 0
                post(call("release_order_block"), ask()).answered()
            }
        }

        "a user's header is ignored: the call goes as its caller, and nothing of the user is kept" {
            runs.query.answers(row(0))
            api {
                for ((path, body) in listOf(
                    call("release_order_block") to ask(id = "a"),
                    RAW to raw("requestId" to JsonPrimitive("b")),
                )) {
                    val run = post(path, body, headers = arrayOf(ON_BEHALF_OF to runs.person())).answered().run()
                    runs.query.asked
                        .last()
                        .user shouldBe "chat"
                    runs.query.asked.none { it.check } shouldBe true
                    of(run, "user_principal") { it.getString(1) } shouldBe null
                    val kept = listOf("request", "admission").flatMap { replica.rig.protocol(run, it) }
                    "$kept" shouldNotContain "maya"
                }
            }
        }

        "a caller that does not want to wait gets 202, and reads the run where the request's are" {
            runs.query.answers(row(0))
            api {
                for ((path, body) in listOf(
                    call("release_order_block") to ask(id = "a"),
                    RAW to raw("requestId" to JsonPrimitive("b")),
                )) {
                    val answer = post(path, body, headers = arrayOf("Prefer" to "respond-async"))
                    val run = answer.answered(HttpStatusCode.Accepted).run()
                    answer.json().keys shouldBe setOf("runId")
                    answer.headers[HttpHeaders.Location] shouldBe "/automation/requests/$run"
                    replica.sealed(run)
                    get("/automation/requests/$run").answered().text("status") shouldBe "done"
                }
            }
        }

        "a paused service refuses both before the token is read" {
            api {
                replica.rig.pause.set(true, null, "olga")
                for ((path, body) in listOf(call("release_order_block") to ask(), RAW to raw())) {
                    for (token in listOf(null, "no token", runs.token(GUARDED, RAW_WRITE))) {
                        val answer = post(path, body, token)
                        answer.refused(HttpStatusCode.ServiceUnavailable, "paused")
                        answer.headers[HttpHeaders.RetryAfter] shouldBe "30"
                    }
                }
                count() shouldBe 0
            }
        }

        "a pause that comes after the run is recorded holds its write" {
            api(start = false) {
                val async = arrayOf("Prefer" to "respond-async")
                val asked =
                    listOf(
                        post(call("release_order_block"), ask(id = "a"), headers = async),
                        post(RAW, raw("requestId" to JsonPrimitive("b")), headers = async),
                    ).map { it.answered(HttpStatusCode.Accepted).run() }
                replica.rig.pause.set(true, null, "olga")
                replica.rig.engine.start()
                for (run in asked) {
                    val result = replica.sealed(run)
                    result.text("status") shouldBe "failed"
                    result.getValue("failure").jsonObject.text("kind") shouldBe "paused"
                    result.getValue("effects").jsonArray.size shouldBe 0
                }
                runs.query.asked shouldBe emptyList()
            }
        }

        "the same id and content is the same run, and nothing is sent for it again" {
            runs.query.answers(row(0))
            api {
                for ((path, body) in listOf(
                    call("release_order_block") to ask(id = "a"),
                    RAW to raw("requestId" to JsonPrimitive("b")),
                )) {
                    val first = post(path, body).answered()
                    post(path, body).answered() shouldBe first
                }
                runs.query.asked.size shouldBe 2
                count() shouldBe 2
            }
        }

        "an id that was used for one route is a conflict on every other, in both orders" {
            runs.query.answers(row(0))
            val release =
                """{"workflow": "write_note", "deployment": "write_note", "requestId": "ID",
                    "key": {"block": 7}}"""
            val note = """{"args": {"block_id": 7}, "requestId": "ID"}"""
            // As near to each other as the routes let them be: the same procedure, the same argument.
            val asks =
                mapOf(
                    "request" to ("/automation/requests" to release),
                    "call" to (call("note_block") to note),
                    "raw" to
                        (
                            RAW to
                                raw(
                                    "procedure" to JsonPrimitive("erp.note_block"),
                                    "requestId" to JsonPrimitive("ID"),
                                )
                        ),
                )
            api {
                for ((one, first) in asks) {
                    for ((two, second) in asks) {
                        if (one == two) continue
                        val id = "$one-$two"
                        withClue(id) {
                            val run = post(first.first, first.second.replace("ID", id)).json().run()
                            replica.sealed(run)
                            val before = runs.query.asked.size
                            post(second.first, second.second.replace("ID", id))
                                .refused(HttpStatusCode.Conflict, "request_id_conflict")
                            runs.query.asked.size shouldBe before
                        }
                    }
                }
                count() shouldBe 6
            }
        }

        "an id that was used for one operation is a conflict for another with the same arguments" {
            runs.query.answers(row(0))
            api {
                post(call("release_order_block"), ask()).answered()
                post(call("note_block"), ask()).refused(HttpStatusCode.Conflict, "request_id_conflict")
                count() shouldBe 1
                runs.query.asked.size shouldBe 1
            }
        }

        "an id that was used for a raw call is a conflict when any one field differs" {
            runs.query.answers(row(0))
            val all =
                arrayOf(
                    "outs" to json("""{"said": "text"}"""),
                    "onError" to JsonPrimitive("refused"),
                    "args" to json("""{"block_id": 7, "action_id": null, "other_id": null}"""),
                    "idempotency" to JsonPrimitive("action_id"),
                )
            val changes =
                mapOf(
                    "world" to JsonPrimitive("other"),
                    "connection" to JsonPrimitive("other"),
                    "procedure" to JsonPrimitive("erp.note_block"),
                    "args" to json("""{"block_id": 8, "action_id": null, "other_id": null}"""),
                    "outs" to json("""{"said": "int"}"""),
                    "code" to JsonPrimitive("other"),
                    "returns" to json("""{"0": "done"}"""),
                    "onError" to JsonPrimitive("not_confirmed"),
                    "idempotency" to JsonPrimitive("other_id"),
                )
            api {
                post(RAW, raw(*all)).answered()
                changes.keys shouldBe Json.parseToJsonElement(raw(*all)).jsonObject.keys - "requestId"
                for (change in changes) {
                    withClue("${change.key}") {
                        post(RAW, raw(*all, change.toPair())).refused(HttpStatusCode.Conflict, "request_id_conflict")
                    }
                }
                count() shouldBe 1
                runs.query.asked.size shouldBe 1
            }
        }

        "the same id and body of another person at the same client is a conflict, and does not name the run" {
            runs.query.answers(row(0))
            api {
                for ((path, body) in listOf(
                    call("release_order_block") to ask(id = "a"),
                    RAW to raw("requestId" to JsonPrimitive("b")),
                )) {
                    val run = post(path, body).answered().run()
                    val other = post(path, body, runs.signedIn("maya", GUARDED, RAW_WRITE))
                    other.refused(HttpStatusCode.Conflict, "request_id_conflict")
                    other.bodyAsText() shouldNotContain "$run"
                }
                runs.query.asked.size shouldBe 2
            }
        }

        /** The four ways to a run: the read and the cancel, each by its own id and by the request's. */
        suspend fun Api.ways(
            run: Any,
            request: String,
            token: String,
            user: String? = null,
        ): List<HttpResponse> {
            val sent: HttpRequestBuilder.() -> Unit = {
                bearerAuth(token)
                user?.let { header(ON_BEHALF_OF, it) }
            }
            return listOf(
                http.client.get("/automation/requests/$run", sent),
                http.client.get("/automation/requests?requestId=$request", sent),
                http.client.post("/automation/requests/$run/cancel", sent),
                http.client.post("/automation/requests/cancel?requestId=$request", sent),
            )
        }

        /** To [token] the run is what an id is that nobody has used, word for word. */
        suspend fun Api.unknownTo(
            token: String,
            run: UUID,
            request: String,
        ) = ways(run, request, token).zip(ways(UUID.randomUUID(), "nobody-s", token)).forEach { (answer, nobody) ->
            answer.refused(HttpStatusCode.NotFound, "request_unknown")
            nobody.status shouldBe answer.status
            answer.bodyAsText() shouldBe nobody.bodyAsText()
        }

        val asked =
            listOf<Pair<String, (String) -> String>>(
                call("release_order_block") to { id -> ask(id = id) },
                RAW to { id -> raw("requestId" to JsonPrimitive(id)) },
            )
        val async = arrayOf("Prefer" to "respond-async")

        for ((path, body) in asked) {
            "the run of a call at $path is read and cancelled by its caller alone while it is under way" {
                api(start = false) {
                    val maya = runs.signedIn("maya", GUARDED, RAW_WRITE)
                    val ben = runs.signedIn("ben", GUARDED, RAW_WRITE)
                    val client = runs.token(GUARDED, RAW_WRITE)
                    val elsewhere = runs.signedIn("maya", GUARDED, RAW_WRITE, at = "nobody")
                    // A client's own token is a caller as a person's is.
                    for ((id, owner, others) in listOf(
                        Triple("of-maya", maya, listOf(ben, client, elsewhere)),
                        Triple("of-the-client", client, listOf(maya, ben, elsewhere)),
                    )) {
                        withClue(id) {
                            val run =
                                post(path, body(id), owner, *async).answered(HttpStatusCode.Accepted).run()
                            others.forEach { unknownTo(it, run, id) }
                            of(run, "cancel_requested_at") { it.getString(1) } shouldBe null
                            replica.rig.protocol(run, "cancel") shouldBe emptyList()
                            for (answer in ways(run, id, owner)) answer.answered().run() shouldBe run
                            of(run, "cancel_requested_at IS NOT NULL") { it.getBoolean(1) } shouldBe true
                        }
                    }
                }
            }

            "the result of a call at $path is its caller's alone, and an operator reads the protocol" {
                runs.query.answers(row(0))
                api {
                    val run = post(path, body("a"), runs.signedIn("maya", GUARDED, RAW_WRITE)).answered().run()
                    val operator = runs.token(roles = listOf(OPS))
                    unknownTo(runs.signedIn("ben", GUARDED, RAW_WRITE), run, "a")
                    unknownTo(operator, run, "a")
                    replica.rig.protocol(run, "addendum") shouldBe emptyList()
                    http.client.get("/automation/runs/$run/protocol") { bearerAuth(operator) }.answered()
                    for (answer in ways(run, "a", runs.signedIn("maya"))) {
                        answer.answered().text("status") shouldBe "done"
                    }
                }
            }
        }

        "a header with a user is not looked at for the run of a call, and tells nobody else that there is one" {
            api(start = false) {
                val maya = runs.signedIn("maya", GUARDED, RAW_WRITE)
                val run =
                    post(call("release_order_block"), ask(id = "a"), maya, *async)
                        .answered(HttpStatusCode.Accepted)
                        .run()
                for (user in listOf("no token", "")) {
                    for (answer in ways(run, "a", maya, user)) answer.answered().run() shouldBe run
                }
                val ben = runs.signedIn("ben", GUARDED, RAW_WRITE)
                (ways(run, "a", ben, "no token") + ways(UUID.randomUUID(), "nobody-s", ben, "no token"))
                    .map { it.status.value to it.bodyAsText() }
                    .toSet()
                    .single()
                    .first shouldBe 401
            }
        }

        "a workflow's run is read and cancelled by every caller of its client" {
            api(start = false) {
                val body = """{"workflow": "write_note", "requestId": "a", "key": {"block": 7}}"""
                val run = post("/automation/requests", body).answered(HttpStatusCode.Accepted).run()
                for (answer in ways(run, "a", runs.signedIn("maya"))) answer.answered().run() shouldBe run
                of(run, "cancel_by") { it.getString(1) } shouldBe "maya"
            }
        }

        "a client that no world declares calls no operation; the raw route names its world and asks for none" {
            runs.query.answers(row(0))
            api {
                val token = runs.token(GUARDED, RAW_WRITE, name = "nobody")
                post(call("release_order_block"), ask(), token).refused(HttpStatusCode.Forbidden, "client_unknown")
                count() shouldBe 0
                post(RAW, raw(), token).answered()
            }
        }

        "a value for the argument that takes the key is refused on both routes" {
            api {
                val args = """{"block_id": 7, "action_id": "mine"}"""
                post(call("release_order_block"), ask(args)).refused(HttpStatusCode.UnprocessableEntity, "args_invalid")
                post(RAW, raw("args" to json(args), "idempotency" to JsonPrimitive("action_id")))
                    .refused(HttpStatusCode.UnprocessableEntity, "args_invalid")
                count() shouldBe 0
            }
        }

        "an operator reads the protocol of both kinds, and its caller does not" {
            runs.query.answers(row(0))
            api {
                for ((path, body) in listOf(
                    call("release_order_block") to ask(id = "a"),
                    RAW to raw("requestId" to JsonPrimitive("b")),
                )) {
                    val run = post(path, body).answered().run()
                    val read = "/automation/runs/$run/protocol"
                    http.client.get(read) { bearerAuth(runs.token()) }.status shouldBe HttpStatusCode.Forbidden
                    val document = http.client.get(read) { bearerAuth(runs.token(roles = listOf(OPS))) }.answered()
                    document
                        .getValue("sections")
                        .jsonObject
                        .filterValues { it.jsonArray.isNotEmpty() }
                        .keys shouldBe setOf("request", "admission", "step", "result")
                }
            }
        }

        "a call that is under way is not ended by the sweep of abandoned runs" {
            runs.query.answers(row(0))
            api(start = false) {
                val async = arrayOf("Prefer" to "respond-async")
                val under =
                    listOf(
                        post(call("release_order_block"), ask(id = "a"), headers = async),
                        post(RAW, raw("requestId" to JsonPrimitive("b")), headers = async),
                    ).map { it.answered(HttpStatusCode.Accepted).run() }
                for (run in under) {
                    replica.rig.execute(
                        "UPDATE automation.runs SET started_at = started_at - interval '1 day' WHERE id = ?",
                        run,
                    )
                }
                Ledger(Duration.ofMinutes(30)).abandonExpiredRuns() shouldBe emptyList()
                replica.rig.engine.start()
                for (run in under) replica.sealed(run).text("status") shouldBe "done"
            }
        }

        "the sweep of waiting runs passes over both kinds, and ends another" {
            api(start = false) {
                val async = arrayOf("Prefer" to "respond-async")
                val direct =
                    listOf(
                        post(call("release_order_block"), ask(id = "a"), headers = async),
                        post(RAW, raw("requestId" to JsonPrimitive("b")), headers = async),
                    ).map { it.answered(HttpStatusCode.Accepted).run() }
                val other = UUID.randomUUID()
                replica.rig.execute(
                    "INSERT INTO automation.runs (id, recipe, kind, status) VALUES (?, 'w', 'recipe', 'running')",
                    other,
                )
                replica.rig.execute("UPDATE automation.runs SET status = 'waiting'")
                Ledger(Duration.ofMinutes(30)).failWaitingRuns() shouldBe listOf(other)
                for (run in direct) of(run, "status") { it.getString(1) } shouldBe "waiting"
            }
        }

        "a workflow run that is pinned to no bundle is performed no more than before" {
            api(start = false) {
                val body = """{"workflow": "write_note", "requestId": "a", "key": {"block": 7}}"""
                val run = post("/automation/requests", body).answered(HttpStatusCode.Accepted).run()
                replica.rig.execute("UPDATE automation.runs SET bundle_id = NULL WHERE id = ?", run)
                replica.rig.engine.start()
                await("the step was refused") {
                    replica.rig
                        .rows("SELECT exception_msg_ FROM engine.act_ru_job WHERE exception_msg_ IS NOT NULL") {
                            it.getString(1)
                        }.firstOrNull()
                } shouldContain "pinned to no bundle"
                runs.query.asked shouldBe emptyList()
            }
        }

        "what cannot be called is refused, and makes no run" {
            api {
                post(call("no_such"), ask()).refused(HttpStatusCode.NotFound, "operation_unknown")
                for (other in listOf("read_order_block", "type_order_remark")) {
                    withClue(other) {
                        post(call(other), ask()).refused(HttpStatusCode.NotImplemented, "workflow_not_supported")
                    }
                }
                for (args in listOf(
                    "{}",
                    """{"block_id": "x"}""",
                    """{"block_id": 1.5}""",
                    """{"block_id": 7, "more": 1}""",
                )) {
                    withClue(args) {
                        post(call("note_block"), ask(args)).refused(HttpStatusCode.UnprocessableEntity, "args_invalid")
                    }
                }
                count() shouldBe 0
                runs.query.asked shouldBe emptyList()
            }
        }
    })

private const val GUARDED = "guarded-write"
private const val RAW_WRITE = "raw-write"
private const val OPS = "ops"
private const val RAW = "/automation/raw/procedure"

/** Stands for what the installation has set up, and no caller may read. */
private const val HOST = "db1.internal"

private const val INVOICE =
    """{"invoice": 11, "amount": 1200.10, "paid_on": "2026-12-24", "paid_at": "2026-12-24T09:30:00+01:00",
        "rate": 0.1, "partial": false}"""

private fun call(operation: String) = "/automation/operations/$operation/call"

private val RAW_BODY =
    Json
        .parseToJsonElement(
            """{"world": "hero", "connection": "hartland_erp", "procedure": "erp.release_order_block",
                "args": {"block_id": 7}, "code": "result_code",
                "returns": {"0": "done", "1": {"refused": "released already"}}, "requestId": "r-1"}""",
        ).jsonObject
