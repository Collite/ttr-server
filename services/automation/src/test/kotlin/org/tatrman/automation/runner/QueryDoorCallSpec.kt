// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.grpc.Status
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import com.google.protobuf.ByteString
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.runner.CallOutcome.NoAnswer
import org.tatrman.automation.runner.CallOutcome.NotSent
import org.tatrman.automation.runner.CallOutcome.Refused
import org.tatrman.automation.runner.CallOutcome.Returned
import org.tatrman.automation.runner.CallOutcome.TargetError
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.keycloak.auth.KeycloakTokenProvider
import org.tatrman.plan.v1.PlanNode
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.RunRequest
import org.tatrman.translate.v1.Language
import org.tatrman.worker.v1.ResultBatch
import java.math.BigDecimal
import java.net.ConnectException
import java.net.InetSocketAddress
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import kotlin.time.measureTimedValue

/** What the door makes of each answer of `query` to a procedure call, and what it sends. */
class QueryDoorCallSpec :
    StringSpec({
        "a row is what the procedure returned: the code by its place, the outputs by their names" {
            val at = OffsetDateTime.parse("2026-12-28T10:00:00Z")
            val columns =
                listOf("code" to "int", "released" to "int", "said" to "text", "at" to "timestamptz")
                    .map { (name, type) -> ManifestColumn(name, type) }
            val query = Query { flowOf(batch(Table(columns, listOf(listOf(1L, 7L, null, at))))) }
            val outs = listOf(NamedType("released", "int"), NamedType("said", "text"), NamedType("at", "datetime"))
            door(query).call(call().copy(outs = outs)) shouldBe
                Returned(1, mapOf("released" to 7L, "said" to null, "at" to at))
        }

        "a no of the policy is a refusal, on the call and on the check" {
            val denied = { throw Status.PERMISSION_DENIED.withDescription("no rule").asException() }
            for (check in listOf(false, true)) {
                door(Query(compiled = { denied() }) { flow { denied() } }).call(call(check)) shouldBe
                    Refused("policy", "no rule", "PERMISSION_DENIED")
            }
        }

        "an error of the database has the database's own code, or none" {
            for (code in listOf("57014", "")) {
                val query = Query { flowOf(refusing("procedure_failed", "too slow", code)) }
                door(query).call(call()) shouldBe TargetError(code.ifEmpty { null }, "too slow")
            }
        }

        val passing =
            listOf(
                "no_procedure_worker",
                "procedure_not_started",
                "validator_unavailable",
                "translator_unavailable",
                "role_source_unavailable",
                "query_unavailable",
            )
        val final =
            listOf(
                "procedure_shape",
                "procedure_plan_changed",
                "procedure_request_invalid",
                "procedure_not_decided",
                "procedure_connection_missing",
                "procedure_connection_mismatch",
                "identity",
                "access_denied",
                "connection_not_supported",
                "no_such_code",
            )
        for ((codes, again) in listOf(passing to true, final to false)) {
            for (code in codes) {
                "the message $code says that nothing stayed; a later try may pass: $again" {
                    val query =
                        Query(compiled = { compiled(error(code, "no")) }) { flowOf(refusing(code, "no")) }
                    for (check in listOf(false, true)) {
                        door(query).call(call(check)) shouldBe NotSent("$code: no", again, code)
                    }
                }
            }
        }

        "a message that a worker's answer was lost is no answer" {
            for (code in listOf("query_failed", "worker_stream_failed")) {
                door(Query { flowOf(refusing(code, "gone")) }).call(call()) shouldBe NoAnswer("$code: gone")
            }
        }

        "a status after the call was issued is no answer, whatever it says" {
            for (status in Status.Code.entries - Status.Code.OK - Status.Code.PERMISSION_DENIED) {
                val query = Query { flow { throw Status.fromCode(status).withDescription("gone").asException() } }
                withClue(status) { door(query).call(call()) shouldBe NoAnswer("$status: gone") }
            }
        }

        "a status on the check is a check that was not made: nothing is executed there" {
            for (status in Status.Code.entries - Status.Code.OK - Status.Code.PERMISSION_DENIED) {
                val query = Query(compiled = { throw Status.fromCode(status).withDescription("gone").asException() })
                withClue(status) {
                    door(query).call(call(checkOnly = true)) shouldBe NotSent("$status: gone", true, "$status")
                }
            }
        }

        "an answer without a batch, and a row that cannot be read, are no answers" {
            val code = ManifestColumn("code", "int")
            val released = ManifestColumn("released", "int")
            val answers =
                mapOf<String, Flow<ResultBatch>>(
                    "no batch" to emptyFlow(),
                    "a batch without a row" to flowOf(batch(Table(listOf(code, released), emptyList()))),
                    "an empty batch" to flowOf(ResultBatch.getDefaultInstance()),
                    "two rows" to
                        flowOf(batch(Table(listOf(code, released), listOf(listOf(0L, 1L), listOf(0L, 1L))))),
                    "no code" to flowOf(batch(Table(listOf(code, released), listOf(listOf(null, 1L))))),
                    "a code that is no number" to
                        flowOf(batch(Table(listOf(code.copy(type = "text"), released), listOf(listOf("0", 1L))))),
                    "a code that no int holds" to
                        flowOf(batch(Table(listOf(code, released), listOf(listOf(1L shl 40, 1L))))),
                    "a column too few" to flowOf(batch(Table(listOf(code), listOf(listOf(0L))))),
                    "another column" to
                        flowOf(batch(Table(listOf(code, released.copy(name = "x")), listOf(listOf(0L, 1L))))),
                    "a stream that is cut off" to
                        flowOf(ResultBatch.newBuilder().setArrowIpc(row(0).arrowIpc.substring(0, 100)).build()),
                )
            for ((what, answer) in answers) {
                withClue(what) { door(Query { answer }).call(call()).shouldBeInstanceOf<NoAnswer>() }
            }
        }

        "an answer that does not come in time is none; a check that does not come was not made" {
            val silent = Query(compiled = { awaitCancellation() }) { flow { awaitCancellation() } }
            val short = Duration.ofMillis(200)
            door(silent).call(call().copy(timeout = short)).shouldBeInstanceOf<NoAnswer>()
            door(silent).call(call(checkOnly = true).copy(timeout = short)).let {
                it.shouldBeInstanceOf<NotSent>()
                it.again shouldBe true
                it.code shouldBe "deadline-exceeded"
            }
        }

        "a check runs nothing; without a plan and without an error nobody has decided" {
            val query = Query(compiled = { compiled() })
            door(query).call(call(checkOnly = true)) shouldBe Returned(null, emptyMap())
            query.checked.size shouldBe 1
            query.sent.shouldBeEmpty()
            door(Query(compiled = { CompileResponse.getDefaultInstance() })).call(call(checkOnly = true)).let {
                it.shouldBeInstanceOf<NotSent>()
                it.again to it.code shouldBe (false to "procedure_not_decided")
            }
        }

        "a connection without its entry is asked of nobody; no other route stands in for it" {
            val query = Query()
            val door =
                QueryDoor(
                    query,
                    mapOf("demo/erp" to "read"),
                    NO_TOKENS,
                    mapOf("demo/erp" to "write"),
                    mapOf("other/erp" to ROUTE, "demo/crm" to ROUTE),
                )
            for (check in listOf(false, true)) {
                door.call(call(check)) shouldBe
                    NotSent("no procedure route for demo/erp", false, "connection-unmapped")
            }
            query.asked shouldBe 0
        }

        "what is sent: the installation's world and connection, the identity, the parts of the call and nothing else" {
            val query = Query(compiled = { compiled() }) { flowOf(row(0)) }
            for (check in listOf(false, true)) door(query).call(call(check))
            query.sent shouldBe query.checked
            val sent = query.sent.single()
            sent.world shouldBe "erp-write"
            sent.sourceLanguage shouldBe Language.REL_NODE
            sent.context.userId shouldBe "maya"
            sent.context.authRolesList shouldBe listOf("clerk")
            sent.context.correlationId shouldBe "run/release"
            sent.context.parametersCount shouldBe 0
            sent.hasRowWindow() to sent.hasAllowedErReads() shouldBe (false to false)
            val node = PlanNode.parseFrom(sent.source.toByteArray(Charsets.ISO_8859_1)).procedureCall
            node.connection shouldBe "erp-main"
            node.procedure shouldBe "erp.release_order"
            node.codeOut shouldBe "result_code"
            node.outsList.map { it.name to it.type } shouldBe listOf("released" to "int")
        }

        "the code of a procedure that returns it has no parameter" {
            val query = Query { flowOf(row(0)) }
            door(query).call(call().copy(codeOut = null)) shouldBe Returned(0, mapOf("released" to 1L))
            query.node().codeOut shouldBe ""
        }

        "each argument is sent exactly, and a time with its zone" {
            val query = Query { flowOf(row(0)) }
            val args =
                listOf(
                    NamedValue("order", "int", 7L),
                    NamedValue("amount", "decimal", BigDecimal("12345678901234567890.10")),
                    NamedValue("small", "decimal", BigDecimal("0.00000001")),
                    NamedValue("rate", "float", 0.1),
                    NamedValue("partial", "bool", false),
                    NamedValue("said", "text", "it's ž"),
                    NamedValue("on", "date", LocalDate.parse("2026-12-28")),
                    NamedValue("at", "timestamp", LocalDateTime.parse("2026-12-28T10:00:00.123456")),
                    NamedValue("clerk", "int", null),
                )
            door(query).call(call().copy(args = args))
            query.node().argsList.map { a ->
                val v = a.value
                listOf(a.name, v.type, v.isNull, if (v.isNull) null else v.allFields.values.first())
            } shouldBe
                listOf(
                    listOf("order", "int", false, 7L),
                    listOf("amount", "text", false, "12345678901234567890.10"),
                    listOf("small", "text", false, "0.00000001"),
                    listOf("rate", "float", false, 0.1),
                    listOf("partial", "bool", false, false),
                    listOf("said", "text", false, "it's ž"),
                    listOf("on", "datetime", false, "2026-12-28"),
                    listOf("at", "datetime", false, "2026-12-28T10:00:00.123456Z"),
                    listOf("clerk", "int", true, null),
                )
        }

        "the statement may take a second less than the call, in whole seconds, and never less than one" {
            for ((timeout, seconds) in listOf(30_900L to 29L, 2_500L to 1L, 1_500L to 1L, 900L to 1L)) {
                val query = Query { flowOf(row(0)) }
                door(query).call(call().copy(timeout = Duration.ofMillis(timeout)))
                withClue(timeout) {
                    query.sent
                        .single()
                        .executionOptions.timeoutSeconds shouldBe seconds
                }
            }
        }

        "without a channel nothing is issued, and a later try may pass" {
            val query = Query(channel = false)
            for (check in listOf(false, true)) {
                door(query).call(call(check)).let {
                    it.shouldBeInstanceOf<NotSent>()
                    it.again to it.code shouldBe (true to "UNAVAILABLE")
                }
            }
            query.asked shouldBe 0
        }

        "the wait for a channel is within the time of the call, and what is left of it is the call's" {
            val query = Query(channel = true, wait = 1_100) { flowOf(row(0)) }
            door(query).call(call().copy(timeout = Duration.ofMillis(4_000)))
            query.within.single() shouldBe Duration.ofSeconds(4)
            query.sent
                .single()
                .executionOptions.timeoutSeconds shouldBe 1
        }

        "a channel is ready when there is a server, and the wait for one that is not there ends" {
            val server = NettyServerBuilder.forAddress(InetSocketAddress("127.0.0.1", 0)).build().start()
            val port = server.port
            try {
                GrpcQueryRun("127.0.0.1:$port", 4 * 1024 * 1024).use { it.ready(Duration.ofSeconds(10)) shouldBe true }
            } finally {
                server.shutdownNow().awaitTermination()
            }
            val (ready, took) =
                GrpcQueryRun(
                    "127.0.0.1:$port",
                    4 * 1024 * 1024,
                ).use { measureTimedValue { it.ready(Duration.ofMillis(300)) } }
            ready shouldBe false
            took.inWholeMilliseconds shouldBeInRange 250L..5_000L
        }

        "an identity provider that is away may be there for a later try; one that refuses will refuse again" {
            val asked = { status: Int -> KeycloakTokenProvider.TokenEndpointStatusException(status) }
            for ((why, again, code) in listOf(
                Triple(ConnectException("away"), true, "identity-unavailable"),
                Triple(asked(503), true, "identity-unavailable"),
                Triple(asked(429), true, "identity-unavailable"),
                Triple(asked(401), false, "identity-refused"),
            )) {
                val query = Query()
                val tokens = ServiceTokens(mapOf("AUTOMATION" to "svc:secret"), { throw why })
                withClue("$why") {
                    door(query, tokens).call(call().copy(identity = SERVICE)).let {
                        it.shouldBeInstanceOf<NotSent>()
                        it.again to it.code shouldBe (again to code)
                    }
                }
                query.asked shouldBe 0
            }
        }

        "a silent identity provider is asked within the time of the call; without a credential none is asked" {
            val query = Query()
            val silent = ServiceTokens(mapOf("AUTOMATION" to "svc:secret"), { awaitCancellation() })
            for ((tokens, again, code) in listOf(
                Triple(silent, true, "identity-unavailable"),
                Triple(NO_TOKENS, false, "identity-refused"),
            )) {
                val outcome =
                    door(query, tokens).call(call().copy(identity = SERVICE, timeout = Duration.ofMillis(200)))
                outcome.shouldBeInstanceOf<NotSent>()
                outcome.again to outcome.code shouldBe (again to code)
            }
            query.asked shouldBe 0
        }

        "a named identity is asked for with the roles of its own token" {
            TestRealm().use { realm ->
                val query = Query { flowOf(row(0)) }
                val token = realm.service("svc", listOf("writer"))
                door(query, ServiceTokens(mapOf("AUTOMATION" to "svc:secret"), { token }))
                    .call(call().copy(identity = SERVICE)) shouldBe Returned(0, mapOf("released" to 1L))
                val context = query.sent.single().context
                context.userId to context.authRolesList shouldBe ("svc" to listOf("writer"))
            }
        }

        "a call that is cancelled is cancelled, and has no outcome" {
            for (check in listOf(false, true)) {
                val asked = CompletableDeferred<Unit>()
                val wait: suspend () -> Nothing = {
                    asked.complete(Unit)
                    awaitCancellation()
                }
                val query = Query(compiled = { wait() }) { flow { wait() } }
                shouldThrow<CancellationException> {
                    coroutineScope {
                        val call = async { door(query).call(call(check)) }
                        // One that answers without asking fails the spec, and does not hold it.
                        call.invokeOnCompletion { asked.complete(Unit) }
                        asked.await()
                        call.cancel()
                        call.await()
                    }
                }
            }
        }
    })

