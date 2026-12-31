// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.delivery

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/** An application that is called back: it notes what it is sent, and answers with the next of the answers it was given. */
class Receiver : AutoCloseable {
    class Got(
        val method: String,
        val path: String,
        /** By their names in lower case. */
        val headers: Map<String, String>,
        val body: String,
    ) {
        val delivery get() = headers.getValue("x-ttr-delivery")

        fun json(): JsonObject = Json.parseToJsonElement(body).jsonObject
    }

    val got = CopyOnWriteArrayList<Got>()

    /** What happens before each answer. */
    @Volatile
    var before: () -> Unit = {}

    /** What each further call is answered; the last one stays. */
    private val statuses = ArrayDeque(listOf(204))
    private val closing = CountDownLatch(1)
    private val threads = Executors.newCachedThreadPool()
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            executor = threads
            createContext("/") { answer(it) }
            start()
        }

    /** The address it is called at. */
    val address = "http://127.0.0.1:${server.address.port}/back"

    fun answers(vararg next: Int) =
        synchronized(statuses) {
            statuses.clear()
            statuses.addAll(next.toList())
        }

    private fun answer(call: HttpExchange) {
        val body = call.requestBody.readBytes().decodeToString()
        got +=
            Got(
                call.requestMethod,
                "${call.requestURI}",
                call.requestHeaders.entries.associate { (name, values) -> name.lowercase() to values.joinToString() },
                body,
            )
        before()
        val status = synchronized(statuses) { if (statuses.size > 1) statuses.removeFirst() else statuses.first() }
        if (status == SILENCE) {
            closing.await()
            return
        }
        if (status in 300..399) call.responseHeaders.add("Location", "$address/elsewhere")
        if (status == 204) {
            call.sendResponseHeaders(status, -1)
        } else {
            val text = "$MARKED ".repeat(10_000).toByteArray()
            call.sendResponseHeaders(status, text.size.toLong())
            // Whoever wants none of it closes the connection in the middle.
            runCatching { call.responseBody.write(text) }
        }
        call.close()
    }

    override fun close() {
        closing.countDown()
        server.stop(0)
        threads.shutdownNow()
    }

    companion object {
        /** It takes the call and never answers. */
        const val SILENCE = 0

        /** Stands in every body it answers with. */
        const val MARKED = "marked-by-the-receiver"
    }
}
