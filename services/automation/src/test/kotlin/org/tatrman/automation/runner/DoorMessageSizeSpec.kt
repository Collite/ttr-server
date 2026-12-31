// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import com.google.protobuf.ByteString
import com.google.protobuf.Message
import com.typesafe.config.ConfigFactory
import io.grpc.Status
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.single
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.config.AutomationConfig
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.queryRun
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.plan.v1.ColumnValue
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWrites
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.QueryServiceGrpcKt
import org.tatrman.query.v1.RunRequest
import org.tatrman.worker.v1.ResultBatch
import java.net.InetSocketAddress
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * The door's messages against a real server: the size of an answer that passes, what a refusal for size becomes, and that a
 * request over the limit does not leave.
 */
class DoorMessageSizeSpec :
    StringSpec({
        val asked = AtomicInteger()
        var answer: () -> ResultBatch = { ResultBatch.getDefaultInstance() }
        var check: () -> CompileResponse = { CompileResponse.getDefaultInstance() }
        val server =
            NettyServerBuilder
                .forAddress(InetSocketAddress("127.0.0.1", 0))
                .maxInboundMessageSize(Int.MAX_VALUE)
                .addService(
                    object : QueryServiceGrpcKt.QueryServiceCoroutineImplBase() {
                        override fun run(request: RunRequest): Flow<ResultBatch> =
                            flow {
                                asked.incrementAndGet()
                                emit(answer())
                            }

                        override suspend fun compile(request: RunRequest) = check()
                    },
                ).build()
                .start()
        afterSpec { server.shutdownNow() }

        /** What the service itself opens, from its own configuration. */
        fun opened(limit: Int? = null) =
            queryRun(
                AutomationConfig.load(
                    ConfigFactory
                        .parseString(
                            """
                            automation.db.host = "pg"
                            automation.door.queryUrl = "127.0.0.1:${server.port}"
                            automation.door.metadataUrl = "metadata:7212"
                            automation.auth.jwksUrl = "http://keycloak:8080/certs"
                            automation.auth.issuer = "https://id.example"
                            """.trimIndent() +
                                limit
                                    ?.let {
                                        // The body of a request may not be larger than a message.
                                        "\ngrpc.max-message-size-bytes = $it\nautomation.maxRequestBytes = 65536"
                                    }.orEmpty(),
                        ).withFallback(ConfigFactory.parseResources("application.conf"))
                        .resolve(),
                    emptyMap(),
                ),
            )

        fun door(query: QueryRun) =
            QueryDoor(
                query,
                mapOf("demo/erp_db" to "r"),
                ServiceTokens(emptyMap(), { error("no token is asked for") }),
                mapOf("demo/automation_db" to "w"),
            )

        "an answer over the library's 4 MiB passes with the packaged configuration" {
            val size = 4 * 1024 * 1024 + 1
            answer = { batch(size) }
            opened().use { it.run(RunRequest.getDefaultInstance()).single().serializedSize shouldBe size }
        }

        "the configured limit passes, and one byte more is refused in words that say its size" {
            opened(LIMIT).use { query ->
                answer = { batch(LIMIT) }
                query.run(RunRequest.getDefaultInstance()).single().serializedSize shouldBe LIMIT
                answer = { batch(LIMIT + 1) }
                val refused = shouldThrowAny { query.run(RunRequest.getDefaultInstance()).single() }
                // A release of the library with other words has to be met here, and not by a step that sends again.
                tooLarge(Status.fromThrowable(refused)) shouldBe SAID
            }
        }

        "a write whose answer is refused for its size may be committed, and is told apart" {
            opened(LIMIT).use { query ->
                answer = { batch(LIMIT + 1) }
                val failure = shouldThrow<DoorWriteFailure.TooLarge> { door(query).write(write("x")) }
                failure.sent shouldBe true
                failure.message shouldBe SAID
            }
        }

        "a read and a query whose answer is refused for its size say so, in the check as in the run" {
            opened(LIMIT).use { query ->
                val big = { compiled(LIMIT + 1) }
                val small = { CompileResponse.getDefaultInstance() }
                answer = { batch(LIMIT + 1) }
                for ((where, compile) in listOf("the check" to big, "the run" to small)) {
                    check = compile
                    withClue(where) { refusal { door(query).query(ask) } shouldBe ("message-too-large" to SAID) }
                }
                check = big
                refusal { door(query).read(read) } shouldBe ("message-too-large" to SAID)
            }
        }

        "the status without the library's words is not a refusal for size" {
            val status = Status.RESOURCE_EXHAUSTED.withDescription("too many requests")
            tooLarge(status) shouldBe null
            tooLarge(Status.UNKNOWN.withDescription("gRPC message exceeds maximum size 10: 11")) shouldBe null
            opened(LIMIT).use { query ->
                answer = { throw status.asRuntimeException() }
                shouldThrow<DoorWriteFailure.Unknown> { door(query).write(write("x")) }.code shouldBe
                    "RESOURCE_EXHAUSTED"
                check = { CompileResponse.getDefaultInstance() }
                refusal { door(query).query(ask) } shouldBe ("RESOURCE_EXHAUSTED" to "too many requests")
            }
        }

        "a refusal for size between the services behind query says so in its text, and is read as the same" {
            opened(LIMIT).use { query ->
                // What dispatch and query put in their message is the text of the exception that they met.
                answer = { batch(LIMIT + 1) }
                val met = shouldThrowAny { query.run(RunRequest.getDefaultInstance()).single() }.message!!
                check = { CompileResponse.getDefaultInstance() }
                for (code in listOf("worker_stream_failed", "query_failed")) {
                    withClue(code) {
                        answer = { refusing(code, met) }
                        val failure = shouldThrow<DoorWriteFailure.TooLarge> { door(query).write(write("x")) }
                        failure.sent shouldBe true
                        failure.message shouldBe SAID
                        refusal { door(query).query(ask) } shouldBe ("message-too-large" to SAID)
                        refusal { door(query).read(read) } shouldBe ("er-read-scope-unavailable" to NO_SCOPE)
                        check = { CompileResponse.newBuilder().addMessages(message(code, met)).build() }
                        refusal { door(query).read(read) } shouldBe ("message-too-large" to SAID)
                        check = { CompileResponse.getDefaultInstance() }

                        // The words or the status alone are none, and neither is a statement's own error that has both.
                        for (other in listOf(
                            "RESOURCE_EXHAUSTED: too many",
                            met.replace("RESOURCE_EXHAUSTED", "UNKNOWN"),
                        )) {
                            answer = { refusing(code, other) }
                            shouldThrow<DoorWriteFailure.Unknown> { door(query).write(write("x")) }.code shouldBe code
                            refusal { door(query).query(ask) } shouldBe (code to other)
                        }
                    }
                }
                answer = { refusing("worker_execution_failed", met) }
                shouldThrow<DoorWriteFailure.Refused> { door(query).write(write("x")) }.message shouldBe met
            }
        }

        "a refusal for size at translate or validate is the same, and nothing of a write has run" {
            opened(LIMIT).use { query ->
                answer = { batch(LIMIT + 1) }
                val met = shouldThrowAny { query.run(RunRequest.getDefaultInstance()).single() }.message!!
                for (code in listOf("translator_unavailable", "validator_unavailable", "detector_unavailable")) {
                    withClue(code) {
                        answer = { refusing(code, met) }
                        val failure = shouldThrow<DoorWriteFailure.TooLarge> { door(query).write(write("x")) }
                        failure.sent shouldBe false
                        failure.message shouldBe SAID
                        check = { CompileResponse.getDefaultInstance() }
                        refusal { door(query).query(ask) } shouldBe ("message-too-large" to SAID)
                        check = { CompileResponse.newBuilder().addMessages(message(code, met)).build() }
                        refusal { door(query).query(ask) } shouldBe ("message-too-large" to SAID)
                        refusal { door(query).read(read) } shouldBe ("message-too-large" to SAID)

                        // Without the size it may pass, and is sent again as before.
                        answer = { refusing(code, "Failed to translate to DB") }
                        shouldThrow<DoorWriteFailure.Refused> { door(query).write(write("x")) }.code shouldBe code
                        check = { CompileResponse.getDefaultInstance() }
                        refusal { door(query).query(ask) } shouldBe (code to "Failed to translate to DB")
                    }
                }
            }
        }

        "a request of the whole limit leaves, and one byte more does not" {
            // Letters outside ASCII take more bytes in the message than in the plan.
            val write = write("ž".repeat(40_000))
            answer = { ResultBatch.getDefaultInstance() }
            val size = opened().use { door(it).size(write) }
            size.limit shouldBe 33_554_432
            opened(size.bytes).use { query ->
                asked.set(0)
                // The answer has no row in it, so the request was made.
                shouldThrow<DoorWriteFailure.Unknown> { door(query).write(write) }.code shouldBe "invalid-result"
                asked.get() shouldBe 1
            }
            opened(size.bytes - 1).use { query ->
                asked.set(0)
                val failure = shouldThrow<DoorWriteFailure.TooLarge> { door(query).write(write) }
                failure.sent shouldBe false
                failure.message shouldBe
                    "a message of ${size.bytes} bytes is over the limit of ${size.bytes - 1} bytes " +
                    "(grpc.max-message-size-bytes)"
                asked.get() shouldBe 0
            }
        }
    })

