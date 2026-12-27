// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.core

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.BigIntVector
import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.types.pojo.ArrowType
import org.apache.arrow.vector.types.pojo.Field
import org.apache.arrow.vector.types.pojo.Schema
import org.tatrman.charon.endpoints.RedisOps
import org.tatrman.charon.endpoints.finishedValue
import org.tatrman.transfer.v1.Location
import org.tatrman.transfer.v1.MoveOptions
import org.tatrman.transfer.v1.MoveResult
import org.tatrman.transfer.v1.RedisEntry
import org.tatrman.transfer.v1.SeaweedBlob
import software.amazon.awssdk.core.ResponseInputStream
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.GetObjectResponse
import software.amazon.awssdk.services.s3.model.HeadObjectRequest
import software.amazon.awssdk.services.s3.model.HeadObjectResponse
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketException

private const val MIB = 1024L * 1024L

/** The first [bytes], and then the connection is gone. */
private class CutOff(
    bytes: ByteArray,
    private val failure: Throwable = SocketException("Connection reset"),
) : InputStream() {
    private val there = ByteArrayInputStream(bytes)

    override fun read(): Int = there.read().also { if (it < 0) throw failure }

    override fun read(
        into: ByteArray,
        offset: Int,
        length: Int,
    ): Int = there.read(into, offset, length).also { if (it < 0 && length > 0) throw failure }
}

/** What a client is told when the stored value cannot be read from its first bytes on. */
class UnreadableSourceSpec :
    StringSpec({
        val whole =
            RootAllocator().use { allocator ->
                val schema = Schema(listOf(Field.nullable("n", ArrowType.Int(64, true))))
                VectorSchemaRoot.create(schema, allocator).use { batch ->
                    batch.allocateNew()
                    repeat(1_000) { (batch.getVector(0) as BigIntVector).setSafe(it, it.toLong()) }
                    batch.rowCount = 1_000
                    finishedValue(schema, listOf(batch))
                }
            }

        val values = mutableMapOf<String, ByteArray>()
        val bodies = mutableMapOf<String, InputStream>()
        val redis = mockk<RedisOps>()
        every { redis.checkAnswers() } returns Unit
        every { redis.get(any()) } answers {
            val key = String(firstArg<ByteArray>())
            if (key.endsWith(":schema-fp")) "fp".toByteArray() else values[key]
        }
        every { redis.strlen(any()) } answers { values[String(firstArg<ByteArray>())]?.size?.toLong() ?: 0 }
        every { redis.setBoth(any(), any(), any(), any(), any()) } answers {
            values[String(firstArg<ByteArray>())] = secondArg()
        }
        val s3 = mockk<S3Client>()
        every { s3.headObject(any<HeadObjectRequest>()) } answers {
            val key = firstArg<HeadObjectRequest>().key()
            HeadObjectResponse.builder().contentLength(values.getValue(key).size.toLong()).build()
        }
        every { s3.getObject(any<GetObjectRequest>()) } answers {
            val key = firstArg<GetObjectRequest>().key()
            val value = values.getValue(key)
            ResponseInputStream(
                GetObjectResponse.builder().contentLength(value.size.toLong()).build(),
                bodies[key] ?: ByteArrayInputStream(value),
            )
        }
        val memory = MoveMemory(8 * MIB, 16 * MIB)
        val executor = CharonMoveExecutor(s3, redis, memory = memory)

        fun entry(key: String): Location = Location.newBuilder().setRedis(RedisEntry.newBuilder().setKey(key)).build()

        fun blob(key: String): Location =
            Location.newBuilder().setSeaweed(SeaweedBlob.newBuilder().setBucket("b").setKey(key)).build()

        fun move(source: Location): Either<CharonError, MoveResult> =
            executor.copy(Plan(MoveRpc.COPY, source, entry("target"), MoveOptions.getDefaultInstance()))

        fun CharonError.shouldNameTheSource() {
            shouldBeInstanceOf<CharonError.EndpointUnavailable>()
            code shouldBe "endpoint_unavailable"
            humanMessage shouldContain "source"
            humanMessage shouldContain "move not started"
            values.containsKey("target") shouldBe false
            memory.heldBytes() shouldBe 0
            memory.reservedBytes() shouldBe 0
            memory.lostBytes() shouldBe 0
        }

        fun number(value: Int) = ByteArray(4) { (value shr (8 * it)).toByte() }

        val end = number(-1)
        val unreadable =
            mapOf(
                "nothing at all" to ByteArray(0),
                "three bytes" to whole.copyOf(3),
                "only the mark of a message" to whole.copyOf(4),
                "a cut in the length" to whole.copyOf(6),
                "a cut in the schema" to whole.copyOf(40),
                "a text" to "name,amount\nfirst,1\n".toByteArray(),
                "a negative length" to number(-5) + ByteArray(60),
                "a negative length after the mark" to end + number(-5) + ByteArray(60),
                "a length far beyond the value" to end + number(1_900_000_000) + ByteArray(60),
                "a length just beyond the value" to end + number(61) + ByteArray(60),
                "noise in place of the schema" to end + number(56) + ByteArray(56) { (it * 37).toByte() },
                "zeros in place of the schema" to end + number(56) + ByteArray(56),
                "the end mark alone" to end + number(0),
            )
        for ((name, value) in unreadable) {
            for ((kind, source) in mapOf("an object" to blob("source"), "a Redis value" to entry("source"))) {
                "$kind with $name is answered as a source that cannot be read" {
                    values.clear()
                    bodies.clear()
                    values["source"] = value
                    (move(source) as Either.Left).value.shouldNameTheSource()
                    values["source"] = whole
                    move(source).shouldBeInstanceOf<Either.Right<MoveResult>>()
                }
            }
        }

        for (there in listOf(0, 3, 8, 40)) {
            "a connection that breaks after $there bytes of an object is answered the same" {
                values.clear()
                bodies.clear()
                values["source"] = whole
                bodies["source"] = CutOff(whole.copyOf(there))
                val error = (move(blob("source")) as Either.Left).value
                error.shouldNameTheSource()
                error.humanMessage shouldContain "Connection reset"
            }
        }

        "a lack of memory at the first bytes is still answered as one" {
            values.clear()
            bodies.clear()
            values["source"] = whole
            for (there in listOf(0, 40)) {
                bodies["source"] = CutOff(whole.copyOf(there), OutOfMemoryError("Java heap space"))
                (move(blob("source")) as Either.Left).value.shouldBeInstanceOf<CharonError.MemoryExhausted>()
                bodies["source"] = CutOff(whole.copyOf(there), IOException(OutOfMemoryError("Java heap space")))
                (move(blob("source")) as Either.Left).value.shouldBeInstanceOf<CharonError.MemoryExhausted>()
            }
            memory.heldBytes() shouldBe 0
            memory.reservedBytes() shouldBe 0
        }
    })
