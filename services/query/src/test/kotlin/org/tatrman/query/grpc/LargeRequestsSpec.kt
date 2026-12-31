// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.grpc

import io.grpc.BindableService
import io.grpc.CallOptions
import io.grpc.ManagedChannelBuilder
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.MethodDescriptor.Marshaller
import io.grpc.MethodDescriptor.PrototypeMarshaller
import io.grpc.ServerMethodDefinition
import io.grpc.ServerServiceDefinition
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.stub.ClientCalls
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.tatrman.plan.v1.ColumnValue
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWriteOp
import org.tatrman.plan.v1.RowWrites
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.query.cache.CompiledPlanCache
import org.tatrman.query.client.DispatcherClient
import org.tatrman.query.client.TranslatorClient
import org.tatrman.query.client.TranslatorDetectClient
import org.tatrman.query.client.TranslatorTranslateClient
import org.tatrman.query.client.ValidatorClient
import org.tatrman.query.retry.RetryPolicy
import org.tatrman.query.v1.GetStatusRequest
import org.tatrman.query.v1.QueryServiceGrpc
import org.tatrman.query.v1.QueryServiceGrpcKt
import org.tatrman.query.v1.RunRequest
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseResponse
import org.tatrman.validate.v1.ValidateResponse
import org.tatrman.worker.v1.ResultBatch
import java.io.InputStream
import java.net.InetSocketAddress
import java.time.Duration
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

private const val MEGABYTE = 1024 * 1024
private val WITHIN = 20.seconds

