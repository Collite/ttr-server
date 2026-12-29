// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * A TCP proxy whose connections can go silent, as they do when a network drops them: nothing passes any more, and
 * neither side is told. Connections made afterwards work.
 */
class SilentProxy(
    private val host: String,
    private val port: Int,
) : AutoCloseable {
    private class Link(
        val client: Socket,
        val server: Socket,
    ) {
        @Volatile
        var silent = false
    }

    private val links = CopyOnWriteArrayList<Link>()
    private val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val localPort: Int get() = listener.localPort

    init {
        thread(isDaemon = true, name = "silent-proxy") {
            while (!listener.isClosed) {
                val client = runCatching { listener.accept() }.getOrNull() ?: break
                val link = Link(client, Socket(host, port))
                links += link
                pump(link, link.client, link.server)
                pump(link, link.server, link.client)
            }
        }
    }

    /** Every connection there is now goes silent, for good. */
    fun silence() = links.forEach { it.silent = true }

    /** Every connection there is now breaks, and both sides are told. */
    fun cut() =
        links.forEach {
            runCatching { it.client.close() }
            runCatching { it.server.close() }
        }

    /** The one connection breaks that the server knows by this port of its peer. */
    fun cut(peerPort: Int) {
        links.single { it.server.localPort == peerPort }.let {
            runCatching { it.client.close() }
            runCatching { it.server.close() }
        }
    }

    private fun pump(
        link: Link,
        from: Socket,
        to: Socket,
    ) = thread(isDaemon = true, name = "silent-proxy-pump") {
        val buffer = ByteArray(16 * 1024)
        runCatching {
            while (true) {
                val read = from.getInputStream().read(buffer)
                if (read < 0) break
                if (!link.silent) to.getOutputStream().write(buffer, 0, read)
            }
        }
        // The end of a silent connection is not passed on either.
        if (!link.silent) runCatching { to.close() }
    }

    override fun close() {
        listener.close()
        cut()
    }
}
