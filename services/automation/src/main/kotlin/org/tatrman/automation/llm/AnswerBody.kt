// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import java.io.ByteArrayOutputStream
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodySubscriber
import java.net.http.HttpResponse.BodySubscribers
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Flow

/**
 * The answer to [request]; its body is null when it has more than [most] bytes, of which no more are read then. Of an
 * error no body is kept.
 */
internal suspend fun HttpClient.answer(
    request: HttpRequest,
    most: Int,
): HttpResponse<String?> =
    ask(request) { head ->
        if (head.statusCode() in 200..299) AnswerBody(most) else BodySubscribers.replacing(null)
    }

/** The answer to [request]. When the caller is cancelled the connection is closed. */
internal suspend fun <T> HttpClient.ask(
    request: HttpRequest,
    body: HttpResponse.BodyHandler<T>,
): HttpResponse<T> {
    val sent = sendAsync(request, body)
    try {
        // Of what it waits for, `await` makes a future that is over. The client ends a request only by its own future, and
        // only while that one is not over: so another one is waited for.
        return sent.thenApply { it }.await()
    } catch (e: CancellationException) {
        sent.cancel(true)
        throw e
    }
}

/** A body of at most [most] bytes as text; null for a longer one, whose connection is closed. */
private class AnswerBody(
    private val most: Int,
) : BodySubscriber<String?> {
    private val text = CompletableFuture<String?>()
    private val read = ByteArrayOutputStream()
    private lateinit var source: Flow.Subscription

    override fun getBody(): CompletionStage<String?> = text

    override fun onSubscribe(subscription: Flow.Subscription) {
        source = subscription
        subscription.request(1)
    }

    override fun onNext(buffers: List<ByteBuffer>) {
        if (text.isDone) return
        if (read.size() + buffers.sumOf { it.remaining().toLong() } > most) {
            source.cancel()
            text.complete(null)
            return
        }
        for (buffer in buffers) {
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            read.write(bytes)
        }
        source.request(1)
    }

    override fun onError(e: Throwable) {
        text.completeExceptionally(e)
    }

    override fun onComplete() {
        text.complete(read.toString(Charsets.UTF_8))
    }
}