private val ROUTE = ProcedureRoute("erp-write", "erp-main")
private val NO_TOKENS = ServiceTokens(emptyMap(), { error("no token is asked for") })
private val MAYA = Caller("maya", "maya", setOf("clerk"), TokenKind.PERSON, "")
private val SERVICE = RunIdentity(MAYA, RunAsRef.Named("writer"), "svc", "AUTOMATION")

private fun door(
    query: QueryRun,
    tokens: ServiceTokens = NO_TOKENS,
) = QueryDoor(query, emptyMap(), tokens, procedureRoutes = mapOf("demo/erp" to ROUTE))

private fun call(checkOnly: Boolean = false) =
    DoorCall(
        identity = RunIdentity(MAYA, RunAsRef.Caller, "maya", credential = null),
        world = "demo",
        connection = "erp",
        procedure = "erp.release_order",
        args = listOf(NamedValue("order_id", "int", 7L)),
        outs = listOf(NamedType("released", "int")),
        checkOnly = checkOnly,
        correlationId = "run/release",
        timeout = Duration.ofSeconds(30),
        codeOut = "result_code",
    )

private fun batch(table: Table): ResultBatch =
    ResultBatch.newBuilder().setArrowIpc(ByteString.copyFrom(ArrowTables.encode(table))).build()

