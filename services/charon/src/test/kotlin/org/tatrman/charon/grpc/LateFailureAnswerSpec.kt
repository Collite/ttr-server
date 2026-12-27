// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.grpc

import io.grpc.BindableService
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.RedisCommandTimeoutException
import io.lettuce.core.RedisException
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.BigIntVector
import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.ipc.ArrowStreamWriter
import org.apache.arrow.vector.types.pojo.ArrowType
import org.apache.arrow.vector.types.pojo.Field
import org.apache.arrow.vector.types.pojo.FieldType
import org.apache.arrow.vector.types.pojo.Schema
import org.tatrman.charon.core.CharonMoveExecutor
import org.tatrman.charon.core.ConnectionRegistry
import org.tatrman.charon.core.HikariConnectionProvider
import org.tatrman.charon.core.MovePlanner
import org.tatrman.charon.core.WorkerGateway
import org.tatrman.charon.core.WorkerGatewayFactory
import org.tatrman.charon.endpoints.FixtureMetisWorker
import org.tatrman.charon.endpoints.H2TestSupport
import org.tatrman.charon.endpoints.MetisWorkerGateway
import org.tatrman.charon.endpoints.PolarsWorkerGateway
import org.tatrman.charon.endpoints.RedisOps
import org.tatrman.charon.endpoints.startInProcess
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.metis.v1.ArrowChunk
import org.tatrman.metis.v1.ImportResult
import org.tatrman.metis.v1.MetisServiceGrpcKt
import org.tatrman.transfer.v1.CharonServiceGrpc
import org.tatrman.transfer.v1.CopyRequest
import org.tatrman.transfer.v1.DbTable
import org.tatrman.transfer.v1.Location
import org.tatrman.transfer.v1.RedisEntry
import org.tatrman.transfer.v1.SeaweedBlob
import org.tatrman.transfer.v1.WorkerKind
import org.tatrman.transfer.v1.WorkerSessionDf
import org.tatrman.worker.v1.ImportChunk
import org.tatrman.worker.v1.ImportDataFrameResult
import org.tatrman.worker.v1.WorkerServiceGrpcKt
import software.amazon.awssdk.core.ResponseInputStream
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.CopyObjectRequest
import software.amazon.awssdk.services.s3.model.CopyObjectResponse
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest
import software.amazon.awssdk.services.s3.model.DeleteObjectResponse
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.GetObjectResponse
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.PutObjectResponse
import software.amazon.awssdk.services.s3.model.S3Exception
import software.amazon.awssdk.services.s3.model.TaggingDirective
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * What a client is told when a write into object storage, Redis or a worker fails late, against what is stored. The
 * answer says "not started" only when nothing is stored, and "refused" only when the target itself has said so.
 */