/** Over a real server: only there does a message come in as bytes that nobody has read. */
class LargeRequestsSpec :
    StringSpec({
        /** Room for messages of [megabytes] together. */
        fun roomFor(megabytes: Int) = LargeRequests(megabytes.toLong() * MEGABYTE * LargeRequests.TIMES_IN_HEAP)

        fun request(
            id: String,
            source: String,
        ): RunRequest =
            RunRequest
                .newBuilder()
                .setSource(source)
                .setSourceLanguage(Language.REL_NODE)
                .setSourceSchema(SchemaCode.ER)
                .setContext(PipelineContext.newBuilder().setCorrelationId(id).setUserId("writer"))
                .build()

        fun request(
            id: String,
            size: Int = 4 * MEGABYTE,
        ) = request(id, "x".repeat(size))

        "one that finds no room is refused before it is read, and is read when it comes again" {
            val service = Waiting()
            // Two of four megabytes fit, a third one does not.
            LargeDoor(roomFor(9), service).use { door ->
                coroutineScope {
                    val first = async { door.ask(request("first")) }
                    val second = async { door.ask(request("second")) }
                    eventually(WITHIN) { service.waiting.keys shouldBe setOf("first", "second") }

                    door.ask(request("third")) shouldBe "refused third of writer, 0 letters"
                    door.read.filter { it > MEGABYTE }.size shouldBe 2

                    service.waiting.getValue("first").complete(Unit)
                    first.await() shouldBe "answered first of writer, ${4 * MEGABYTE} letters"
                    val again = async { door.ask(request("third")) }
                    eventually(WITHIN) { service.waiting.keys shouldBe setOf("second", "third") }
                    listOf("second", "third").forEach { service.waiting.getValue(it).complete(Unit) }
                    second.await() shouldBe "answered second of writer, ${4 * MEGABYTE} letters"
                    again.await() shouldBe "answered third of writer, ${4 * MEGABYTE} letters"
                }
                eventually(WITHIN) { door.large.inUse shouldBe 0 }
            }
        }

        "what a request took is given back however it ends" {
            val ends =
                mapOf<String, suspend (Waiting, LargeDoor, Job) -> Unit>(
                    "an answer" to { service, _, _ -> service.waiting.getValue("one").complete(Unit) },
                    "an error" to { service, _, _ ->
                        service.waiting.getValue("one").completeExceptionally(IllegalStateException("broken"))
                    },
                    "a cancel" to { _, _, asked -> asked.cancelAndJoin() },
                    "a caller that is gone" to { _, door, _ -> door.leave() },
                )
            for ((what, end) in ends) {
                withClue(what) {
                    val service = Waiting()
                    LargeDoor(roomFor(9), service).use { door ->
                        supervisorScope {
                            val asked = async { door.ask(request("one")) }
                            eventually(WITHIN) { service.waiting.keys shouldBe setOf("one") }
                            (door.large.inUse > 4L * MEGABYTE * LargeRequests.TIMES_IN_HEAP) shouldBe true
                            end(service, door, asked)
                            eventually(WITHIN) { door.large.inUse shouldBe 0 }
                            service.waiting.keys.shouldBeEmpty()
                        }
                    }
                }
            }
        }

        "while the work goes on, a caller that is gone gives nothing back" {
            val service = Waiting(stubborn = true)
            LargeDoor(roomFor(9), service).use { door ->
                supervisorScope {
                    val asked = async { door.ask(request("one")) }
                    eventually(WITHIN) { service.waiting.keys shouldBe setOf("one") }
                    val held = door.large.inUse
                    (held > 0) shouldBe true
                    asked.cancelAndJoin()
                    eventually(WITHIN) { service.left.get() shouldBe 1 }
                    door.large.inUse shouldBe held
                    service.waiting.getValue("one").complete(Unit)
                    eventually(WITHIN) { door.large.inUse shouldBe 0 }
                }
            }
        }

        "a call that is over before its message is read takes nothing, and its message is not read" {
            val large = roomFor(9)
            val call = large.newServerStreamTracer("Run", Metadata()) as LargeRequests.Call
            call.streamClosed(Status.CANCELLED)
            call.takes(MEGABYTE) shouldBe false
            large.inUse shouldBe 0
        }

        "a message that cannot be read gives back what it took" {
            LargeDoor(roomFor(9), Waiting()).use { door ->
                // Field 1 has more bytes than there are.
                val broken = byteArrayOf(0x0a, -1, -1, -1, 0x7f) + ByteArray(MEGABYTE)
                shouldThrow<StatusRuntimeException> { door.send(broken) }
                door.read shouldContainExactly listOf(broken.size)
                eventually(WITHIN) { door.large.inUse shouldBe 0 }
            }
        }

        "one that needs more than there is for all is taken when no other is there" {
            val service = Waiting()
            LargeDoor(roomFor(3), service).use { door ->
                coroutineScope {
                    val alone = async { door.ask(request("alone")) }
                    eventually(WITHIN) { service.waiting.keys shouldBe setOf("alone") }
                    door.ask(request("beside", MEGABYTE)) shouldBe "refused beside of writer, 0 letters"
                    service.waiting.getValue("alone").complete(Unit)
                    alone.await() shouldBe "answered alone of writer, ${4 * MEGABYTE} letters"
                }
            }
        }

        "a small one asks for no room, however many large ones are there" {
            val service = Waiting()
            LargeDoor(roomFor(3), service).use { door ->
                coroutineScope {
                    val large = async { door.ask(request("large")) }
                    eventually(WITHIN) { service.waiting.keys shouldBe setOf("large") }
                    val held = door.large.inUse
                    val size = LargeRequests.LARGE - 100
                    val small = async { door.ask(request("small", size)) }
                    eventually(WITHIN) { service.waiting.keys shouldBe setOf("large", "small") }
                    door.large.inUse shouldBe held
                    listOf("small", "large").forEach { service.waiting.getValue(it).complete(Unit) }
                    small.await() shouldBe "answered small of writer, $size letters"
                    large.await() shouldBe "answered large of writer, ${4 * MEGABYTE} letters"
                }
            }
        }

        /** A write whose message has more than [megabytes]. */
        fun write(
            step: String,
            megabytes: Int = 4,
        ): RunRequest {
            val row =
                RowWrite
                    .newBuilder()
                    .setOp(RowWriteOp.INSERT)
                    .setTarget(
                        QualifiedName
                            .newBuilder()
                            .setSchemaCode(SchemaCode.ER)
                            .setNamespace("entity")
                            .setName("orders"),
                    ).addValues(
                        ColumnValue
                            .newBuilder()
                            .setName("step")
                            .setValue(Expression.newBuilder().setLiteral(Literal.newBuilder().setStringValue(step))),
                    ).addValues(
                        ColumnValue
                            .newBuilder()
                            .setName("note")
                            .setValue(
                                Expression
                                    .newBuilder()
                                    .setLiteral(Literal.newBuilder().setStringValue("x".repeat(megabytes * MEGABYTE))),
                            ),
                    )
            val plan = PlanNode.newBuilder().setRowWrites(RowWrites.newBuilder().addRows(row)).build()
            return request(step, plan.toByteArray().toString(Charsets.ISO_8859_1))
        }

        "a write that is refused has gone nowhere, and goes on once when it comes again" {
            val steps = Steps()
            LargeDoor(roomFor(5), steps.service).use { door ->
                val noRoom =
                    "query_unavailable: the query service is busy with other large requests and has no room for this " +
                        "one now; nothing has run"
                coroutineScope {
                    val first = async { door.run(write("first")) }
                    eventually(WITHIN) { steps.dispatched shouldContainExactly listOf("first") }
                    val before = steps.asked.get()

                    val refused = door.run(write("second"))
                    refused.messagesList.map { "${it.code}: ${it.humanMessage}" } shouldBe listOf(noRoom)
                    refused.context.correlationId shouldBe "second"
                    refused.isLast shouldBe true
                    door
                        .compile(write("second"))
                        .messagesList
                        .map { "${it.code}: ${it.humanMessage}" } shouldBe listOf(noRoom)
                    steps.asked.get() shouldBe before
                    steps.dispatched shouldContainExactly listOf("first")
                    door.status().ready shouldBe true

                    steps.goOn.complete(Unit)
                    first.await().batchRowCount shouldBe 1
                }
                eventually(WITHIN) { door.large.inUse shouldBe 0 }
                door.run(write("second")).batchRowCount shouldBe 1
                steps.dispatched shouldContainExactly listOf("first", "second")
                door.compile(write("second")).plan.nodeCase shouldBe PlanNode.NodeCase.ROW_WRITES
                eventually(WITHIN) { door.large.inUse shouldBe 0 }
            }
        }
    })

