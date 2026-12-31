// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.delivery

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import org.tatrman.automation.EndOfMemory
import org.tatrman.automation.byLackOfOwnMemory
import org.tatrman.automation.config.CallbacksConfig
import org.tatrman.automation.databaseError
import org.tatrman.automation.llm.ask
import org.tatrman.automation.onePass
import org.tatrman.automation.pause
import org.tatrman.automation.rest
import org.tatrman.ttr.metadata.model.WorldClient
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodySubscriber
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Flow
import javax.sql.DataSource

/**
 * Sends the results that wait in the [Outbox], each at least once. Every replica does: a row is one replica's until its call
 * has ended. A receiver that hangs holds two of the four calls at most, and the results of others go on beside it.
 */
class Callbacks(
    db: DataSource,
    /** The clients of the bundle that is served now, asked before each row is taken; null when this replica has it not. */
    private val clients: () -> List<WorldClient>?,
    /** `automation.connections`: a credential's value by its name without the prefix. */
    private val connections: Map<String, String>,
    private val config: CallbacksConfig = CallbacksConfig(),
    /** From the connection to the head of the answer. */
    private val callTime: Duration = Duration.ofSeconds(10),
    /** Is given every error that goes no further here: one of the memory ends the process. */
    private val tell: (Throwable) -> Unit = EndOfMemory::tell,
) {
    private val log = LoggerFactory.getLogger(Callbacks::class.java)
    private val outbox = Outbox(db, config.window)

    /** It follows no redirect: the model allows an address, not where that one points. */
    private val http: HttpClient =
        HttpClient
            .newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(callTime)
            .build()

    /** The calls under way for each client; guarded by itself, as [alone] is. */
    private val underWay = HashMap<String, Int>()

    /** The only call under way is of a row that may be what ended its replica before. */
    private var alone = false
    private val senders: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var stopped = false
    private var loop: Job? = null

    fun start(
        scope: CoroutineScope,
        wait: suspend (Long) -> Unit = ::rest,
    ) {
        loop =
            scope.launch(Dispatchers.IO) {
                while (isActive) {
                    onePass { pass(scope) }
                    pause(EVERY.toMillis(), wait)
                }
            }
    }

    fun open(): OpenCallbacks = outbox.open()

    /** No row is taken any more; the calls under way go on. */
    fun stopTaking() {
        stopped = true
    }

    /** Returns when the calls under way have ended, which each does in its time. What is left is another replica's. */
    suspend fun stop() {
        stopTaking()
        loop?.cancelAndJoin()
        withTimeoutOrNull(Outbox.CLAIM.toMillis()) { senders.joinAll() }
    }

    /** A row, and the clients as they were when it was taken. */
    private class Taken(
        val row: Delivery,
        val clients: List<WorldClient>,
    )

    /** Begins a call for each row that is due, while there is room; who has ended one takes the next itself. */
    private fun pass(scope: CoroutineScope) {
        while (true) {
            val first = taken() ?: return
            val sender =
                try {
                    scope.launch(Dispatchers.IO) { sendFrom(first) }
                } catch (e: Throwable) {
                    // Without memory for the call its place would never be free again.
                    left(first.row)
                    throw e
                }
            senders += sender
            sender.invokeOnCompletion { senders -= sender }
        }
    }

    private suspend fun sendFrom(first: Taken) {
        var next: Taken? = first
        while (next != null) {
            try {
                deliver(next.row, next.clients)
            } finally {
                left(next.row)
            }
            next = taken()
        }
    }

    /** The next row, with its place among the calls; null when nothing is due, there is no room, or it cannot be asked. */
    private fun taken(): Taken? =
        try {
            // Not while the calls are held: it may load a bundle.
            val served = if (stopped) null else clients()
            synchronized(underWay) {
                if (stopped || alone || underWay.values.sum() >= AT_ONCE) {
                    null
                } else {
                    val busy = underWay.filterValues { it >= FOR_ONE_CLIENT }.keys
                    outbox.take(busy, sending = served != null, free = underWay.isEmpty())?.let {
                        alone = it.alone && !it.over
                        underWay.merge(it.client, 1, Int::plus)
                        Taken(it, served.orEmpty())
                    }
                }
            }
        } catch (e: Throwable) {
            // An Error too: in a sender it would end the scope the service runs in.
            tell(e)
            try {
                log.warn("automation: no callback could be taken; the next pass tries again{}", e.databaseError(), e)
            } catch (_: Throwable) {
                // Not runCatching: it needs memory itself, for its result.
            }
            null
        }

    private fun left(delivery: Delivery) =
        synchronized(underWay) {
            alone = false
            underWay.computeIfPresent(delivery.client) { _, n -> (n - 1).takeIf { it > 0 } }
        }

    /** One attempt and its record. Without the record the row is due again, and is sent again. */
    private suspend fun deliver(
        delivery: Delivery,
        clients: List<WorldClient>,
    ) {
        try {
            var format: String? = null
            val attempt =
                try {
                    if (delivery.over) throw NotSendable(whyOver(delivery))
                    // No two worlds of a bundle name one client: the load refuses it.
                    val client = clients.firstOrNull { it.keycloakClient == delivery.client }
                    val message = CallbackMessage.of(delivery, client, connections, config.credentials)
                    format = message.format
                    send(delivery, message)
                } catch (e: NotSendable) {
                    Attempt.Failed(e.why, e.again)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (e.byLackOfOwnMemory()) {
                        // What it held is free again, so that the record mostly has its memory.
                        tell(e)
                        Attempt.Failed("the memory ran out while it was sent", again = !delivery.last, lost = true)
                    } else {
                        // Its own text can have the address or a header in it; a database's code has neither.
                        val why = "it could not be sent: ${e.javaClass.simpleName}"
                        log.warn("automation: the callback of run {}: {}{}", delivery.run, why, e.databaseError())
                        Attempt.Failed(why)
                    }
                }
            outbox.record(delivery, format, attempt)
            report(delivery, attempt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // An Error too: it would end the scope the service runs in. There may be no memory to report it.
            tell(e)
            try {
                log.warn("automation: the callback of run {} is tried again{}", delivery.run, e.databaseError(), e)
            } catch (_: Throwable) {
                // Not runCatching: it needs memory itself, for its result.
            }
        }
    }

    private fun whyOver(delivery: Delivery): String {
        val last = delivery.lastError?.let { ": $it" }.orEmpty()
        return if (delivery.last) {
            "none of the ${Outbox.LOST_ALONE} times that it was sent alone was recorded: " +
                "its replica ended, or the ledger was away$last"
        } else {
            "its time is over$last"
        }
    }

    private suspend fun send(
        delivery: Delivery,
        message: CallbackMessage,
    ): Attempt {
        val request =
            HttpRequest
                .newBuilder(URI(message.url))
                .header("Content-Type", "application/json")
                .header("X-Ttr-Run-Id", "${delivery.run}")
                .header("X-Ttr-Delivery", "${delivery.id}")
        message.authorization?.let { request.header("Authorization", it) }
        request.POST(HttpRequest.BodyPublishers.ofString(message.body(outbox.result(delivery.run))))
        val status =
            try {
                withTimeoutOrNull(callTime.toMillis()) { http.ask(request.build()) { Unread() }.statusCode() }
                    ?: return Attempt.Failed("no answer within ${callTime.toSeconds()} s")
            } catch (e: IOException) {
                if (e.byLackOfOwnMemory()) throw e
                return Attempt.Failed("no answer: ${e.javaClass.simpleName}")
            }
        return when (status) {
            in 200..299 -> Attempt.Delivered(status)
            in 300..399 -> Attempt.Failed("the receiver answered $status; a redirect is not followed", status = status)
            else -> Attempt.Failed("the receiver answered $status", status = status)
        }
    }

    private fun report(
        delivery: Delivery,
        attempt: Attempt,
    ) {
        if (attempt is Attempt.Failed) {
            log.warn(
                "automation: the callback of run {} to {} failed, attempt {}: {}{}",
                delivery.run,
                delivery.client,
                delivery.attempt,
                attempt.why,
                if (attempt.again) "" else "; it is given up",
            )
        }
    }

    /** The body of an answer, of which nothing is wanted: its connection is closed. */
    private class Unread : BodySubscriber<Unit> {
        override fun getBody(): CompletionStage<Unit> = CompletableFuture.completedFuture(Unit)

        override fun onSubscribe(subscription: Flow.Subscription) = subscription.cancel()

        override fun onNext(buffers: List<ByteBuffer>) = Unit

        override fun onError(e: Throwable) = Unit

        override fun onComplete() = Unit
    }

    private companion object {
        val EVERY: Duration = Duration.ofSeconds(1)
        const val AT_ONCE = 4
        const val FOR_ONE_CLIENT = 2
    }
}