class LateFailureAnswerSpec :
    StringSpec({
        // Each target does its work first and then fails with what is entered here, or refuses beforehand.
        val lost = mutableMapOf<String, Throwable>()
        val refused = mutableMapOf<String, Throwable>()

        fun <T> step(
            name: String,
            work: () -> T,
        ): T {
            refused[name]?.let { throw it }
            val result = work()
            lost[name]?.let { throw it }
            return result
        }

        val connectionLost = SdkClientException.create("connection reset")
        val forbidden =
            S3Exception
                .builder()
                .statusCode(403)
                .message("access denied")
                .numAttempts(1)
                .build()

        val objects = mutableMapOf<String, ByteArray>()
        val copyTags = mutableMapOf<String, String?>()
        val s3 = mockk<S3Client>()
        every { s3.getObject(any<GetObjectRequest>()) } answers {
            val key = firstArg<GetObjectRequest>().key()
            step("get") {
                ResponseInputStream(GetObjectResponse.builder().build(), ByteArrayInputStream(objects.getValue(key)))
            }
        }
        every { s3.putObject(any<PutObjectRequest>(), any<RequestBody>()) } answers {
            val bytes = secondArg<RequestBody>().contentStreamProvider().newStream().use { it.readBytes() }
            val key = firstArg<PutObjectRequest>().key()
            step("put") { objects[key] = bytes }
            PutObjectResponse.builder().build()
        }
        every { s3.copyObject(any<CopyObjectRequest>()) } answers {
            val request = firstArg<CopyObjectRequest>()
            step("copy") {
                objects[request.destinationKey()] = objects.getValue(request.sourceKey())
                // Without the directive the store takes the tags of the source and ignores these.
                val replaces = request.taggingDirective() == TaggingDirective.REPLACE
                copyTags[request.destinationKey()] = if (replaces) request.tagging() else null
            }
            CopyObjectResponse.builder().build()
        }
        every { s3.deleteObject(any<DeleteObjectRequest>()) } answers {
            val key = firstArg<DeleteObjectRequest>().key()
            step("delete") { objects.remove(key) }
            DeleteObjectResponse.builder().build()
        }

        val redis = MemoryRedis(::step)
        val timeout = RedisCommandTimeoutException("no answer")

        var worker: WorkerGateway? = null
        val database = HikariConnectionProvider()
        val gone = H2TestSupport.handle("gone").copy(jdbcUrl = "jdbc:postgresql://127.0.0.1:1/nowhere")

        val here = H2TestSupport.handle("here")

        fun blob(
            key: String,
            tag: String = "",
        ): Location =
            Location
                .newBuilder()
                .setSeaweed(
                    SeaweedBlob
                        .newBuilder()
                        .setBucket("b")
                        .setKey(key)
                        .setRetentionTag(tag),
                ).build()

        fun entry(): Location = Location.newBuilder().setRedis(RedisEntry.newBuilder().setKey("k")).build()

        fun frame(kind: WorkerKind): Location =
            Location
                .newBuilder()
                .setWorkerDf(
                    WorkerSessionDf
                        .newBuilder()
                        .setWorkerKind(kind)
                        .setSessionId("s")
                        .setDfName("df"),
                ).build()

        fun table(
            connection: String = "gone",
            name: String = "t",
        ): Location =
            Location
                .newBuilder()
                .setDbTable(
                    DbTable
                        .newBuilder()
                        .setConnectionId(connection)
                        .setSchema("public")
                        .setTable(name),
                ).build()

        var said = ""

        /** The row count, or the gRPC status with the codes of the response messages. */
        fun move(
            target: Location,
            source: Location = blob("source"),
        ): String {
            val factory =
                object : WorkerGatewayFactory {
                    override fun forKind(kind: WorkerKind): WorkerGateway? = worker
                }
            val executor =
                CharonMoveExecutor(
                    s3Client = s3,
                    redisOps = redis,
                    connectionRegistry = ConnectionRegistry.of(listOf(gone, here)),
                    dbProvider = database,
                    workerGatewayFactory = factory,
                )
            val server =
                InProcessServerBuilder
                    .forName("late-failure-answer")
                    .addService(CharonServiceImpl(planner = MovePlanner(), executor = executor))
                    .build()
                    .start()
            val channel = InProcessChannelBuilder.forName("late-failure-answer").build()
            try {
                val request =
                    CopyRequest
                        .newBuilder()
                        .setSource(source)
                        .setTarget(target)
                        .build()
                return "rows ${CharonServiceGrpc.newBlockingStub(channel).copy(request).rowCount}"
            } catch (e: StatusRuntimeException) {
                said = e.status.description.orEmpty()
                val messages = e.trailers?.getAll(RESPONSE_MESSAGES_TRAILER_KEY)
                val codes = messages?.map { ResponseMessage.parseFrom(it).code }
                return "${e.status.code} ${codes.orEmpty()}"
            } finally {
                channel.shutdownNow()
                server.shutdownNow().awaitTermination()
            }
        }

        fun withWorker(
            service: BindableService,
            gateway: (io.grpc.ManagedChannel) -> WorkerGateway,
            test: () -> Unit,
        ) {
            val (server, channel) = startInProcess("late-worker-${System.nanoTime()}", service)
            worker = gateway(channel)
            try {
                test()
            } finally {
                channel.shutdownNow()
                server.shutdownNow()
            }
        }

        val polars = { c: io.grpc.ManagedChannel ->
            PolarsWorkerGateway(WorkerServiceGrpcKt.WorkerServiceCoroutineStub(c))
        }
        val metis = { c: io.grpc.ManagedChannel ->
            MetisWorkerGateway(MetisServiceGrpcKt.MetisServiceCoroutineStub(c))
        }

        beforeTest {
            lost.clear()
            refused.clear()
            objects.clear()
            objects["source"] = arrowStream(1, 2)
            redis.values.clear()
            worker = null
            said = ""
        }
        afterSpec { database.close() }

        val unknown = "UNKNOWN [commit_outcome_unknown]"
        val writeRefused = "FAILED_PRECONDITION [write_refused]"
        val unavailable = "UNAVAILABLE [endpoint_unavailable]"

        "object storage: a temporary object that cannot be deleted does not take the answer away" {
            refused["delete"] = connectionLost
            move(blob("t")) shouldBe "rows 2"
            objects.keys.count { it == "t" } shouldBe 1
        }

        "object storage: memory that runs out in the clean-up does not hide that the object is stored" {
            refused["delete"] = OutOfMemoryError("Java heap space")
            move(blob("t")) shouldBe "rows 2"
            objects.keys.count { it == "t" } shouldBe 1
        }

        "object storage: memory that runs out in the clean-up after a copy without an answer leaves it unknown" {
            lost["copy"] = connectionLost
            refused["delete"] = OutOfMemoryError("Java heap space")
            move(blob("t")) shouldBe unknown
            objects.keys.count { it == "t" } shouldBe 1
        }

        "object storage: the object and its retention tag appear in one step" {
            move(blob("t", tag = "30 d+a=b")) shouldBe "rows 2"
            copyTags["t"] shouldBe "retention=30%20d%2Ba%3Db"
            move(blob("u")) shouldBe "rows 2"
            copyTags["u"] shouldBe null
        }

        "object storage: a copy whose answer is lost is unknown, and leaves no temporary object" {
            lost["copy"] = connectionLost
            move(blob("t")) shouldBe unknown
            objects.keys shouldBe setOf("source", "t")
        }

        "object storage: a copy that the store refuses is refused" {
            refused["copy"] = forbidden
            move(blob("t")) shouldBe writeRefused
            objects.keys shouldBe setOf("source")
        }

        "object storage: a store that is gone is unavailable, also when the clean-up fails" {
            refused["put"] = connectionLost
            refused["delete"] = connectionLost
            move(blob("t")) shouldBe unavailable
            objects.keys shouldBe setOf("source")
        }

        "redis: a write whose answer is lost is unknown" {
            lost["set k"] = timeout
            move(entry()) shouldBe unknown
            redis.values.keys shouldBe setOf("k", "k:schema-fp")
        }

        "memory that runs out after a write was sent does not turn into nothing written" {
            lost["set k"] = RedisException(OutOfMemoryError("Java heap space"))
            move(entry()) shouldBe unknown
            redis.values.keys shouldBe setOf("k", "k:schema-fp")
            lost["copy"] = SdkClientException.create("no answer", OutOfMemoryError("Java heap space"))
            move(blob("t")) shouldBe unknown
            objects.keys shouldBe setOf("source", "t")
        }

        "redis: a write that is lost on its way is unknown, and the older value stays" {
            redis.values["k"] = byteArrayOf(7)
            refused["set k"] = timeout
            move(entry()) shouldBe unknown
            redis.values["k"] shouldBe byteArrayOf(7)
        }

        "redis: a value that Redis refuses is refused, and the older value stays" {
            redis.values["k"] = byteArrayOf(7)
            refused["set k"] = RedisCommandExecutionException("OOM command not allowed")
            move(entry()) shouldBe writeRefused
            redis.values["k"] shouldBe byteArrayOf(7)
        }

        "redis: a move that fails before Redis is asked leaves the older value" {
            redis.values["k"] = byteArrayOf(7)
            objects["source"] = arrowStream(1, 2).let { it.copyOf(it.size * 3 / 4) }
            move(entry()) shouldBe unavailable
            redis.values["k"] shouldBe byteArrayOf(7)
        }

        "worker: a frame that is stored, with the answer lost, is unknown" {
            val frames = mutableListOf<String>()
            withWorker(StoresThenFails(frames, Status.UNAVAILABLE), polars) {
                move(frame(WorkerKind.POLARS)) shouldBe unknown
            }
            withWorker(MetisStoresThenFails(frames, Status.INTERNAL), metis) {
                move(frame(WorkerKind.METIS)) shouldBe unknown
            }
            frames shouldBe listOf("df", "df")
        }

        "worker: a frame that the worker refuses is refused" {
            val refusal = Status.FAILED_PRECONDITION.withDescription("schema fingerprint mismatch")
            withWorker(StoresThenFails(null, refusal), polars) {
                move(frame(WorkerKind.POLARS)) shouldBe writeRefused
            }
            withWorker(MetisStoresThenFails(null, Status.INVALID_ARGUMENT), metis) {
                move(frame(WorkerKind.METIS)) shouldBe writeRefused
            }
        }

        "worker: a worker that is not there is unavailable" {
            val channel = InProcessChannelBuilder.forName("nobody-${System.nanoTime()}").build()
            try {
                worker = polars(channel)
                move(frame(WorkerKind.POLARS)) shouldBe unavailable
                worker = metis(channel)
                move(frame(WorkerKind.METIS)) shouldBe unavailable
            } finally {
                channel.shutdownNow()
            }
        }

        "source: a worker that is not there while it is read is unavailable, never unknown" {
            val channel = InProcessChannelBuilder.forName("nobody-${System.nanoTime()}").build()
            try {
                worker = metis(channel)
                move(blob("t"), source = frame(WorkerKind.METIS)) shouldBe unavailable
            } finally {
                channel.shutdownNow()
            }
            objects.keys shouldBe setOf("source")
        }

        "source: a database that cannot be reached is unavailable" {
            move(blob("t"), source = table()) shouldBe unavailable
            objects.keys shouldBe setOf("source")
        }

        "source: errors with a code of their own keep it" {
            move(blob("t"), source = table("here", name = " ")) shouldBe "INVALID_ARGUMENT [invalid_identifier]"
            withWorker(FixtureMetisWorker(), metis) {
                move(blob("t"), source = frame(WorkerKind.METIS)) shouldBe "NOT_FOUND [source_not_found]"
            }
        }

        "source: a store that cannot be reached is unavailable" {
            refused["get"] = connectionLost
            move(entry()) shouldBe unavailable
            redis.values.keys.shouldBeEmpty()
        }

        "the message for an unknown outcome does not claim that no answer came" {
            lost["copy"] = connectionLost
            move(blob("t"))
            said shouldNotContain "no answer"
            said shouldContain "may be stored"
        }
    })

