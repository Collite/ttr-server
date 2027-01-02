// SPDX-License-Identifier: Apache-2.0
package shared.ktor

import io.ktor.events.Events
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationEnvironment
import io.ktor.server.application.serverConfig
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.ApplicationEngineFactory
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.EngineConnectorBuilder
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.Job
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import kotlin.concurrent.thread

/** What happens to the process of [ServedProcess]. One of the first group, and with it any of the second. */
internal enum class Event {
    /** The job that carries the server ends with an error, and its `start` returns. */
    JOB_LOST,

    /** The port closes while `start` waits on, as it can after a full heap. */
    PORT_CLOSED,

    /** The server beside the one that `main` waits on is lost. */
    SECOND_LOST,

    /** Nobody takes the connections to the second port any more: the first ones wait, the later ones get no answer. */
    SECOND_SILENT,

    /** The second port is never opened. */
    SECOND_NEVER_OPEN,

    /** Another process has the port. */
    PORT_TAKEN,

    /** The module needs longer than three knocks and the time for the end, and the port is opened after it. */
    SLOW_START,

    /** With the one before: another server has the port, and lets it go in the middle of the start. */
    HELD_BEFORE,

    /** `start` does not return when its port closes, also not in a stop from outside. */
    WAITS_ON,

    /** A shutdown hook never ends. */
    END_HANGS,

    /** The steps in flight need their time after the port has closed. */
    LONG_DRAIN,

    /** Before it is lost, the service has begun to end in a way of its own, and its steps in flight still run. */
    ENDS_ITSELF,
}

/** A service in a process of its own, for its exit code is what is asked. */
internal object ServedProcess {
    const val ANSWERS = "the server answers"
    const val LOADING = "the module is loading"
    const val HOOK_RAN = "a shutdown hook ran"
    const val OWN_CODE = 3
    val LOOPBACK: InetAddress = InetAddress.getLoopbackAddress()
    val DRAIN: Duration = Duration.ofSeconds(3)
    val SLOW: Duration = Duration.ofSeconds(2)

    @Volatile private var endsItself = false

    /** A port has to have been found open before its closing says anything. */
    val OPEN_FOR: Duration = Duration.ofMillis(700)

    /**
     * The engine, the two ports, the milliseconds between two knocks ("-": as the services start) and for the end, and
     * what happens.
     */
    @JvmStatic
    fun main(args: Array<String>) {
        val (engine, first, second, every, within) = args
        val events = args.drop(5).map(Event::valueOf).toSet()
        val port = first.toInt()
        val isTaken = Event.PORT_TAKEN in events || Event.HELD_BEFORE in events
        val others = if (isTaken) ServerSocket(port, 50, LOOPBACK) else null
        val load = { if (Event.SLOW_START in events) loadSlowly(others) }
        val whole = Job()
        val waitsOn = Event.PORT_CLOSED in events || Event.WAITS_ON in events
        val server =
            if (engine == "netty") {
                serverOn(Netty, port, whole, waitsOn, load)
            } else {
                serverOn(CIO, port, whole, waitsOn, load)
            }
        val ports = if (events.any { it.name.startsWith("SECOND") }) listOf(port, second.toInt()) else null

        hooks(events)
        thread(isDaemon = true) {
            while (!answers(port)) Thread.sleep(50)
            println(ANSWERS)
            Thread.sleep(OPEN_FOR.toMillis())
            if (Event.ENDS_ITSELF in events) {
                endsItself = true
                thread(isDaemon = true) {
                    Thread.sleep(DRAIN.toMillis())
                    Runtime.getRuntime().exit(OWN_CODE)
                }
            }
            when {
                Event.JOB_LOST in events -> whole.completeExceptionally(OutOfMemoryError("made up"))
                Event.PORT_CLOSED in events -> server.engine.stop(0, 0)
            }
        }
        secondServer(events, second.toInt())
        if (every == "-") {
            if (ports == null) server.serveUntilStopped() else server.serveUntilStopped(ports)
        } else {
            ServerWatch(
                ports ?: listOf(port),
                Duration.ofMillis(within.toLong()),
                { while (endsItself) Thread.sleep(50) },
                Duration.ofMillis(every.toLong()),
            ).serve(server)
        }
        others?.close()
    }