private const val LIMIT = 100_000
private const val SAID = "a message of 100001 bytes is over the limit of 100000 bytes (grpc.max-message-size-bytes)"

private val IDENTITY =
    RunIdentity(Caller("s", "svc", emptySet(), TokenKind.SERVICE, "t"), RunAsRef.Caller, "svc", credential = null)

private val ask =
    DoorQuery(
        UUID.randomUUID(),
        "q",
        "demo",
        "erp_db",
        "select 1",
        emptyMap(),
        IDENTITY,
        "fp",
        10,
        Duration.ofSeconds(20),
    )

private val read =
    DoorRead(
        run = UUID.randomUUID(),
        island = "verdict/part",
        world = "demo",
        storage = "erp_db",
        sql = "select 1",
        bindings = emptyMap(),
        identity = IDENTITY,
        modelFp = "fp",
        readCeiling = 10,
        columns = emptyList(),
        timeout = Duration.ofSeconds(20),
    )

private fun write(reason: String): DoorWrite {
    val literal = Literal.newBuilder().setType("text").setStringValue(reason)
    val value = ColumnValue.newBuilder().setName("reason").setValue(Expression.newBuilder().setLiteral(literal))
    return DoorWrite(
        UUID.randomUUID(),
        "decide",
        "demo",
        "automation_db",
        RowWrites.newBuilder().addRows(RowWrite.newBuilder().addValues(value)).build(),
        emptyList(),
        IDENTITY,
        "fp",
        Duration.ofSeconds(20),
    )
}