/** What a worker answers for the outputs of [call]. */
private fun row(code: Long) =
    batch(Table(listOf(ManifestColumn("code", "int"), ManifestColumn("released", "int")), listOf(listOf(code, 1L))))

private fun error(
    code: String,
    text: String,
    target: String = "",
): ResponseMessage =
    ResponseMessage
        .newBuilder()
        .setSeverity(Severity.ERROR)
        .setCode(code)
        .setHumanMessage(text)
        .setTargetCode(target)
        .build()

private fun refusing(
    code: String,
    text: String,
    target: String = "",
): ResultBatch = ResultBatch.newBuilder().addMessages(error(code, text, target)).build()

private fun compiled(vararg messages: ResponseMessage): CompileResponse =
    CompileResponse
        .newBuilder()
        .addAllMessages(messages.toList())
        .apply { if (messages.isEmpty()) plan = PlanNode.getDefaultInstance() }
        .build()

/** Stands for `query`: keeps what is asked of it. */
private class Query(
    private val channel: Boolean = true,
    private val wait: Long = 0,
    private val compiled: suspend () -> CompileResponse = { error("no check is made here") },
    private val answer: () -> Flow<ResultBatch> = { error("nothing is called here") },
) : QueryRun {
    val sent = mutableListOf<RunRequest>()
    val checked = mutableListOf<RunRequest>()
    val within = mutableListOf<Duration>()
    val asked get() = sent.size + checked.size

    fun node() = PlanNode.parseFrom(sent.single().source.toByteArray(Charsets.ISO_8859_1)).procedureCall

    override fun run(request: RunRequest): Flow<ResultBatch> {
        sent += request
        return answer()
    }

    override suspend fun compile(request: RunRequest): CompileResponse {
        checked += request
        return compiled()
    }

    override suspend fun ready(within: Duration): Boolean {
        this.within += Duration.ofSeconds((within.toMillis() + 500) / 1000)
        delay(wait)
        return channel
    }
}