    private fun loadSlowly(others: ServerSocket?) {
        println(LOADING)
        Thread.sleep(OPEN_FOR.toMillis())
        others?.close()
        Thread.sleep(SLOW.toMillis())
    }

    private fun hooks(events: Set<Event>) {
        Runtime.getRuntime().addShutdownHook(Thread { println(HOOK_RAN) })
        if (Event.END_HANGS in events) Runtime.getRuntime().addShutdownHook(Thread { Thread.sleep(Long.MAX_VALUE) })
        if (Event.LONG_DRAIN in events) Runtime.getRuntime().addShutdownHook(Thread { Thread.sleep(DRAIN.toMillis()) })
    }

    private fun secondServer(
        events: Set<Event>,
        port: Int,
    ) {
        if (Event.SECOND_LOST in events) {
            val server = serverOn(Netty, port, Job(), waitsOn = false).start(wait = false)
            thread(isDaemon = true) {
                while (!answers(port)) Thread.sleep(50)
                Thread.sleep(OPEN_FOR.toMillis())
                server.stop(0, 0)
            }
        }
        if (Event.SECOND_SILENT in events) {
            // Nobody ever accepts. The system lets the first ones in, so the port was open once.
            val deaf = ServerSocket(port, 1, LOOPBACK)
            thread(isDaemon = true) {
                Thread.sleep(2_000)
                val held = ArrayList<Socket>()
                while (deaf.isBound && held.size < 1_000) {
                    val socket = Socket()
                    held += socket
                    if (runCatching { socket.connect(InetSocketAddress(LOOPBACK, port), 300) }.isFailure) break
                }
                println("no answer after ${held.size} connections")
                Thread.sleep(Long.MAX_VALUE)
            }
        }
    }

    private fun <E : ApplicationEngine, C : ApplicationEngine.Configuration> serverOn(
        engine: ApplicationEngineFactory<E, C>,
        port: Int,
        whole: Job,
        waitsOn: Boolean,
        load: () -> Unit = {},
    ): EmbeddedServer<*, *> {
        val config =
            serverConfig(applicationEnvironment()) {
                parentCoroutineContext = whole
                module {
                    load()
                    routing { get("/health") { call.respondText("UP") } }
                }
            }
        val connector =
            EngineConnectorBuilder().apply {
                host = LOOPBACK.hostAddress
                this.port = port
            }
        return if (waitsOn) {
            embeddedServer(WaitsOn(engine), config) { connectors.add(connector) }
        } else {
            embeddedServer(engine, config) { connectors.add(connector) }
        }
    }

    /** [factory]'s engine, but its `start` does not hear that the port has closed. */
    private class WaitsOn<C : ApplicationEngine.Configuration>(
        private val factory: ApplicationEngineFactory<*, C>,
    ) : ApplicationEngineFactory<ApplicationEngine, C> {
        override fun configuration(configure: C.() -> Unit): C = factory.configuration(configure)

        override fun create(
            environment: ApplicationEnvironment,
            monitor: Events,
            developmentMode: Boolean,
            configuration: C,
            applicationProvider: () -> Application,
        ): ApplicationEngine {
            val real = factory.create(environment, monitor, developmentMode, configuration, applicationProvider)
            return object : ApplicationEngine by real {
                override fun start(wait: Boolean): ApplicationEngine {
                    real.start(wait = false)
                    while (wait) Thread.sleep(1_000)
                    return this
                }
            }
        }
    }

    private fun answers(port: Int): Boolean =
        try {
            Socket().use {
                it.connect(InetSocketAddress(LOOPBACK, port), 500)
                it.soTimeout = 500
                it.getOutputStream().write("GET /health HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".toByteArray())
                it.getInputStream().read() > 0
            }
        } catch (_: Exception) {
            false
        }
}
