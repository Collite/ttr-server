// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.installRequestErrors
import org.tatrman.automation.api.requestRoutes
import org.tatrman.automation.delivery.Sealing
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.journal.Journal
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import java.util.UUID
import java.util.concurrent.CountDownLatch

/** The cancel and the reads by the caller's own id, over HTTP on the real engine; the steps are stand-ins. */
class CancelSpec :
    StringSpec({
        val realm = TestRealm()
        val client = realm.service("demo-client")
        val other = realm.service("other-client")
        afterSpec { realm.close() }

        /** The request API of one replica. */
        suspend fun api(
            rig: WorkflowRig,
            block: suspend ApplicationTestBuilder.() -> Unit,
        ) = testApplication {
            application {
                install(ContentNegotiation) { json() }
                install(Authentication) {
                    AutomationBearerProvider.register(
                        this,
                        CallerVerifier(JwksBearerVerifier(HttpJwksKeySource(realm.jwksUrl), issuer = TestRealm.ISSUER)),
                    )
                }
                install(StatusPages) {
                    installAutomationErrors()
                    installRequestErrors()
                }
                routing { authenticate(AUTOMATION_AUTH) { requestRoutes(rig.runs, rig.pause::holds) } }
            }
            block()
        }

        suspend fun ApplicationTestBuilder.get(
            path: String,
            token: String = client,
        ): HttpResponse = this.client.get("/automation/requests$path") { bearerAuth(token) }

        suspend fun ApplicationTestBuilder.post(
            path: String,
            token: String = client,
            body: String = "",
        ): HttpResponse =
            this.client.post("/automation/requests$path") {
                bearerAuth(token)
                setBody(body)
            }

        suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

        suspend fun HttpResponse.error() = json().getValue("error").jsonObject.text("code")

        fun cancelled(run: UUID) =
            Json.parseToJsonElement("""{"runId": "$run", "status": "running", "cancelled": true}""")

        fun marks(rig: WorkflowRig) =
            rig.rows("SELECT cancel_requested_at::text, cancel_by FROM automation.runs") {
                it.getString(1) to it.getString(2)
            }

        /** What the engine keeps of its instances and jobs, with the revision each change of its own raises. */
        fun engine(rig: WorkflowRig) =
            listOf("act_ru_execution", "act_ru_job", "act_ru_variable", "act_ru_event_subscr").flatMap { table ->
                rig.rows("SELECT '$table ' || id_ || ' ' || rev_ FROM engine.$table ORDER BY id_") { it.getString(1) }
            }

        fun JsonObject.failure() = getValue("failure").jsonObject.let { listOf(it["step"], it["kind"]) }

        fun cancelledAt(step: String?) = listOf(step?.let(::JsonPrimitive) ?: JsonNull, JsonPrimitive("cancelled"))

        val confirmed =
            Json.parseToJsonElement(
                """[{"step": "release", "operation": "demo.orders.release", "effect": "done_confirmed"}]""",
            )

        /** A write that is under way from [entered] until [gate] opens. */
        class Slow {
            val entered = CountDownLatch(1)
            val gate = CountDownLatch(1)
            val step =
                write {
                    entered.countDown()
                    gate.await()
                    StepAnswer.Done()
                }

            /** Whatever comes of [block], the write ends: the engine waits for it when it closes. */
            suspend fun during(block: suspend () -> Unit) =
                try {
                    block()
                } finally {
                    gate.countDown()
                }
        }

        /** A run whose engine does not run yet. */
        suspend fun waitingRun(block: suspend (WorkflowRig, UUID) -> Unit) =
            WorkflowRig.rig(StandIns(linkedMapOf("release" to write(), "tail" to read())), start = false) { rig ->
                rig.workflows.all().forEach(rig.engine::deploy)
                block(rig, rig.request("r"))
            }

        "a cancel while a write is under way: its effect is what it answered, and no later step is entered" {
            for (byRequest in listOf(false, true)) {
                val slow = Slow()
                WorkflowRig.rig(StandIns(linkedMapOf("release" to slow.step, "again" to write()))) { rig ->
                    slow.during {
                        api(rig) {
                            val run = rig.request("r")
                            slow.entered.await()
                            val before = engine(rig)
                            val answer = post(if (byRequest) "/cancel?requestId=r" else "/$run/cancel")
                            withClue("the engine is not called") { engine(rig) shouldBe before }
                            answer.status shouldBe HttpStatusCode.OK
                            answer.json() shouldBe cancelled(run)
                            slow.gate.countDown()
                            val result = rig.sealed(run)
                            result.text("status") shouldBe "failed"
                            result.failure() shouldBe cancelledAt("again")
                            result["effects"] shouldBe confirmed
                            rig.journal(run) shouldContainExactly
                                listOf("release finished ok done_confirmed 1", "again held failed - 1")
                            rig.protocol(run, "cancel").map { it.text("principal") } shouldBe
                                listOf(WorkflowRig.CALLER.principal)
                        }
                    }
                }
            }
        }

        "a cancel before a step is entered: the step does not start" {
            waitingRun { rig, run ->
                api(rig) {
                    post("/$run/cancel").json() shouldBe cancelled(run)
                    rig.engine.start()
                    val result = rig.sealed(run)
                    result.failure() shouldBe cancelledAt("release")
                    result["effects"].toString() shouldBe "[]"
                }
            }
        }

        "what a step failed with, a text from outside in it, is in nothing that the client of a cancelled run reads" {
            val step = write()
            val words = listOf("db1.internal", "UNAVAILABLE", "step-broken")
            for (late in listOf(false, true)) {
                for (thrown in listOf(false, true)) {
                    waitingRun { rig, run ->
                        val journal = Journal(rig.db, "replica-0", rig.pause)
                        journal.enter(run, "release", step, "i")
                        if (thrown) {
                            journal.broke(run, "release", IllegalStateException("db1.internal is away"), lost = 1)
                        } else {
                            val away = StepAnswer.Failed("db1.internal is away", FailureCode.of("UNAVAILABLE"))
                            journal.finish(run, "release", step, 1, away)
                        }
                        api(rig) {
                            val read = mutableListOf(post("/$run/cancel").bodyAsText())
                            if (late) {
                                rig.expire(run)
                                Sealing(rig.db).seal(run, "deadline", null)
                            } else {
                                Sealing(rig.db).seal(run, "step", "release")
                            }
                            for (path in listOf("/$run", "?requestId=r")) read += get(path).bodyAsText()
                            for (path in listOf("/$run/cancel", "/cancel?requestId=r")) read += post(path).bodyAsText()
                            withClue("late: $late, thrown: $thrown") {
                                val failure = rig.result(run)!!.getValue("failure").jsonObject
                                failure.text("kind") shouldBe "cancelled"
                                failure.text("message") shouldBe "the run was cancelled"
                                read.filter { body -> words.any { it in body } } shouldBe emptyList()
                                // The operator still finds it.
                                rig.rows("SELECT error FROM automation.effects") { it.getString(1) } shouldBe
                                    listOf("db1.internal is away")
                            }
                        }
                    }
                }
            }
        }

        "a cancel when no step is left: the run does not end done" {
            val slow = Slow()
            WorkflowRig.rig(StandIns(mapOf("release" to slow.step))) { rig ->
                slow.during {
                    api(rig) {
                        val run = rig.request("r")
                        slow.entered.await()
                        post("/$run/cancel").json() shouldBe cancelled(run)
                        slow.gate.countDown()
                        val result = rig.sealed(run)
                        result.text("status") shouldBe "failed"
                        result.failure() shouldBe cancelledAt(null)
                        result["effects"] shouldBe confirmed
                    }
                }
            }
        }

        "a cancel taken by one replica ends the run that another carries" {
            val slow = Slow()
            val steps = StandIns(linkedMapOf("release" to slow.step, "again" to write()))
            WorkflowRig.replicas(steps, start = false) { a, b ->
                slow.during {
                    a.engine.start()
                    val run = a.request("r")
                    slow.entered.await()
                    api(b) { post("/$run/cancel").json() shouldBe cancelled(run) }
                    slow.gate.countDown()
                    a.sealed(run).failure() shouldBe cancelledAt("again")
                }
            }
        }

        "the same again answers the same and writes nothing" {
            waitingRun { rig, run ->
                api(rig) {
                    post("/$run/cancel").json() shouldBe cancelled(run)
                    val marked = marks(rig)
                    marked.single().first shouldNotBe null
                    marked.single().second shouldBe WorkflowRig.CALLER.principal
                    for (path in listOf("/$run/cancel", "/cancel?requestId=r")) {
                        val again = post(path)
                        again.status shouldBe HttpStatusCode.OK
                        again.json() shouldBe cancelled(run)
                    }
                    marks(rig) shouldBe marked
                    rig.protocol(run, "cancel").size shouldBe 1
                }
            }
        }

        "a run that has ended answers with its result, and each cancel of it is noted beside the result" {
            WorkflowRig.rig(StandIns(mapOf("release" to write()))) { rig ->
                api(rig) {
                    val run = rig.request("r")
                    val result = rig.sealed(run)
                    for (path in listOf("/$run/cancel", "/cancel?requestId=r")) {
                        val answer = post(path)
                        answer.status shouldBe HttpStatusCode.OK
                        answer.json() shouldBe result
                    }
                    marks(rig) shouldBe listOf(null to null)
                    rig.result(run) shouldBe result
                    rig.protocol(run, "cancel") shouldBe emptyList()
                    rig.protocol(run, "addendum") shouldBe
                        List(2) {
                            JsonObject(
                                mapOf(
                                    "what" to JsonPrimitive("cancel"),
                                    "principal" to JsonPrimitive(WorkflowRig.CALLER.principal),
                                ),
                            )
                        }
                }
            }
        }

        "a run this client has not made is unknown: nothing is recorded, and a later request with that id runs" {
            waitingRun { rig, run ->
                api(rig) {
                    val sections = "SELECT count(*) FROM automation.run_protocol"
                    val before = rig.rows(sections) { it.getInt(1) }
                    for ((path, token) in listOf(
                        "/$run" to other,
                        "?requestId=r" to other,
                        "/${UUID.randomUUID()}" to client,
                        "?requestId=later" to client,
                        "?requestId=%00" to client,
                    )) {
                        val cancel = if ('?' in path) "/cancel$path" else "$path/cancel"
                        for (answer in listOf(post(cancel, token), get(path, token))) {
                            withClue(path) {
                                answer.status shouldBe HttpStatusCode.NotFound
                                answer.error() shouldBe "request_unknown"
                            }
                        }
                    }
                    marks(rig) shouldBe listOf(null to null)
                    rig.rows(sections) { it.getInt(1) } shouldBe before
                    rig.rows("SELECT count(*) FROM automation.admission_refusals") { it.getInt(1) } shouldBe listOf(0)
                    rig.engine.start()
                    rig.sealed(rig.request("later")).text("status") shouldBe "done"
                }
            }
        }

        "a run id names its run only as it was given out, not shortened" {
            waitingRun { rig, _ ->
                // Only an id with a group that begins with a zero has a shorter form that reads as the same id: one in six.
                val (run, short) =
                    (1..100)
                        .asSequence()
                        .map { rig.request("short-$it").toString() }
                        .map { id -> id to id.split('-').joinToString("-") { it.trimStart('0').ifEmpty { "0" } } }
                        .firstOrNull { (id, short) -> short != id }
                        ?: error("none of 100 run ids has a shorter form")
                UUID.fromString(short).toString() shouldBe run
                api(rig) {
                    get("/$run").status shouldBe HttpStatusCode.OK
                    for (answer in listOf(get("/$short"), post("/$short/cancel"))) {
                        answer.status shouldBe HttpStatusCode.NotFound
                        answer.error() shouldBe "request_unknown"
                    }
                    rig.rows("SELECT count(cancel_requested_at) FROM automation.runs") { it.getInt(1) } shouldBe
                        listOf(0)
                }
            }
        }

        "both reads say of a cancelled run what its cancel answered, then its result" {
            waitingRun { rig, run ->
                api(rig) {
                    val paths = listOf("/$run", "?requestId=r")
                    val running = Json.parseToJsonElement("""{"runId": "$run", "status": "running"}""")
                    for (path in paths) get(path).json() shouldBe running
                    post("/$run/cancel")
                    for (path in paths) {
                        val read = get(path)
                        read.status shouldBe HttpStatusCode.OK
                        read.json() shouldBe cancelled(run)
                    }
                    // The request itself, sent again, is answered as it was at first.
                    val again = post("", body = """{"workflow": "$WORKFLOW", "key": {"order": 1}, "requestId": "r"}""")
                    again.status shouldBe HttpStatusCode.Accepted
                    again.json() shouldBe running
                    rig.engine.start()
                    val result = rig.sealed(run)
                    for (path in paths) get(path).json() shouldBe result
                }
            }
        }

        "a query that does not name one request id is a bad request, and a run is not looked for" {
            waitingRun { rig, _ ->
                api(rig) {
                    for (query in listOf("", "?requestId=", "?requestId=%20", "?requestId=r&requestId=s", "?id=r")) {
                        for (answer in listOf(get(query), post("/cancel$query"))) {
                            withClue(query) {
                                answer.status shouldBe HttpStatusCode.BadRequest
                                answer.error() shouldBe "bad-request"
                            }
                        }
                    }
                    this.client.get("/automation/requests?requestId=r").status shouldBe HttpStatusCode.Unauthorized
                    this.client.post("/automation/requests/cancel?requestId=r").status shouldBe
                        HttpStatusCode.Unauthorized
                    marks(rig) shouldBe listOf(null to null)
                }
            }
        }

        "the pause refuses new requests, and neither the cancel nor the reads" {
            waitingRun { rig, run ->
                rig.pause.set(true, null, "maya")
                api(rig) {
                    post("").status shouldBe HttpStatusCode.ServiceUnavailable
                    get("/$run").status shouldBe HttpStatusCode.OK
                    get("?requestId=r").status shouldBe HttpStatusCode.OK
                    post("/$run/cancel").json() shouldBe cancelled(run)
                    post("/cancel?requestId=r").json() shouldBe cancelled(run)
                }
            }
        }

        "the protocol says of a cancel that waited the time of its mark, which is not before the wait ended" {
            waitingRun { rig, run ->
                lateinit var released: String
                rig.waiting(run, { holder ->
                    released = holder.query("SELECT clock_timestamp()::text") { it.getString(1) }.single()
                }) { rig.cancel(run) }
                rig.rows(
                    "SELECT p.at = r.cancel_requested_at, p.at >= ?::timestamptz FROM automation.run_protocol p " +
                        "JOIN automation.runs r ON r.id = p.run WHERE p.section = 'cancel'",
                    released,
                ) { it.getBoolean(1) to it.getBoolean(2) } shouldBe listOf(true to true)
            }
        }

        "a cancel that waited for the run answers by what the run is after the wait" {
            waitingRun { rig, run ->
                val ended =
                    rig.waiting(run, { holder ->
                        holder.exec(
                            "UPDATE automation.runs SET status = 'closed', sealed_at = clock_timestamp(), " +
                                "result = '{\"status\": \"done\"}'",
                        )
                    }) { rig.cancel(run) }
                ended.body shouldBe Json.parseToJsonElement("""{"status": "done"}""")
                marks(rig) shouldBe listOf(null to null)
                rig.protocol(run, "cancel") shouldBe emptyList()
                withClue("noted once, and not before the run had ended") {
                    rig.rows(
                        "SELECT p.at >= r.sealed_at FROM automation.run_protocol p " +
                            "JOIN automation.runs r ON r.id = p.run WHERE p.section = 'addendum'",
                    ) { it.getBoolean(1) } shouldBe listOf(true)
                }
            }
            waitingRun { rig, run ->
                val second =
                    rig.waiting(run, { holder ->
                        holder.exec(
                            "UPDATE automation.runs SET cancel_requested_at = clock_timestamp(), cancel_by = 'first'",
                        )
                    }) { rig.cancel(run) }
                second.body shouldBe cancelled(run)
                marks(rig).single().second shouldBe "first"
                rig.protocol(run, "cancel") shouldBe emptyList()
            }
        }
    })