private suspend fun refusal(block: suspend () -> Any): Pair<String, String?> {
    val refused = shouldThrow<AutomationException> { block() }
    return (refused.detail as JsonObject).getValue("code").jsonPrimitive.content to refused.message
}

private const val NO_SCOPE = "Query did not provide validated ER read evidence"

private fun message(
    code: String,
    text: String,
): ResponseMessage =
    ResponseMessage
        .newBuilder()
        .setSeverity(Severity.ERROR)
        .setCode(code)
        .setHumanMessage(text)
        .build()

private fun refusing(
    code: String,
    text: String,
): ResultBatch = ResultBatch.newBuilder().addMessages(message(code, text)).build()

/** [size] bytes on the wire. */
private fun batch(size: Int): ResultBatch = filled(size) { ResultBatch.newBuilder().setArrowIpc(it).build() }

private fun <M : Message> filled(
    size: Int,
    message: (ByteString) -> M,
): M {
    var filling = size
    while (true) {
        val filled = message(ByteString.copyFrom(ByteArray(filling)))
        if (filled.serializedSize == size) return filled
        filling += size - filled.serializedSize
    }
}

private fun compiled(size: Int): CompileResponse =
    filled(size) { CompileResponse.newBuilder().setPredictedSchemaFingerprint(it.toStringUtf8()).build() }
