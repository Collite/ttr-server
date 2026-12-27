// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.grpc

import com.sun.net.httpserver.HttpServer
import io.grpc.StatusRuntimeException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.mockk
import org.tatrman.charon.core.CharonMoveExecutor
import org.tatrman.charon.core.MovePlanner
import org.tatrman.charon.endpoints.RedisOps
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.transfer.v1.CharonServiceGrpc
import org.tatrman.transfer.v1.CopyRequest
import org.tatrman.transfer.v1.DescribeRequest
import org.tatrman.transfer.v1.EvictRequest
import org.tatrman.transfer.v1.Location
import org.tatrman.transfer.v1.SeaweedBlob
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider
import software.amazon.awssdk.core.retry.RetryPolicy
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * What a client is told when it asks for an object, or for its removal, and the store refuses or fails. "Does not exist"
 * and "nothing was there" are kept for a store that has said so. The S3 client is the real one, the store a stand-in.
 */
class StoreRefusalAnswerSpec :
    StringSpec({
        val objects = ConcurrentHashMap.newKeySet<String>()

        /** The status for a request, by "METHOD" or "METHOD key"; without an entry the store does its work. */
        val answers = ConcurrentHashMap<String, Int>()

        /** How many objects the store tells at once; more are told when asked again, as "LIST2". */
        var pageSize = 1000
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/b") { call ->
            call.use {
                call.requestBody.readAllBytes()
                val key =
                    call.requestURI.path
                        .removePrefix("/b")
                        .removePrefix("/")
                val after =
                    Regex("continuation-token=([^&]*)")
                        .find(call.requestURI.query.orEmpty())
                        ?.groupValues
                        ?.get(1)
                val method =
                    when {
                        key.isNotEmpty() -> call.requestMethod
                        after == null -> "LIST"
                        else -> "LIST2"
                    }
                val status = answers["$method $key"] ?: answers[method]
                when {
                    status == CUT -> Unit // closed without an answer
                    status != null -> call.sendResponseHeaders(status, -1)
                    method == "HEAD" -> {
                        call.responseHeaders["Content-Length"] = "0"
                        call.sendResponseHeaders(if (key in objects) 200 else 404, -1)
                    }
                    method == "DELETE" -> {
                        objects -= key
                        call.sendResponseHeaders(204, -1)
                    }
                    else -> {
                        val rest = objects.sorted().filter { after == null || it > after }
                        val page = rest.take(pageSize)
                        val found = page.joinToString("") { "<Contents><Key>$it</Key></Contents>" }
                        val more =
                            if (rest.size > pageSize) {
                                "<IsTruncated>true</IsTruncated><NextContinuationToken>${page.last()}</NextContinuationToken>"
                            } else {
                                ""
                            }
                        val body = "<ListBucketResult>$more$found</ListBucketResult>".toByteArray()
                        call.sendResponseHeaders(200, body.size.toLong())
                        call.responseBody.write(body)
                    }
                }
            }
        }
        server.start()

        fun client(port: Int): S3Client =
            S3Client
                .builder()
                .region(Region.US_EAST_1)
                .endpointOverride(URI.create("http://127.0.0.1:$port"))
                .forcePathStyle(true)
                .credentialsProvider(AnonymousCredentialsProvider.create())
                .overrideConfiguration { it.retryPolicy(RetryPolicy.none()) }
                .build()
        val s3 = client(server.address.port)

        beforeTest {
            answers.clear()
            objects.clear()
            pageSize = 1000
        }
        afterSpec {
            s3.close()
            server.stop(0)
        }

        var said = ""

        fun ask(
            store: S3Client = s3,
            call: (CharonServiceGrpc.CharonServiceBlockingStub) -> String,
        ): String {
            val name = "store-refusal-answer"
            val service = CharonServiceImpl(MovePlanner(), CharonMoveExecutor(store, mockk<RedisOps>()))
            val grpc =
                InProcessServerBuilder
                    .forName(name)
                    .addService(service)
                    .build()
                    .start()
            val channel = InProcessChannelBuilder.forName(name).build()
            try {
                said = ""
                return call(CharonServiceGrpc.newBlockingStub(channel))
            } catch (e: StatusRuntimeException) {
                said = e.status.description.orEmpty()
                val messages = e.trailers?.getAll(RESPONSE_MESSAGES_TRAILER_KEY)
                return "${e.status.code} ${messages?.map { ResponseMessage.parseFrom(it).code }.orEmpty()}"
            } finally {
                channel.shutdownNow()
                grpc.shutdownNow().awaitTermination()
            }
        }

        fun at(key: String): Location =
            Location.newBuilder().setSeaweed(SeaweedBlob.newBuilder().setBucket("b").setKey(key)).build()

        fun describe(
            key: String = "k",
            store: S3Client = s3,
        ) = ask(store) { "exists ${it.describe(DescribeRequest.newBuilder().setLocation(at(key)).build()).exists}" }

        fun evict(
            key: String = "k",
            store: S3Client = s3,
        ) = ask(store) { "existed ${it.evict(EvictRequest.newBuilder().setLocation(at(key)).build()).existed}" }

        fun copyOntoItself(
            key: String = "k",
            store: S3Client = s3,
        ) = ask(store) {
            val request = CopyRequest.newBuilder().setSource(at(key)).setTarget(at(key))
            "rows ${it.copy(request.build()).rowCount}"
        }

        "Describe: there, and not there when the store says so" {
            objects += "k"
            describe() shouldBe "exists true"
            describe("other") shouldBe "exists false"
        }

        "Describe: a refusal is told as a refusal, not as an object that does not exist" {
            objects += "k"
            listOf(400, 401, 403).forEach { status ->
                answers["HEAD"] = status
                withClue(status) { describe() shouldBe "FAILED_PRECONDITION [store_refused]" }
            }
            said shouldContain "b/k"
            said shouldContain "403"
            said shouldContain "not known whether it exists"
        }

        "Describe: a store that fails, is busy or cuts the line has not said that nothing is there" {
            objects += "k"
            listOf(408, 429, 500, 503, CUT).forEach { status ->
                answers["HEAD"] = status
                withClue(status) { describe() shouldBe "UNAVAILABLE [endpoint_unavailable]" }
            }
        }

        "Describe and Evict: a store that cannot be reached" {
            client(1).use { nowhere ->
                describe(store = nowhere) shouldBe "UNAVAILABLE [endpoint_unavailable]"
                evict(store = nowhere) shouldBe "UNAVAILABLE [endpoint_unavailable]"
                evict("run/", nowhere) shouldBe "UNAVAILABLE [endpoint_unavailable]"
            }
        }

        "Evict: removes the object, and can be repeated" {
            objects += "k"
            evict() shouldBe "existed true"
            objects.shouldBeEmpty()
            evict() shouldBe "existed false"
        }

        "Evict: the store refuses the look or the removal; the object stays, and the answer says so" {
            listOf("HEAD", "DELETE").forEach { method ->
                objects += "k"
                answers.clear()
                answers[method] = 403
                withClue(method) {
                    evict() shouldBe "FAILED_PRECONDITION [store_refused]"
                    said shouldContain "b/k"
                    said shouldContain "not deleted"
                    objects shouldContainExactly setOf("k")
                }
            }
        }

        "Evict: the store fails; the object may be there still, and a repeat is safe" {
            objects += "k"
            listOf(500, 503, CUT).forEach { status ->
                answers["DELETE"] = status
                withClue(status) { evict() shouldBe "UNAVAILABLE [endpoint_unavailable]" }
            }
            answers.clear()
            evict() shouldBe "existed true"
        }

        "Evict of a prefix: removes every object under it, and can be repeated" {
            objects += listOf("run/a", "run/b")
            evict("run/") shouldBe "existed true"
            objects.shouldBeEmpty()
            evict("run/") shouldBe "existed false"
        }

        "Evict of a prefix: a refused list is no empty one" {
            objects += "run/a"
            answers["LIST"] = 403
            evict("run/") shouldBe "FAILED_PRECONDITION [store_refused]"
            said shouldContain "nothing was deleted"
            objects shouldContainExactly setOf("run/a")
        }

        "Evict of a prefix: one object is refused, the others go, and the answer counts" {
            objects += listOf("run/a", "run/b", "run/c")
            answers["DELETE run/b"] = 403
            evict("run/") shouldBe "FAILED_PRECONDITION [store_refused]"
            said shouldContain "2 of 3 objects were deleted"
            objects shouldContainExactly setOf("run/b")
        }

        "Evict of a prefix: the store fails in the middle; the answer counts, and a repeat removes the rest" {
            objects += listOf("run/a", "run/b", "run/c")
            answers["DELETE run/b"] = 503
            evict("run/") shouldBe "UNAVAILABLE [endpoint_unavailable]"
            said shouldContain "1 of 3 objects were deleted"
            answers.clear()
            evict("run/") shouldBe "existed true"
            objects.shouldBeEmpty()
        }

        "Evict of a prefix: takes every page of the list" {
            pageSize = 2
            objects += listOf("run/a", "run/b", "run/c", "run/d", "run/e")
            evict("run/") shouldBe "existed true"
            objects.shouldBeEmpty()
        }

        "Evict of a prefix: a later page that cannot be listed; the answer counts what was deleted before" {
            mapOf(403 to "FAILED_PRECONDITION [store_refused]", 503 to "UNAVAILABLE [endpoint_unavailable]")
                .forEach { (status, answer) ->
                    pageSize = 2
                    objects += listOf("run/a", "run/b", "run/c")
                    answers["LIST2"] = status
                    withClue(status) {
                        evict("run/") shouldBe answer
                        said shouldContain "2 of 2 objects were deleted, and there may be more"
                        objects shouldContainExactly setOf("run/c")
                    }
                }
        }

        "Evict of a prefix: a bucket that is not there has nothing under the prefix" {
            answers["LIST"] = 404
            evict("run/") shouldBe "existed false"
        }

        "an object that is gone before its removal counts as removed" {
            objects += listOf("k", "run/a")
            answers["DELETE"] = 404
            evict() shouldBe "existed true"
            evict("run/") shouldBe "existed true"
        }

        "a move of an object onto itself: there, not there, refused, and a store that fails or is away" {
            objects += "k"
            copyOntoItself() shouldBe "rows -1"
            copyOntoItself("other") shouldBe "NOT_FOUND [source_not_found]"
            answers["HEAD"] = 403
            copyOntoItself() shouldBe "FAILED_PRECONDITION [store_refused]"
            answers["HEAD"] = 503
            copyOntoItself() shouldBe "UNAVAILABLE [endpoint_unavailable]"
            client(1).use { copyOntoItself(store = it) shouldBe "UNAVAILABLE [endpoint_unavailable]" }
        }
    }) {
    private companion object {
        const val CUT = 0
    }
}
