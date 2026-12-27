// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.S3Exception
import java.lang.ref.WeakReference
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.seconds

private const val REFUSAL = "<?xml version=\"1.0\"?><Error><Code>InternalError</Code><Message>full</Message></Error>"

/** A store that answers each PUT with the next of [answers], the last one for ever. */
private suspend fun store(
    vararg answers: Int,
    test: suspend (S3Client, sizes: List<Long>) -> Unit,
) {
    val sizes = CopyOnWriteArrayList<Long>()
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/") { call ->
        call.requestBody.use { it.readAllBytes() }
        sizes += call.requestHeaders.getFirst("x-amz-decoded-content-length")?.toLong() ?: -1
        val status = answers[minOf(sizes.size, answers.size) - 1]
        val text = if (status == 200) ByteArray(0) else REFUSAL.toByteArray()
        call.sendResponseHeaders(status, if (text.isEmpty()) -1 else text.size.toLong())
        call.responseBody.use { it.write(text) }
    }
    server.start()
    val client =
        S3Client
            .builder()
            .region(Region.US_EAST_1)
            .endpointOverride(URI.create("http://127.0.0.1:${server.address.port}"))
            .forcePathStyle(true)
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("any", "any")))
            .build()
    try {
        test(client, sizes)
    } finally {
        client.close()
        server.stop(0)
    }
}

private val request: PutObjectRequest =
    PutObjectRequest
        .builder()
        .bucket("b")
        .key("k")
        .contentType("application/octet-stream")
        .build()

class LentValueSpec :
    StringSpec({
        "a value that the store refused is let go, also while the thread that sent it lives on" {
            val thread = Executors.newSingleThreadExecutor()
            try {
                store(500) { client, _ ->
                    val value =
                        thread
                            .submit<WeakReference<ByteArray>> {
                                val value = ByteArray(1_000_000)
                                shouldThrow<S3Exception> { client.putValue(request, value) }
                                WeakReference(value)
                            }.get()
                    eventually(5.seconds) {
                        System.gc()
                        value.get() shouldBe null
                    }
                }
            } finally {
                thread.shutdownNow()
            }
        }

        "a repeated request sends the whole value again" {
            store(500, 200) { client, sizes ->
                client.putValue(request, ByteArray(300_000) { it.toByte() })
                sizes shouldContainExactly listOf(300_000L, 300_000L)
            }
        }
    })
