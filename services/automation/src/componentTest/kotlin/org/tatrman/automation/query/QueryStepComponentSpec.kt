// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.query

import com.google.protobuf.ByteString
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.spyk
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.extension.kotlin.asContextElement
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.MutableClock
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.api.installAutomationErrors
import org.tatrman.automation.api.queryRoutes
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.BundleKind
import org.tatrman.automation.bundle.RecipeLoader
import org.tatrman.automation.bundle.Checkout
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.identity.AUTOMATION_AUTH
import org.tatrman.automation.identity.AuthorMap
import org.tatrman.automation.identity.AutomationBearerProvider
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.CallerVerifier
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.ledger.Claim
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.ledger.OldRuns
import org.tatrman.automation.ledger.RunStatus
import org.tatrman.automation.ledger.Runs
import org.tatrman.automation.ledger.TerminalRun
import org.tatrman.automation.ledger.runStatus
import org.tatrman.automation.ledger.storedRun
import org.tatrman.automation.obs.AdHocObservations
import org.tatrman.automation.obs.AdHocTelemetry
import org.tatrman.automation.protocol.ProtocolRetention
import org.tatrman.automation.runner.ArrowTables
import org.tatrman.automation.runner.QueryDoor
import org.tatrman.automation.runner.QueryRun
import org.tatrman.automation.runner.Table
import org.tatrman.mcp.identity.HttpJwksKeySource
import org.tatrman.mcp.identity.JwksBearerVerifier
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.RunRequest
import org.tatrman.ttr.metadata.model.QueryParameterDef
import org.tatrman.worker.v1.ResultBatch
import java.math.BigDecimal
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** S3.1 T1: `POST /automation/query` + `variables`, the queries and runs lists, the templates route — real ledger. */
class QueryStepComponentSpec :
    StringSpec({
        LedgerTestDb.ready()
        val attempts = AdHocObservations()
        beforeEach {
            LedgerTestDb.reset()
            attempts.reset()
        }
        afterSpec { attempts.close() }

        val loaded =
            RecipeLoader(AuthorMap(emptyMap())).load(
                Checkout(
                    Path.of("src/test/resources/bundles/hartland"),
                    "master",
                    "0123456789abcdef",
                    "po",
                    "po@example.org",
                ),
                BundleKind.SERVED,
            )
        val revenue =
            loaded.model.queries.values
                .single { it.qname.name == "revenue_per_customer" }
        // A parameterised `def query` beside the fixture's own (the fixture world declares none with params).
        val ordersOf =
            revenue.copy(
                internalId = "orders_of_customer",
                qname = revenue.qname.copy(name = "orders_of_customer"),
                sourceText =
                    "SELECT order.order_number, order.amount FROM order " +
                        "WHERE order.customer = {customer} AND order.amount > {min}",
                parameters =
                    listOf(
                        QueryParameterDef("customer", "text"),
                        QueryParameterDef("min", "decimal", defaultValue = "0"),
                    ),
            )
        val bundle: Bundle =
            loaded.copy(model = loaded.model.copy(queries = loaded.model.queries + (ordersOf.qname to ordersOf)))
        val caller = Caller("sub-maya", "maya", setOf("hartland-sales-managers"), TokenKind.PERSON, "maya-bearer")

        class Fixture(
            var answer: (RunRequest) -> Table = {
                Table(
                    listOf(ManifestColumn("order_number", "int"), ManifestColumn("amount", "decimal")),
                    listOf(listOf(4711L, BigDecimal("10.50")), listOf(4712L, BigDecimal("2.25"))),
                )
            },
            var refuse: (RunRequest) -> ResponseMessage? = { null },
            var golemAnswer: GolemAnswer = GolemAnswer(QueryVerdict.ANSWERED),
            val served: Bundle = bundle,
            telemetry: AdHocTelemetry? = attempts.telemetry,
            private val beforeAsk: suspend (String) -> Unit = {},
            clock: Clock = Clock.systemUTC(),
            ledgerClock: Clock = clock,
            ledgerFor: (Ledger) -> Ledger = { it },
        ) {
            /** review-273 F7: the sweep abandons the run while the Golem is still answering. */
            var abandonDuringAsk = false
            val requests: MutableList<RunRequest> = Collections.synchronizedList(mutableListOf())
            val asked: MutableList<List<String>> = Collections.synchronizedList(mutableListOf())
            var beforeGolem: suspend () -> Unit = {}
            val endings = Collections.synchronizedList(mutableListOf<TerminalRun>())
            val compiled: MutableList<RunRequest> = Collections.synchronizedList(mutableListOf())
            val askBudgets: MutableList<Duration> = Collections.synchronizedList(mutableListOf())
            val ledger = ledgerFor(Ledger(Duration.ofMinutes(30), ledgerClock, terminalRun = { endings += it }))
            private val query =
                object : QueryRun {
                    override suspend fun compile(request: RunRequest): CompileResponse =
                        CompileResponse
                            .newBuilder()
                            .apply {
                                compiled += request
                                refuse(request)?.let { addMessages(it) }
                            }.build()

                    override fun run(request: RunRequest): Flow<ResultBatch> =
                        flow {
                            requests += request
                            val table = answer(request)
                            emit(
                                ResultBatch
                                    .newBuilder()
                                    .setBatchRowCount(table.rows.size.toLong())
                                    .setArrowIpc(ByteString.copyFrom(ArrowTables.encode(table)))
                                    .build(),
                            )
                        }
                }
            val golem =
                Golem { bearer, agent, question, originRef, budget ->
                    asked += listOf(bearer, agent, question, originRef)
                    askBudgets += budget
                    beforeGolem()
                    beforeAsk(question)
                    if (abandonDuringAsk) {
                        OldRuns.move(
                            UUID.fromString(originRef),
                            RunStatus.ABANDONED,
                            ledgerClock.instant(),
                        )
                    }
                    golemAnswer
                }
            val step =
                QueryStep(
                    { served },
                    QueryDoor(
                        query,
                        mapOf(
                            "demo/erp_db" to "us-erp",
                            "demo/automation_db" to "us-automation",
                        ),
                        ServiceTokens(emptyMap(), {
                            error("unused")
                        }),
                    ),
                    golem,
                    ledger,
                    ServiceTokens(emptyMap(), { error("unused") }),
                    setOf("demo/erp_db", "demo/automation_db"),
                    QueryLimits(defaultLimit = 1000, maxLimit = 10_000, maxTableRows = 500),
                    clock = clock,
                    attempts = telemetry,
                )

            suspend fun run(json: String) = step.run(Json.decodeFromString(QueryRequest.serializer(), json), caller)
        }

        fun ApplicationTestBuilder.mount(
            f: Fixture,
            realm: TestRealm,
        ) {
            application {
                install(ContentNegotiation) { json() }
                install(StatusPages) { installAutomationErrors() }
                val verifier =
                    CallerVerifier(
                        JwksBearerVerifier(
                            HttpJwksKeySource(realm.jwksUrl),
                            TestRealm.ISSUER,
                            TestRealm.AUDIENCE,
                        ),
                    )
                install(Authentication) { AutomationBearerProvider.register(this, verifier) }
                routing { authenticate(AUTOMATION_AUTH) { queryRoutes(f.step, { bundle }, f.ledger) { false } } }
            }
        }

        fun code(block: suspend () -> Unit) =
            shouldThrow<AutomationException> {
                kotlinx.coroutines.runBlocking { block() }
            }.code

        "a named def query with params answers one frame and its variables beside it, with §1's types" {
            val f = Fixture()
            val out =
                f.run(
                    """{"query":"orders_of_customer","parameters":{"customer":"C-1"},
                       "variables":{"n":"row_count","any":"exists","total":{"kind":"aggregate","column":"amount","agg":"sum"},
                                    "all":"table","v":"verdict"}}""",
                )
            out.status shouldBe 200
            val r = out.response
            r.rowCount shouldBe 2
            r.truncated shouldBe false
            r.verdict shouldBe "answered"
            r.rows.first().toString() shouldBe """{"order_number":4711,"amount":10.5}"""
            r.variables.toString() shouldBe
                """{"n":2,"any":true,"total":12.75,"all":[{"order_number":4711,"amount":10.5},""" +
                """{"order_number":4712,"amount":2.25}],"v":"answered"}"""
            // The def query's body went verbatim, its params bound by name (the declared default fills `min`).
            val sent = f.requests.single()
            sent.source shouldBe ordersOf.sourceText
            sent.world shouldBe "us-erp"
            sent.context.parametersList.associate { it.name to it.type } shouldBe
                mapOf("customer" to "text", "min" to "float")
            // The run is a closed `query` run with a sealed one-shot protocol record.
            val run = UUID.fromString(r.run.id)
            runStatus(run) shouldBe RunStatus.CLOSED
            attempts.outcomes(run) shouldBe listOf("query/query/claimed/succeeded")
            val islands =
                f.ledger
                    .readProtocol(run, caller.sub)
                    .sections
                    .getValue("islands")
                    .single()
                    .payload.jsonObject
            islands["statement"]!!.jsonPrimitive.content shouldBe ordersOf.sourceText
            islands["query"]!!.jsonPrimitive.content shouldBe ordersOf.qname.dotted()
            islands["rowCount"].toString() shouldBe "2"
            islands["variables"]!!.jsonObject["total"].toString() shouldBe "\"12.75\"" // exact decimal string
            f.ledger
                .readProtocol(run, caller.sub)
                .sections
                .getValue("automation")
                .last()
                .payload
                .toString() shouldBe """{"sealed":true}"""
        }

        "row over more than one row is 422 row-not-single; table over max_table_rows is 422 variable-too-large" {
            val f = Fixture()
            code {
                f.run("""{"query":"orders_of_customer","parameters":{"customer":"C-1"},"variables":{"first":"row"}}""")
            } shouldBe
                ErrorCode.ROW_NOT_SINGLE
            f.answer = { Table(listOf(ManifestColumn("x", "int")), (1..501).map { listOf(it.toLong()) }) }
            code {
                f.run(
                    """{"statement":"SELECT customer.sk AS x FROM customer","variables":{"all":"table"}}""",
                )
            } shouldBe
                ErrorCode.VARIABLE_TOO_LARGE
            // Both failures are failed query runs, their reason recorded; a failed run frees nothing else.
            f.ledger.listRuns(caller.sub, status = RunStatus.FAILED).map { it.error } shouldBe
                listOf("variable-too-large", "row-not-single")
            f.endings.map { it.status } shouldBe listOf(RunStatus.FAILED, RunStatus.FAILED)
        }

        "an inline statement goes through validate under the caller's own identity; a refusal is 400 statement" {
            val f =
                Fixture(refuse = { r ->
                    if ("line_id" in r.source) {
                        ResponseMessage
                            .newBuilder()
                            .setSeverity(Severity.ERROR)
                            .setCode("validation_failed")
                            .setHumanMessage("unknown attribute line_id at 1:8")
                            .build()
                    } else {
                        null
                    }
                })
            val e =
                shouldThrow<AutomationException> {
                    f.run("""{"statement":"SELECT line_id FROM obligation"}""")
                }
            e.code shouldBe ErrorCode.STATEMENT
            e.message shouldBe
                "validation_failed: the statement does not fit the model: a name in it is unknown there, or a type does not fit"
            f.requests.shouldBeEmpty() // refused at validate: nothing ran
            val out =
                f.run(
                    """{"statement":"SELECT o.order_number FROM order o WHERE o.customer = {c}","parameters":{"c":"C-1"},"limit":1}""",
                )
            out.response.truncated shouldBe true // two rows for limit 1
            out.response.rowCount shouldBe 1
            val sent = f.requests.single()
            sent.context.userId shouldBe "maya" // the caller, not a service identity (no deployment named)
            // The caller's roles → the caller's RLS.
            sent.context.authRolesList shouldBe listOf("hartland-sales-managers")
            sent.hasAllowedErReads() shouldBe false // ad-hoc reads are bounded by RLS only
            sent.rowWindow.limit shouldBe 2L // one past the limit tells a cut answer
            code { f.run("""{"statement":"SELECT 1","query":"orders_of_customer"}""") } shouldBe ErrorCode.STATEMENT
            code { f.run("""{"query":"nope"}""") } shouldBe ErrorCode.QUERY
            code { f.run("""{"query":"orders_of_customer"}""") } shouldBe ErrorCode.STATEMENT // customer is required
            code { f.run("""{"query":"orders_of_customer","parameters":{"customer":"C","x":1}}""") } shouldBe
                ErrorCode.STATEMENT
            code { f.run("""{"statement":"SELECT 1","asOf":"2026-11-02T05:00:00Z"}""") } shouldBe ErrorCode.AS_OF
            f.endings.map { it.status } shouldBe listOf(RunStatus.FAILED, RunStatus.CLOSED)
            attempts.outcomes() shouldBe listOf("query/statement/claimed/refused", "query/statement/claimed/succeeded")
            f.ledger.listRuns(caller.sub).size shouldBe 2
        }

        "a Golem question runs the headless turn as the caller; TABLE → frame, refusal/clarify → verdict, others null" {
            val f =
                Fixture(
                    golemAnswer =
                        GolemAnswer(
                            QueryVerdict.ANSWERED,
                            Table(listOf(ManifestColumn("revenue", "float")), listOf(listOf(120.5))),
                            turnId = "turn-1",
                        ),
                )
            val spec = """"variables":{"r":{"kind":"scalar","column":"revenue"},"v":"verdict"}"""
            val out =
                f.run(
                    """{"golem":{"agent":"sales","question":"revenue of {customer}?"},"parameters":{"customer":"C-1"},$spec}""",
                )
            out.response.variables.toString() shouldBe """{"r":120.5,"v":"answered"}"""
            out.status shouldBe 200
            attempts.outcomes(UUID.fromString(out.response.run.id)) shouldBe listOf("query/golem/claimed/succeeded")
            val (bearer, agent, question, originRef) = f.asked.single()
            bearer shouldBe "maya-bearer" // ✅AU-P3-2: the caller's bearer, no service identity
            agent shouldBe "sales"
            question shouldBe "revenue of C-1?"
            originRef shouldBe out.response.run.id
            f.requests.shouldBeEmpty()
            val turns =
                f.ledger
                    .readProtocol(UUID.fromString(out.response.run.id), caller.sub)
                    .sections
                    .getValue("turns")
                    .single()
                    .payload.jsonObject
            turns["turnId"]!!.jsonPrimitive.content shouldBe "turn-1"
            turns["origin"]!!.jsonPrimitive.content shouldBe "automation"
            for (verdict in listOf(QueryVerdict.REFUSED, QueryVerdict.CLARIFY)) {
                f.golemAnswer = GolemAnswer(verdict, code = "REFUSE")
                val other = f.run("""{"golem":{"agent":"sales","question":"why?"},$spec}""")
                other.status shouldBe 200
                attempts.outcomes(UUID.fromString(other.response.run.id)) shouldBe
                    listOf("query/golem/claimed/${verdict.wire}")
                other.response.verdict shouldBe verdict.wire
                other.response.variables.toString() shouldBe """{"r":null,"v":"${verdict.wire}"}"""
                other.response.rows.shouldBeEmpty()
            }
        }

        "a caller's idempotency key replays the closed run's answer without re-reading" {
            val clock = MutableClock(Instant.now())
            val f = Fixture(ledgerClock = clock)
            val body =
                """{"query":"orders_of_customer","parameters":{"customer":"C-1"},""" +
                    """"variables":{"n":"row_count"},"idempotencyKey":"engine:42"}"""
            val first = f.run(body)
            val run = UUID.fromString(first.response.run.id)
            val storedKey = requireNotNull(storedRun(run)[Runs.idempotencyKey])
            val ended = Instant.parse(f.ledger.readRunProgress(run, caller.sub).endedAt)
            clock.now = ended.plus(Duration.ofDays(400))
            val again = f.run(body)
            again.status shouldBe 200
            again.response.replayed shouldBe true
            again.response.run shouldBe first.response.run
            again.response.variables shouldBe first.response.variables
            again.response.rowCount shouldBe 2
            storedRun(run)[Runs.idempotencyKey] shouldBe storedKey
            f.requests.size shouldBe 1
            f.endings.single().let {
                it.kind shouldBe "query"
                it.recipe shouldBe ordersOf.qname.dotted()
                it.status shouldBe RunStatus.CLOSED
            }
            attempts.outcomes(UUID.fromString(first.response.run.id)) shouldBe listOf("query/query/claimed/succeeded")
        }

        "a key whose run's protocol was deleted has no answer any more, and the client takes a new one" {
            val clock = MutableClock(Instant.now())
            val f = Fixture(ledgerClock = clock)
            val body = { key: String ->
                """{"query":"orders_of_customer","parameters":{"customer":"C-1"},""" +
                    """"variables":{"n":"row_count"},"idempotencyKey":"$key"}"""
            }
            val first = f.run(body("daily")).response
            val run = UUID.fromString(first.run.id)
            val ended = Instant.parse(f.ledger.readRunProgress(run, caller.sub).endedAt)
            val retention = ProtocolRetention(LedgerTestDb.ready().getDataSource(), clock, 400)
            retention.begin()
            clock.now = ended.plus(Duration.ofDays(400))
            LedgerTestDb.ranUntil(clock.now)
            retention.pass() shouldBe 1

            shouldThrow<AutomationException> { f.run(body("daily")) }.code shouldBe ErrorCode.PROTOCOL_EXPIRED
            withClue("nothing was read for the old key") { f.requests.size shouldBe 1 }
            f.run(body("daily-2")).response.replayed shouldBe false
        }

        "a running query returns its handle and clarification counts only when the query closes" {
            val f = Fixture(golemAnswer = GolemAnswer(QueryVerdict.CLARIFY))
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            f.beforeGolem = {
                entered.complete(Unit)
                finish.await()
            }
            val body = """{"golem":{"agent":"sales","question":"q"},"idempotencyKey":"run-once"}"""
            coroutineScope {
                val first = async { f.run(body) }
                try {
                    kotlinx.coroutines.withTimeout(5_000) { entered.await() }
                    f.run(body).status shouldBe 202
                    f.endings.size shouldBe 0
                } finally {
                    finish.complete(Unit)
                }
                first.await().response.verdict shouldBe "clarify"
            }
            f.run(body).response.replayed shouldBe true
            f.asked.size shouldBe 1
            f.endings.single().status shouldBe RunStatus.CLOSED
        }

        "the mounted Query route returns one active handle and then replays without another attempt" {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val f =
                Fixture(beforeAsk = {
                    entered.complete(Unit)
                    release.await()
                })
            val body =
                """{"golem":{"agent":"sales","question":"q"},"idempotencyKey":"same","variables":{"v":"verdict"}}"""
            TestRealm().use { realm ->
                val token = realm.person("maya", listOf("hartland-sales-managers"))
                testApplication {
                    mount(f, realm)

                    suspend fun request() =
                        client.post("/automation/query") {
                            bearerAuth(token)
                            contentType(ContentType.Application.Json)
                            setBody(body)
                        }
                    coroutineScope {
                        val running = async { request() }
                        entered.await()
                        val id = f.asked.single().last()
                        try {
                            val active = request()
                            active.status shouldBe HttpStatusCode.Accepted
                            active.headers[HttpHeaders.Location] shouldBe "/automation/runs/$id"
                            active.headers[HttpHeaders.RetryAfter] shouldBe "5"
                            val handle = Json.decodeFromString<QueryResponse>(active.bodyAsText())
                            handle.verdict shouldBe "running"
                            handle.run.id shouldBe id
                            attempts.outcomes() shouldBe emptyList()
                            runStatus(UUID.fromString(id)) shouldBe RunStatus.OPEN
                        } finally {
                            release.complete(Unit)
                        }
                        val done = running.await()
                        done.status shouldBe HttpStatusCode.OK
                        val replay = request()
                        replay.status shouldBe HttpStatusCode.OK
                        val reply = Json.decodeFromString<QueryResponse>(replay.bodyAsText())
                        reply.replayed shouldBe true
                        val answer = Json.decodeFromString<QueryResponse>(done.bodyAsText())
                        reply.run shouldBe answer.run
                        reply.variables shouldBe answer.variables
                        attempts.outcomes(UUID.fromString(id)) shouldBe listOf("query/golem/claimed/succeeded")
                    }
                }
            }
            f.requests.shouldBeEmpty()
            f.asked.size shouldBe 1
        }

        "pre-claim input and route refusals leave both the ledger and the observers empty" {
            val f = Fixture()
            code { f.run("""{"statement":"SELECT 1","query":"orders_of_customer"}""") } shouldBe ErrorCode.STATEMENT
            code { f.run("""{"statement":"SELECT 1","storage":"unrouted"}""") } shouldBe ErrorCode.DOOR_REFUSED
            f.ledger.listRuns(caller.sub).shouldBeEmpty()
            f.requests.shouldBeEmpty()
            f.asked.shouldBeEmpty()
            attempts.outcomes() shouldBe emptyList()
        }

        "parallel Query attempts keep distinct parent contexts across IO and preserve cancellation" {
            val one = CompletableDeferred<SpanContext>()
            val two = CompletableDeferred<SpanContext>()
            val release = CompletableDeferred<Unit>()
            val original = CompletableDeferred<CancellationException>()
            val cancelled = CompletableDeferred<CancellationException>()
            val firstParent = attempts.tracer.spanBuilder("first-parent").startSpan()
            val secondParent = attempts.tracer.spanBuilder("second-parent").startSpan()
            val f =
                Fixture(beforeAsk = { question ->
                    val active = withContext(Dispatchers.IO) { Span.current().spanContext }
                    if (question == "first") {
                        one.complete(active)
                        try {
                            awaitCancellation()
                        } catch (failure: CancellationException) {
                            original.complete(failure)
                            throw failure
                        }
                    } else {
                        two.complete(active)
                        release.await()
                    }
                })
            val reason = CancellationException("local Query caller disconnected")
            try {
                coroutineScope {
                    val first =
                        async(firstParent.asContextElement()) {
                            try {
                                f.run("""{"golem":{"agent":"sales","question":"first"}}""")
                            } catch (failure: CancellationException) {
                                cancelled.complete(failure)
                                throw failure
                            }
                        }
                    val second =
                        async(secondParent.asContextElement()) {
                            f.run("""{"golem":{"agent":"sales","question":"second"}}""")
                        }
                    val firstSpan = one.await()
                    val secondSpan = two.await()
                    // Let both children finish before comparing so a failed assertion cannot strand either caller.
                    first.cancel(reason)
                    release.complete(Unit)
                    first.join()
                    val observed = cancelled.await()
                    observed.message shouldBe original.await().message
                    observed.message shouldBe reason.message
                    second.await().status shouldBe 200
                    firstSpan.traceId shouldBe firstParent.spanContext.traceId
                    secondSpan.traceId shouldBe secondParent.spanContext.traceId
                    attempts.spans.associate { it.spanId to it.parentSpanId } shouldBe
                        mapOf(
                            firstSpan.spanId to firstParent.spanContext.spanId,
                            secondSpan.spanId to secondParent.spanContext.spanId,
                        )
                }
            } finally {
                firstParent.end()
                secondParent.end()
            }
            val (firstId, secondId) =
                listOf("first", "second").map { question ->
                    UUID.fromString(f.asked.single { it[2] == question }.last())
                }
            attempts.outcomes(firstId) shouldBe listOf("query/golem/claimed/cancelled")
            attempts.outcomes(secondId) shouldBe listOf("query/golem/claimed/succeeded")
            runStatus(firstId) shouldBe RunStatus.FAILED
            runStatus(secondId) shouldBe RunStatus.CLOSED
            val document = f.ledger.readProtocol(firstId, caller.sub)
            val failed =
                document.sections
                    .getValue("islands")
                    .single()
                    .payload.jsonObject
            failed["error"]!!.jsonPrimitive.content shouldBe "cancelled"
            f.requests.shouldBeEmpty()
        }

        "cancelling a caller as it receives an active Query claim adds no attempt" {
            val executing = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val receiving = CompletableDeferred<Unit>()
            val returnClaim = CountDownLatch(1)
            val f =
                Fixture(
                    beforeAsk = {
                        executing.complete(Unit)
                        finish.await()
                    },
                    ledgerFor = { ledger ->
                        spyk(ledger).also { spy ->
                            every { spy.claimRun(any()) } answers {
                                callOriginal().also { claim ->
                                    if (claim is Claim.Running) {
                                        receiving.complete(Unit)
                                        check(
                                            returnClaim.await(10, TimeUnit.SECONDS),
                                        ) { "active claim barrier expired" }
                                    }
                                }
                            }
                        }
                    },
                )
            val body = """{"golem":{"agent":"sales","question":"q"},"idempotencyKey":"active-cancel"}"""
            coroutineScope {
                val owner = async { f.run(body) }
                try {
                    executing.await()
                    val waiter = async { f.run(body) }
                    try {
                        receiving.await()
                        waiter.cancel()
                        returnClaim.countDown()
                        waiter.join()
                        waiter.isCancelled shouldBe true
                        attempts.outcomes() shouldBe emptyList()
                        f.asked.size shouldBe 1
                    } finally {
                        returnClaim.countDown()
                    }
                } finally {
                    finish.complete(Unit)
                }
                owner.await().status shouldBe 200
            }
            attempts.outcomes() shouldBe listOf("query/golem/claimed/succeeded")
            f.ledger
                .listRuns(caller.sub)
                .single()
                .status shouldBe RunStatus.CLOSED
        }

        "a Query attempt whose caller is cancelled after its claim is observed once like the untraced run" {
            val evidence = mutableListOf<List<Any?>>()
            for (telemetry in listOf(null, attempts.telemetry)) {
                attempts.reset()
                var owner: Job? = null
                val f =
                    Fixture(telemetry = telemetry, ledgerFor = { ledger ->
                        spyk(ledger).also { spy ->
                            every { spy.claimRun(any()) } answers {
                                val claim = callOriginal()
                                if (claim !is Claim.Claimed) {
                                    claim
                                } else {
                                    // The first read after the claim resumes cancels the caller before the attempt.
                                    spyk(claim).also { claimed ->
                                        every { claimed.runId } answers {
                                            requireNotNull(owner).cancel()
                                            claim.runId
                                        }
                                    }
                                }
                            }
                        }
                    })
                var escaped: Throwable? = null
                coroutineScope {
                    val attempt =
                        async {
                            owner = currentCoroutineContext().job
                            try {
                                f.run("""{"query":"orders_of_customer","parameters":{"customer":"C-1"}}""")
                            } catch (failure: Throwable) {
                                escaped = failure
                                throw failure
                            }
                        }
                    attempt.join()
                    attempt.isCancelled shouldBe true
                }
                val run = f.ledger.listRuns(caller.sub).single()
                val islands =
                    f.ledger
                        .readProtocol(run.id, caller.sub)
                        .sections
                        .getValue("islands")
                        .map { it.payload.jsonObject - "ms" }
                attempts.outcomes(run.id) shouldBe
                    if (telemetry == null) emptyList() else listOf("query/query/claimed/cancelled")
                evidence +=
                    listOf(
                        escaped is CancellationException,
                        run.status,
                        islands,
                        f.requests.size,
                        f.endings.map { it.status },
                    )
                LedgerTestDb.reset()
            }
            evidence.distinct().size shouldBe 1
            evidence.first()[0] shouldBe true
        }

        "Query tracing preserves responses, exact protocol evidence, status and inputs to Door and Golem" {
            val clock = Clock.fixed(Instant.parse("2026-11-11T10:00:00Z"), ZoneOffset.UTC)
            val snapshots = mutableListOf<List<String>>()
            for (telemetry in listOf(null, attempts.telemetry)) {
                val f = Fixture(telemetry = telemetry, clock = clock)
                val named =
                    f.run(
                        """{"query":"orders_of_customer","parameters":{"customer":"C-1"},"variables":
                        {"total":{"kind":"aggregate","column":"amount","agg":"sum"}}}""",
                    )
                val agent = f.run("""{"golem":{"agent":"sales","question":"why?"},"variables":{"v":"verdict"}}""")
                val ids = listOf(named, agent).map { it.response.run.id }

                fun normalized(text: String): String =
                    ids.withIndex().fold(text) { current, (i, id) -> current.replace(id, "run-$i") }

                val evidence =
                    buildList {
                        for (response in listOf(named, agent)) {
                            val id = UUID.fromString(response.response.run.id)
                            add(response.status.toString())
                            add(normalized(Json.encodeToString(response.response)))
                            add(normalized(Json.encodeToString(f.ledger.readProtocol(id, caller.sub))))
                            val progress = f.ledger.listRuns(caller.sub).single { it.id == id }
                            add(normalized(progress.toString()))
                        }
                        add(normalized(f.requests.single().toString()))
                        add(normalized(f.compiled.single().toString()))
                        add(normalized(f.asked.single().toString()))
                        add(f.askBudgets.single().toString())
                    }
                snapshots += evidence
                val expected =
                    if (telemetry == null) {
                        emptyList()
                    } else {
                        listOf(
                            "query/query/claimed/succeeded",
                            "query/golem/claimed/succeeded",
                        )
                    }
                attempts.outcomes() shouldBe expected
            }
            snapshots[0] shouldBe snapshots[1]
        }

        "review-273 F6: one caller key under two deployments is two runs, never the other deployment's answer" {
            val names =
                bundle.deployments.keys
                    .filter {
                        bundle
                            .worldOf(
                                bundle.deployments.getValue(it),
                            )?.name == "demo"
                    }.take(2)
            names.size shouldBe 2
            val asCaller =
                bundle.copy(
                    deployments =
                        bundle.deployments +
                            names.associateWith {
                                bundle.deployments
                                    .getValue(
                                        it,
                                    ).copy(runAs = org.tatrman.ttr.metadata.model.RunAsRef.Caller)
                            },
                )
            val f = Fixture(served = asCaller)
            val body = { d: String -> """{"statement":"SELECT 1 AS x","deployment":"$d","idempotencyKey":"daily"}""" }
            val first = f.run(body(names[0]))
            val second = f.run(body(names[1]))
            second.response.replayed shouldBe false
            (second.response.run.id == first.response.run.id) shouldBe false
            f.run(body(names[0])).response.let {
                it.replayed shouldBe true
                it.run shouldBe first.response.run
            }
        }

        "review-273 F7: a query whose run the sweep abandoned meanwhile answers budget, not 500" {
            val f =
                Fixture(
                    golemAnswer =
                        GolemAnswer(
                            QueryVerdict.ANSWERED,
                            Table(listOf(ManifestColumn("x", "int")), listOf(listOf(1L))),
                        ),
                )
            f.abandonDuringAsk = true
            code { f.run("""{"golem":{"agent":"sales","question":"q"}}""") } shouldBe ErrorCode.BUDGET
            attempts.outcomes() shouldBe listOf("query/golem/claimed/failed")
            runStatus(UUID.fromString(f.asked.single().last())) shouldBe RunStatus.ABANDONED
        }

        "review-273 F1: the runs list pages at its documented maximum (500); 501 is 400" {
            val realm = TestRealm()
            val f = Fixture()
            try {
                val maya = realm.person("maya", listOf("hartland-sales-managers"))
                repeat(501) {
                    f.ledger.claimRun(
                        org.tatrman.automation.ledger
                            .RunOpen("statement", callerSubject = "sub-maya", kind = "query"),
                    )
                }
                testApplication {
                    application {
                        install(ContentNegotiation) { json() }
                        install(StatusPages) { installAutomationErrors() }
                        val verifier =
                            CallerVerifier(
                                JwksBearerVerifier(
                                    HttpJwksKeySource(realm.jwksUrl),
                                    TestRealm.ISSUER,
                                    TestRealm.AUDIENCE,
                                ),
                            )
                        install(Authentication) { AutomationBearerProvider.register(this, verifier) }
                        routing {
                            authenticate(
                                AUTOMATION_AUTH,
                            ) { queryRoutes(f.step, { bundle }, f.ledger) { false } }
                        }
                    }
                    val page = client.get("/automation/runs?status=any&limit=500") { bearerAuth(maya) }
                    page.status shouldBe HttpStatusCode.OK
                    val body = Json.parseToJsonElement(page.bodyAsText()).jsonObject
                    body.getValue("runs").jsonArray.size shouldBe 500
                    (body["next"].toString() == "null") shouldBe false
                    client.get("/automation/runs?status=any&limit=501") { bearerAuth(maya) }.status shouldBe
                        HttpStatusCode.BadRequest
                }
            } finally {
                realm.close()
            }
        }

        "GET /automation/queries, /automation/runs and /automation/templates/{target} over HTTP" {
            val realm = TestRealm()
            val f = Fixture()
            try {
                testApplication {
                    application {
                        install(ContentNegotiation) { json() }
                        install(StatusPages) { installAutomationErrors() }
                        val verifier =
                            CallerVerifier(
                                JwksBearerVerifier(
                                    HttpJwksKeySource(realm.jwksUrl),
                                    TestRealm.ISSUER,
                                    TestRealm.AUDIENCE,
                                ),
                            )
                        install(Authentication) { AutomationBearerProvider.register(this, verifier) }
                        routing {
                            authenticate(
                                AUTOMATION_AUTH,
                            ) { queryRoutes(f.step, { bundle }, f.ledger) { false } }
                        }
                    }
                    val maya = realm.person("maya", listOf("hartland-sales-managers"))
                    val other = realm.person("sam", listOf("hartland-sales-managers"))
                    val queries =
                        Json
                            .parseToJsonElement(
                                client.get("/automation/queries") { bearerAuth(maya) }.bodyAsText(),
                            ).jsonObject
                    val named = queries.getValue("queries").jsonArray.map { it.jsonObject }
                    named.map { it["name"]!!.jsonPrimitive.content } shouldBe
                        listOf("orders_of_customer", "revenue_per_customer")
                    named.first()["params"].toString() shouldBe
                        """[{"name":"customer","type":"text","default":null},{"name":"min","type":"decimal","default":"0"}]"""

                    val ids =
                        (1..3).map {
                            val res =
                                client.post("/automation/query") {
                                    bearerAuth(maya)
                                    contentType(ContentType.Application.Json)
                                    setBody("""{"statement":"SELECT 1 AS x","origin":"n8n-query"}""")
                                }
                            res.status shouldBe HttpStatusCode.OK
                            Json
                                .parseToJsonElement(
                                    res.bodyAsText(),
                                ).jsonObject["run"]!!
                                .jsonObject["id"]!!
                                .jsonPrimitive.content
                        }
                    val page1 =
                        Json
                            .parseToJsonElement(
                                client
                                    .get("/automation/runs?limit=2&kind=query") {
                                        bearerAuth(maya)
                                    }.bodyAsText(),
                            ).jsonObject
                    val runs1 = page1.getValue("runs").jsonArray.map { it.jsonObject }
                    runs1.map { it["runId"]!!.jsonPrimitive.content } shouldBe ids.reversed().take(2) // newest first
                    runs1.first()["kind"]!!.jsonPrimitive.content shouldBe "query"
                    runs1.first()["origin"]!!.jsonPrimitive.content shouldBe "n8n-query"
                    val cursor = page1["next"]!!.jsonPrimitive.content
                    val page2 =
                        Json
                            .parseToJsonElement(
                                client
                                    .get("/automation/runs?limit=2&cursor=$cursor") {
                                        bearerAuth(maya)
                                    }.bodyAsText(),
                            ).jsonObject
                    page2.getValue("runs").jsonArray.map { it.jsonObject["runId"]!!.jsonPrimitive.content } shouldBe
                        listOf(ids.first())
                    page2["next"].toString() shouldBe "null"
                    // Another caller sees none of maya's runs; a malformed filter is 400.
                    (
                        Json
                            .parseToJsonElement(
                                client
                                    .get("/automation/runs") {
                                        bearerAuth(other)
                                    }.bodyAsText(),
                            ).jsonObject["runs"] as JsonArray
                    ).size shouldBe
                        0
                    client.get("/automation/runs?status=sleeping") { bearerAuth(maya) }.status shouldBe
                        HttpStatusCode.BadRequest
                    client.get("/automation/runs?since=yesterday") { bearerAuth(maya) }.status shouldBe
                        HttpStatusCode.BadRequest
                    // review-354 F3: answer runs (S3.5) are a kind the listing filters on.
                    val answerRun =
                        f.ledger
                            .claimRun(
                                org.tatrman.automation.ledger.RunOpen(
                                    recipe = "release_order",
                                    kind = org.tatrman.automation.ledger.RUN_KIND_ANSWER,
                                    caller = "maya",
                                    callerSubject = "sub-maya",
                                ),
                            ).runId
                    val answers = client.get("/automation/runs?kind=answer&status=any") { bearerAuth(maya) }
                    answers.status shouldBe HttpStatusCode.OK
                    Json
                        .parseToJsonElement(answers.bodyAsText())
                        .jsonObject
                        .getValue("runs")
                        .jsonArray
                        .map { it.jsonObject["runId"]!!.jsonPrimitive.content } shouldBe listOf(answerRun.toString())

                    // T5 as re-cut (⚑AU-S31-1): every known target answers 404 templates-not-served until S3.1b.
                    val c7 = client.get("/automation/templates/camunda-7") { bearerAuth(maya) }
                    c7.status shouldBe HttpStatusCode.NotFound
                    c7.bodyAsText() shouldContain "\"reason\":\"templates-not-served\""
                    val unknown = client.get("/automation/templates/bpmn-9") { bearerAuth(maya) }
                    unknown.status shouldBe HttpStatusCode.NotFound
                    unknown.bodyAsText() shouldContain "\"reason\":\"unknown-target\""
                    client.get("/automation/templates/camunda-7").status shouldBe HttpStatusCode.Unauthorized
                }
            } finally {
                realm.close()
            }
        }
    })