/** Answers a call when it is told to. */
private class Waiting(
    /** Whether the work goes on when the call is cancelled. */
    private val stubborn: Boolean = false,
) : QueryServiceGrpcKt.QueryServiceCoroutineImplBase() {
    val waiting: MutableMap<String, CompletableDeferred<Unit>> = Collections.synchronizedMap(mutableMapOf())

    /** The calls that were cancelled. */
    val left = AtomicInteger()

    override fun run(request: RunRequest): Flow<ResultBatch> =
        flow {
            val id = request.context.correlationId
            val refused = LargeRequests.refused
            if (!refused) LargeRequests.during { waits(id) }
            val said = if (refused) "refused" else "answered"
            val text = "$said $id of ${request.context.userId}, ${request.source.length} letters"
            emit(ResultBatch.newBuilder().setContext(PipelineContext.newBuilder().setSessionId(text)).build())
        }

    private suspend fun waits(id: String) {
        val told = CompletableDeferred<Unit>()
        waiting[id] = told
        try {
            try {
                told.await()
            } catch (e: CancellationException) {
                left.incrementAndGet()
                if (stubborn) withContext(NonCancellable) { told.await() }
                throw e
            }
        } finally {
            waiting.remove(id)
        }
    }
}

/** The real service, whose neighbours take a plan as it is; dispatch answers when it is told to. */
private class Steps {
    /** How often translate and validate were asked. */
    val asked = AtomicInteger()

    /** The step of each write that went on to dispatch. */
    val dispatched: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val goOn = CompletableDeferred<Unit>()

    val service =
        QueryServiceImpl(
            TranslatorClient { r ->
                asked.incrementAndGet()
                val plan = PlanNode.parseFrom(r.source.toByteArray(Charsets.ISO_8859_1))
                ParseResponse
                    .newBuilder()
                    .setPlan(plan)
                    .setContext(r.context)
                    .build()
            },
            TranslatorDetectClient { error("a write is not SQL") },
            TranslatorTranslateClient { error("a write is not SQL") },
            ValidatorClient { r ->
                asked.incrementAndGet()
                ValidateResponse
                    .newBuilder()
                    .setPlan(r.plan)
                    .setContext(r.context)
                    .build()
            },
            DispatcherClient { r ->
                flow {
                    dispatched +=
                        r.plan.rowWrites
                            .getRows(0)
                            .getValues(0)
                            .value.literal.stringValue
                    goOn.await()
                    emit(
                        ResultBatch
                            .newBuilder()
                            .setBatchRowCount(1)
                            .setIsFirst(true)
                            .setIsLast(true)
                            .build(),
                    )
                }
            },
            CompiledPlanCache(10, Duration.ofMinutes(1)),
            RetryPolicy(maxAttempts = 1),
            rowWritesPrincipals = setOf("writer"),
        )
}

