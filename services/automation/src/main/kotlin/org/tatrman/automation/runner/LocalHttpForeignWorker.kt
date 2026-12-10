// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.ByteBuffer
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Flow

/** Explicitly constructed by the local harness. No application or chart configuration enables it. */
class LocalHttpForeignWorker(
    endpoint: URI,
    private val token: String,
) : ForeignDryWorker,
    AutoCloseable {
    init {
        require(endpoint.scheme == "http" && endpoint.host == "127.0.0.1" && endpoint.port in 1..65535)
        require(
            endpoint.rawUserInfo == null &&
                endpoint.rawPath.isEmpty() &&
                endpoint.rawQuery == null &&
                endpoint.rawFragment == null,
        )
        require(token.matches(Regex("[A-Za-z0-9_-]{32,128}"))) { "invalid local worker token" }
    }

    private val target = endpoint.resolve("/v1/foreign-dry/evaluate")
    private val http =
        HttpClient
            .newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .proxy(HttpClient.Builder.NO_PROXY)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

    override suspend fun evaluate(call: ForeignDryCall): ByteArray {
        val budgetMillis = call.budgetMillis.coerceAtMost(30_000)
        if (budgetMillis <= 0) budgetRefused()
        val payload =
            Json
                .encodeToString(
                    Request(
                        1,
                        call.inputName,
                        call.outputName,
                        call.verifiedBody,
                        call.bodyHash,
                        call.inputFields,
                        call.outputFields,
                        call.keys,
                        Base64.getEncoder().encodeToString(call.input),
                        budgetMillis,
                    ),
                ).encodeToByteArray()
        require(payload.size <= 3 * FOREIGN_FRAME_BYTES) { "foreign HTTP request exceeds its byte limit" }
        val request =
            HttpRequest
                .newBuilder(target)
                .timeout(Duration.ofMillis(budgetMillis))
                .header("Authorization", "Bearer $token")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                .build()
        val response =
            try {
                withTimeoutOrNull(budgetMillis) {
                    send(request)
                } ?: budgetRefused()
            } catch (_: HttpTimeoutException) {
                budgetRefused()
            } catch (e: AutomationException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                refused()
            }
        if (response.statusCode() == 504) budgetRefused()
        if (response.statusCode() != 200 ||
            response.headers().firstValue("Content-Type").orElse("") != "application/vnd.apache.arrow.stream"
        ) {
            refused()
        }
        return response.body()
    }

    private suspend fun send(request: HttpRequest): HttpResponse<ByteArray> =
        suspendCancellableCoroutine { continuation ->
            val exchange = http.sendAsync(request) { ArrowResponse() }
            // JDK cancellation must request interruption to close the HTTP/1.1 exchange.
            continuation.invokeOnCancellation { exchange.cancel(true) }
            exchange.whenComplete { response, error ->
                val cause = (error as? CompletionException)?.cause ?: error
                continuation.resumeWith(if (cause == null) Result.success(response) else Result.failure(cause))
            }
        }

    override fun close() = http.close()

    private fun budgetRefused(): Nothing =
        throw AutomationException(ErrorCode.BUDGET, "foreign evaluation exceeded its run budget")

    private fun refused(): Nothing =
        throw AutomationException(ErrorCode.DOOR_REFUSED, "local foreign worker refused the request")

    @Serializable
    private data class Request(
        val version: Int,
        val inputName: String,
        val outputName: String,
        val body: String,
        val bodyHash: String,
        val inputFields: List<ForeignField>,
        val outputFields: List<ForeignField>,
        val keys: List<String>,
        val input: String,
        val budgetMillis: Long,
    )
}

/** Bound the bytes before buffering, including responses without a Content-Length header. */
private class ArrowResponse : HttpResponse.BodySubscriber<ByteArray> {
    private val body = CompletableFuture<ByteArray>()
    private val bytes = ByteArrayOutputStream()
    private lateinit var subscription: Flow.Subscription

    override fun getBody() = body

    override fun onSubscribe(subscription: Flow.Subscription) {
        this.subscription = subscription
        subscription.request(1)
    }

    override fun onNext(items: List<ByteBuffer>) {
        for (item in items) {
            if (item.remaining() > FOREIGN_FRAME_BYTES - bytes.size()) {
                subscription.cancel()
                body.completeExceptionally(IllegalArgumentException("foreign HTTP output exceeds its byte limit"))
                return
            }
            bytes.write(ByteArray(item.remaining()).also(item::get))
        }
        subscription.request(1)
    }

    override fun onError(error: Throwable) {
        body.completeExceptionally(error)
    }

    override fun onComplete() {
        body.complete(bytes.toByteArray())
    }
}