/** Keeps what is set, and lets [step] fail before or after it. */
private class MemoryRedis(
    private val step: (String, () -> Any?) -> Any?,
) : RedisOps {
    val values = mutableMapOf<String, ByteArray>()

    override fun get(key: ByteArray): ByteArray? = values[String(key)]

    override fun setBoth(
        key: ByteArray,
        value: ByteArray,
        otherKey: ByteArray,
        otherValue: ByteArray,
        ttlSeconds: Long?,
    ) {
        step("set ${String(key)}") {
            values[String(key)] = value
            values[String(otherKey)] = otherValue
        }
    }

    override fun del(vararg keys: ByteArray): Long {
        keys.forEach { values.remove(String(it)) }
        return keys.size.toLong()
    }

    override fun exists(vararg keys: ByteArray): Long = keys.count { String(it) in values }.toLong()

    override fun strlen(key: ByteArray): Long = values[String(key)]?.size?.toLong() ?: 0L

    override fun pttl(key: ByteArray): Long = -1L
}

/** Takes the whole frame, stores its name in [frames] unless that is null, and ends the call with [status]. */
private class StoresThenFails(
    private val frames: MutableList<String>?,
    private val status: Status,
) : WorkerServiceGrpcKt.WorkerServiceCoroutineImplBase() {
    override suspend fun importDataFrame(requests: Flow<ImportChunk>): ImportDataFrameResult {
        val name =
            requests
                .toList()
                .first()
                .header.dfName
        frames?.add(name)
        throw StatusException(status)
    }
}

/** The same as [StoresThenFails], for the other worker protocol. */
private class MetisStoresThenFails(
    private val frames: MutableList<String>?,
    private val status: Status,
) : MetisServiceGrpcKt.MetisServiceCoroutineImplBase() {
    override suspend fun importDataFrame(requests: Flow<ArrowChunk>): ImportResult {
        val name =
            requests
                .toList()
                .first()
                .header.dfName
        frames?.add(name)
        throw StatusException(status)
    }
}

/** One Arrow stream with one batch for each of [ids]. */
private fun arrowStream(vararg ids: Long): ByteArray {
    val schema = Schema(listOf(Field("id", FieldType.notNullable(ArrowType.Int(64, true)), null)))
    val out = ByteArrayOutputStream()
    RootAllocator().use { allocator ->
        VectorSchemaRoot.create(schema, allocator).use { root ->
            ArrowStreamWriter(root, null, out).use { writer ->
                writer.start()
                ids.forEach { id ->
                    (root.getVector("id") as BigIntVector).setSafe(0, id)
                    root.rowCount = 1
                    writer.writeBatch()
                }
                writer.end()
            }
        }
    }
    return out.toByteArray()
}