/** [service] on a port, behind [large], and a caller. */
private class LargeDoor(
    val large: LargeRequests,
    service: BindableService,
) : AutoCloseable {
    /** The size of each message to `Run` that was read. */
    val read: MutableList<Int> = Collections.synchronizedList(mutableListOf())

    private val server =
        large
            .serve(
                NettyServerBuilder.forAddress(InetSocketAddress("127.0.0.1", 0)).maxInboundMessageSize(32 * MEGABYTE),
                counted(service.bindService()),
            ).build()
            .start()
    private val channel =
        ManagedChannelBuilder
            .forAddress("127.0.0.1", server.port)
            .maxInboundMessageSize(32 * MEGABYTE)
            .usePlaintext()
            .build()
    private val stub = QueryServiceGrpcKt.QueryServiceCoroutineStub(channel)

    suspend fun run(request: RunRequest): ResultBatch =
        withTimeoutOrNull(WITHIN * 2) { stub.run(request).single() } ?: error("no answer")

    suspend fun ask(request: RunRequest): String = run(request).context.sessionId

    suspend fun compile(request: RunRequest) = stub.compile(request)

    suspend fun status() = stub.getStatus(GetStatusRequest.getDefaultInstance())

    /** The caller's connection breaks. */
    fun leave() {
        channel.shutdownNow()
    }

    /** Sends [bytes] as the message of a `Run`. */
    fun send(bytes: ByteArray): List<ResultBatch> {
        val run = QueryServiceGrpc.getRunMethod()
        val raw =
            object : Marshaller<ByteArray> {
                override fun stream(value: ByteArray): InputStream = value.inputStream()

                override fun parse(stream: InputStream): ByteArray = stream.readBytes()
            }
        val method: MethodDescriptor<ByteArray, ResultBatch> = run.toBuilder(raw, run.responseMarshaller).build()
        return ClientCalls
            .blockingServerStreamingCall(channel, method, CallOptions.DEFAULT, bytes)
            .asSequence()
            .toList()
    }

    /** [service], whose `Run` says what it is given to read. */
    private fun counted(service: ServerServiceDefinition): ServerServiceDefinition {
        val run = QueryServiceGrpc.getRunMethod().fullMethodName
        val builder = ServerServiceDefinition.builder(service.serviceDescriptor.name)
        service.methods.forEach { method ->
            @Suppress("UNCHECKED_CAST")
            if (method.methodDescriptor.fullMethodName == run) {
                builder.addMethod(counted(method as ServerMethodDefinition<RunRequest, ResultBatch>))
            } else {
                builder.addMethod(method)
            }
        }
        return builder.build()
    }

    @JvmName("countedRun")
    private fun counted(
        run: ServerMethodDefinition<RunRequest, ResultBatch>,
    ): ServerMethodDefinition<RunRequest, ResultBatch> {
        val reader = run.methodDescriptor.requestMarshaller as PrototypeMarshaller<RunRequest>
        val counting =
            object : PrototypeMarshaller<RunRequest>, Marshaller<RunRequest> by reader {
                override fun getMessagePrototype(): RunRequest = reader.messagePrototype!!

                override fun getMessageClass(): Class<RunRequest> = reader.messageClass

                override fun parse(stream: InputStream): RunRequest {
                    read += stream.available()
                    return reader.parse(stream)
                }
            }
        val method = run.methodDescriptor.toBuilder(counting, run.methodDescriptor.responseMarshaller).build()
        return ServerMethodDefinition.create(method, run.serverCallHandler)
    }

    override fun close() {
        channel.shutdownNow()
        server.shutdownNow()
    }
}
