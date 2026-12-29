// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.runner.ArrowTables
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorQuery
import org.tatrman.automation.runner.DoorRead
import org.tatrman.automation.runner.QueryAnswer
import org.tatrman.automation.runner.QueryDoor
import org.tatrman.automation.runner.QueryRun
import org.tatrman.automation.runner.ReadResult
import org.tatrman.automation.runner.Table
import org.tatrman.automation.staging.BoundedStagingStore
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.automation.staging.StagingStore
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.RunRequest
import org.tatrman.worker.v1.ResultBatch
import java.io.IOException
import java.math.BigDecimal
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.time.Duration
import java.util.UUID

/** One send of a call that reads, with a query of the compiled model, up to the staged set. */
class QueryCallSpec :
    StringSpec({
        val bundle = WorkflowBundles.load(WorkflowBundles.compiled())
        val operation = checkNotNull(bundle.operation("read_blocks_of_order"))
        val step =
            bundle.pieces
                .getValue("release_order")
                .steps
                .first { it.name == "blocks" }
        val run = UUID.randomUUID()
        val caller = Caller("svc", "svc", emptySet(), TokenKind.SERVICE, "")
        val scope = CallScope(run, "hero", RunIdentity(caller, RunAsRef.Caller, "svc", credential = null))
        val order = mapOf("order_number" to BoundValue("int", 44442L))
        val columns = listOf(ManifestColumn("block_type", "text"), ManifestColumn("block_id", "int"))
        val blocks = Table(columns, listOf(listOf("payment", 1L), listOf("stock", 2L)))
        val local = LocalStagingStore(Files.createTempDirectory("query-call"))

        fun send(
            door: Door,
            attempt: Int = 1,
            routes: Set<String> = setOf("hero/erp", "hero/automation", "other/erp"),
            maxBytes: Long = 1_000_000,
            inputs: Map<String, BoundValue> = order,
        ) = QueryCall(door, routes, BoundedStagingStore(local, maxBytes), 100)
            .send(bundle, operation, step, checkNotNull(step.path), scope, inputs, attempt, Duration.ofSeconds(7))

        fun Sent.message() = ((this as Sent.Final).answer as StepAnswer.Failed).message

        "the query of the operation goes to the door with the step's values, as the run's identity" {
            val door = Asked { answer(blocks) }
            send(door)
            val asked = door.asked.single()
            asked.sql shouldBe
                "select block_id, block_type from erp.order_block where order_number = {order_number} and state = 'active'"
            asked.bindings shouldBe order
            listOf(asked.run, asked.label, asked.world, asked.storage) shouldBe listOf(run, "blocks", "hero", "erp")
            asked.identity shouldBe scope.identity
            asked.modelFp shouldBe bundle.modelFp
            asked.limit to asked.timeout shouldBe (100 to Duration.ofSeconds(7))
        }

        "the set is staged with the declared columns, and the answer has its reference and its count" {
            val answer = (send(Asked { answer(blocks) }, attempt = 2) as Sent.Final).answer as StepAnswer.Done
            val output = answer.output!!
            output.text("ref") shouldBe "runs/$run/steps/blocks.2.arrow"
            output.text("rows") shouldBe "2"
            ArrowTables.decode(listOf(local.get(output.text("ref")))) shouldBe
                Table(columns.reversed(), listOf(listOf(1L, "payment"), listOf(2L, "stock")))
        }

        "an empty set is a set, and a later send may read other rows" {
            for ((attempt, rows) in listOf(3 to emptyList(), 4 to blocks.rows)) {
                val answer = (send(Asked { answer(Table(columns, rows)) }, attempt) as Sent.Final).answer
                (answer as StepAnswer.Done).output!!.text("rows") shouldBe "${rows.size}"
            }
        }

        "a set that was cut, or is larger than staging takes, fails the step by its name" {
            send(Asked { answer(blocks, cut = true) }).message() shouldBe
                "the step blocks: its answer was cut: a set of more than 100 rows (query.maxLimit) cannot be read"
            val large = send(Asked { answer(blocks) }, attempt = 5, maxBytes = 10).message()
            large.replace(Regex("has [0-9]+ bytes"), "has n bytes") shouldBe
                "the answer of the step blocks cannot be staged: it has n bytes, and at most 10 are allowed"
        }

        "a store that refuses for another reason than the size has a code; one that fails is an exception with it" {
            fun store(failure: Exception) =
                object : StagingStore by local {
                    override fun putIfAbsent(
                        path: String,
                        bytes: ByteArray,
                    ): Boolean = throw failure
                }

            fun sent(
                failure: Exception,
                maxBytes: Long = 1_000_000,
            ) = QueryCall(
                Asked { answer(blocks) },
                setOf("hero/erp"),
                BoundedStagingStore(store(failure), maxBytes),
                100,
            ).send(bundle, operation, step, checkNotNull(step.path), scope, order, 1, Duration.ofSeconds(7))
            val refused = (sent(IOException("redis.internal: no space")) as Sent.Final).answer as StepAnswer.Failed
            refused.code shouldBe FailureCode.of("staging-failed")
            refused.message shouldContain "redis.internal"
            ((sent(IOException("away"), maxBytes = 10) as Sent.Final).answer as StepAnswer.Failed).code shouldBe
                FailureCode.OWN
            shouldThrow<StagingFailed> { sent(IllegalStateException("redis.internal is away")) }.message shouldBe
                "redis.internal is away"
        }

        "a column that is missing or of another type fails the step by its name" {
            val other = Table(listOf(columns[0], ManifestColumn("block_id", "text")), emptyList())
            send(Asked { answer(Table(columns.take(1), emptyList())) }).message() shouldBe
                "the step blocks: its answer has no column block_id"
            send(Asked { answer(other) }).message() shouldBe
                "the step blocks: its answer has the column block_id as text, which is not what is declared"
        }

        "a declared number without digits takes a column of either kind of number, and no text" {
            val floats = WorkflowBundles.load(WorkflowBundles.compiledNow())
            floats.pieces.values.all { it.floats } shouldBe true
            val declared =
                buildJsonObject {
                    putJsonObject("schema") {
                        putJsonObject("properties") { putJsonObject("weight") { put("type", "number") } }
                    }
                }
            val weighed = step.copy(out = declared)
            for ((type, value) in listOf(
                "float" to 1.5,
                "decimal" to BigDecimal("1.5"),
                "int" to 1L,
                "text" to "1.5",
            )) {
                val table = Table(listOf(ManifestColumn("weight", type)), listOf(listOf(value)))
                val sent =
                    QueryCall(Asked { answer(table) }, setOf("hero/erp"), local, 100)
                        .send(
                            floats,
                            operation,
                            weighed,
                            checkNotNull(weighed.path),
                            scope,
                            order,
                            20 + type.length,
                            Duration.ofSeconds(7),
                        )
                withClue(type) {
                    if (type == "text") {
                        sent.message() shouldBe
                            "the step blocks: its answer has the column weight as text, which is not what is declared"
                    } else {
                        ((sent as Sent.Final).answer as StepAnswer.Done).output!!.text("rows") shouldBe "1"
                    }
                }
            }
        }

        "only what may pass is worth another send" {
            for ((code, again) in listOf(
                "UNAVAILABLE" to true,
                "ABORTED" to true,
                "DEADLINE_EXCEEDED" to true,
                "deadline-exceeded" to true,
                "PERMISSION_DENIED" to false,
                "identity-unmapped" to false,
                "invalid-result" to false,
                // What `query` says of every fault it has no code for, one of `dispatch` too.
                "query_failed" to true,
                // Its own lack of memory, before it sent anything on.
                "query_unavailable" to true,
            )) {
                val answer = StepAnswer.Failed("the step blocks was not answered: $code: no", FailureCode.of(code))
                withClue(code) {
                    send(Asked { refuse(code) }) shouldBe if (again) Sent.Again(answer) else Sent.Final(answer)
                }
            }
            // Without a code nobody knows whose text it is.
            val codeless = Asked { throw AutomationException(ErrorCode.DOOR_REFUSED, "db1.internal is away") }
            val answer = (send(codeless) as Sent.Final).answer as StepAnswer.Failed
            answer.message shouldBe "the step blocks was not answered: db1.internal is away"
            FailureTexts.read(answer.message, answer.code) shouldBe "step-broken: an unexpected error ended the step"
        }

        "a lost worker, as the services behind the real door report it, is worth another send" {
            fun said(code: String) =
                ResponseMessage
                    .newBuilder()
                    .setSeverity(Severity.ERROR)
                    .setCode(code)
                    .setHumanMessage("no")
                    .build()

            fun door(
                compiled: CompileResponse,
                batch: ResultBatch,
            ) = QueryDoor(
                object : QueryRun {
                    override fun run(request: RunRequest) = flowOf(batch)

                    override suspend fun compile(request: RunRequest) = compiled
                },
                mapOf("hero/erp" to "hero_world"),
                ServiceTokens(emptyMap(), fetch = { error("no token is asked for") }),
            )
            val well = CompileResponse.getDefaultInstance()
            for ((code, again) in listOf(
                "worker_stream_failed" to true,
                "no_worker_for_connection" to true,
                "no_stateful_worker_available" to true,
                "translator_unavailable" to true,
                "validator_unavailable" to true,
                "access_denied" to false,
            )) {
                val batch = ResultBatch.newBuilder().addMessages(said(code)).build()
                val compiled = CompileResponse.newBuilder().addMessages(said(code)).build()
                for (door in listOf(door(well, batch), door(compiled, ResultBatch.getDefaultInstance()))) {
                    withClue(code) { (send(door) is Sent.Again) shouldBe again }
                }
            }
        }

        "an answer that was refused for its size ends the call at once, and the size is said" {
            val said = "a message of 4194305 bytes is over the limit of 4194304 bytes (grpc.max-message-size-bytes)"
            val door =
                Asked {
                    throw AutomationException(
                        ErrorCode.DOOR_REFUSED,
                        said,
                        buildJsonObject { put("code", "message-too-large") },
                    )
                }
            send(door) shouldBe
                Sent.Final(StepAnswer.Failed("the step blocks was not answered: $said", FailureCode.OWN))
        }

        "an identity provider that cannot be reached is worth another send; one that refuses is not" {
            val query =
                object : QueryRun {
                    override fun run(request: RunRequest) = error("not asked")

                    override suspend fun compile(request: RunRequest) = error("not asked")
                }

            fun asked(failure: Exception): Sent {
                val tokens = ServiceTokens(mapOf("DECIDER" to "id:secret"), fetch = { throw failure })
                val door = QueryDoor(query, mapOf("hero/erp" to "hero_world"), tokens)
                val named = RunIdentity(caller, RunAsRef.Named("decider"), "decider", credential = "DECIDER")
                return QueryCall(door, setOf("hero/erp"), local, 100)
                    .send(
                        bundle,
                        operation,
                        step,
                        checkNotNull(step.path),
                        CallScope(run, "hero", named),
                        order,
                        1,
                        Duration.ofSeconds(7),
                    )
            }
            asked(ConnectException("idp.internal")) shouldBe
                Sent.Again(
                    StepAnswer.Failed(
                        "the step blocks was not answered: identity-unavailable: the identity provider could not be reached",
                        FailureCode.of("identity-unavailable"),
                    ),
                )
            (asked(IllegalStateException("HTTP 401")) is Sent.Final) shouldBe true
        }

        "an identity provider that is away, busy or points elsewhere is worth another send; what it refuses is final" {
            val query =
                object : QueryRun {
                    override fun run(request: RunRequest) = error("not asked")

                    override suspend fun compile(request: RunRequest) = error("not asked")
                }
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            var elsewhere = 0
            server.createContext("/elsewhere") { exchange ->
                elsewhere++
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
            }
            server.createContext("/") { exchange ->
                exchange.requestBody.use { it.readBytes() }
                val body = """{"error":"from the provider"}""".encodeToByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.responseHeaders.set("Location", "http://127.0.0.1:${server.address.port}/elsewhere")
                exchange.sendResponseHeaders(
                    exchange.requestURI.path
                        .substringAfter('/')
                        .toInt(),
                    body.size.toLong(),
                )
                exchange.responseBody.use { it.write(body) }
            }
            server.start()
            try {
                val named = RunIdentity(caller, RunAsRef.Named("decider"), "decider", credential = "DECIDER")
                val scoped = CallScope(run, "hero", named)
                for (status in listOf(301, 302, 303, 307, 308, 429, 500, 502, 503, 504, 400, 401, 403)) {
                    val url = "http://127.0.0.1:${server.address.port}/$status"
                    val tokens = ServiceTokens.keycloak(mapOf("DECIDER" to "id:secret"), url)
                    val door = QueryDoor(query, mapOf("hero/erp" to "hero_world"), tokens)
                    val sent =
                        QueryCall(door, setOf("hero/erp"), local, 100)
                            .send(
                                bundle,
                                operation,
                                step,
                                checkNotNull(step.path),
                                scoped,
                                order,
                                1,
                                Duration.ofSeconds(7),
                            )
                    val said = "the step blocks was not answered: identity-"
                    withClue(status) {
                        sent shouldBe
                            if (status < 400 || status == 429 || status >= 500) {
                                val why = "unavailable: the identity provider could not be reached: HTTP $status"
                                Sent.Again(StepAnswer.Failed(said + why, FailureCode.of("identity-unavailable")))
                            } else {
                                val why = "refused: the identity provider gave no token: HTTP $status"
                                Sent.Final(StepAnswer.Failed(said + why, FailureCode.of("identity-refused")))
                            }
                    }
                }
                elsewhere shouldBe 0
            } finally {
                server.stop(0)
            }
        }

        "a silent identity provider gets no more than the time of the send" {
            val query =
                object : QueryRun {
                    override fun run(request: RunRequest) = error("not asked")

                    override suspend fun compile(request: RunRequest) = error("not asked")
                }
            // It takes the connection and never answers.
            ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { silent ->
                val url = "http://127.0.0.1:${silent.localPort}/token"
                val tokens = ServiceTokens.keycloak(mapOf("DECIDER" to "id:secret"), url)
                val door = QueryDoor(query, mapOf("hero/erp" to "hero_world"), tokens)
                val named = RunIdentity(caller, RunAsRef.Named("decider"), "decider", credential = "DECIDER")
                val started = System.nanoTime()
                QueryCall(door, setOf("hero/erp"), local, 100)
                    .send(
                        bundle,
                        operation,
                        step,
                        checkNotNull(step.path),
                        CallScope(run, "hero", named),
                        order,
                        1,
                        Duration.ofSeconds(1),
                    ) shouldBe
                    Sent.Again(
                        StepAnswer.Failed(
                            "the step blocks was not answered: deadline-exceeded: the query exceeded its budget",
                            FailureCode.of("deadline-exceeded"),
                        ),
                    )
                (Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(10)) shouldBe true
            }
        }

        "a world with no storage of its own, or with two, is no guess" {
            for (routes in listOf(setOf("hero/automation", "other/erp"), setOf("hero/erp", "hero/dwh"))) {
                val door = Asked { answer(blocks) }
                val names = routes.filter { it.startsWith("hero/") }.map { it.substringAfter('/') }.sorted()
                send(door, routes = routes).message() shouldBe
                    "the step blocks: which storage to read is not clear: the world hero routes $names"
                ((send(door, routes = routes) as Sent.Final).answer as StepAnswer.Failed).code shouldBe
                    FailureCode.of("storage-unmapped")
                door.asked shouldBe emptyList()
            }
        }

        "a decimal that the door would change is not sent" {
            val door = Asked { answer(blocks) }
            send(door, 6, inputs = mapOf("order_number" to BoundValue("decimal", BigDecimal("1234567.89"))))
            door.asked.size shouldBe 1
            val long = mapOf("order_number" to BoundValue("decimal", BigDecimal("12345678901234567.89")))
            send(door, 7, inputs = long).message() shouldBe
                "the step blocks: the argument order_number has more digits than a query can be given"
            door.asked.size shouldBe 1
        }
    })

private class Asked(
    private val answer: () -> QueryAnswer,
) : Door {
    val asked = mutableListOf<DoorQuery>()

    override suspend fun read(read: DoorRead): ReadResult = error("not asked")

    override suspend fun query(query: DoorQuery): QueryAnswer {
        asked += query
        return answer()
    }
}

private fun answer(
    table: Table,
    cut: Boolean = false,
) = QueryAnswer(table, cut, emptySet(), "hero_world")

private fun refuse(code: String): Nothing =
    throw AutomationException(ErrorCode.DOOR_REFUSED, "no", buildJsonObject { put("code", code) })

private fun kotlinx.serialization.json.JsonObject.text(name: String) = (getValue(name) as JsonPrimitive).content
