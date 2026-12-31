// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.replicas

import com.typesafe.config.ConfigFactory
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.OwnTemporaryFiles
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.serve
import org.tatrman.automation.workflow.EveryClient
import org.tatrman.automation.workflow.StandIns
import org.tatrman.automation.workflow.StepAnswer
import org.tatrman.automation.workflow.await
import org.tatrman.automation.workflow.read
import org.tatrman.automation.workflow.write
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText

/**
 * One replica: the whole service in a process of its own, on the specs' PostgreSQL. It serves one workflow whose write
 * [enters] and then waits until the spec [opens] its gate.
 */
class Replica(
    val name: String,
    private val dir: Path,
    private val realm: TestRealm,
    settings: String = "",
    heap: String = "512m",
) : AutoCloseable {
    // Asked on the address it is called at: a port that is free elsewhere may be another process's there.
    private val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
    private val log: File = dir.resolve("$name.log").toFile()
    private val process: Process

    init {
        val own = dir.resolve(name).createDirectories()
        val config =
            own.resolve("replica.conf").apply {
                writeText(
                    """
                    ktor.deployment.port = $port
                    telemetry.enabled = false
                    automation.engine.replica = "$name"
                    automation.door.queryUrl = "127.0.0.1:1"
                    automation.door.metadataUrl = "127.0.0.1:1"
                    automation.auth.jwksUrl = "${realm.jwksUrl}"
                    automation.auth.issuer = "${TestRealm.ISSUER}"
                    automation.pgSchemas = "demo=cz"
                    automation.staging.path = "${own.resolve("staging")}"
                    automation.bundle.git.checkoutDir = "${own.resolve("checkout")}"
                    automation.db { ${LedgerTestDb.config.root().render().trim().removeSurrounding("{", "}")} }
                    $settings
                    """.trimIndent(),
                )
            }
        process =
            ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java").path,
                OwnTemporaryFiles.option,
                "-Xmx$heap",
                "--add-opens=java.base/java.nio=ALL-UNNAMED",
                "-cp",
                System.getProperty("java.class.path"),
                ReplicaProcess::class.java.name,
                name,
                config.toString(),
                dir.toString(),
            ).redirectErrorStream(true).redirectOutput(log).start()
    }

    fun ready(): Replica {
        await("replica $name is ready", Duration.ofSeconds(90)) {
            check(process.isAlive) { "replica $name ended by itself:\n${log.readText().takeLast(3000)}" }
            runCatching { get("/ready").statusCode() }.getOrNull().takeIf { it == 200 }
        }
        return this
    }

    fun get(
        path: String,
        token: String? = null,
    ): HttpResponse<String> = send(token, path) { GET() }

    fun post(
        path: String,
        body: String = "",
        token: String? = null,
    ): HttpResponse<String> = post(path, HttpRequest.BodyPublishers.ofString(body), token)

    fun post(
        path: String,
        body: HttpRequest.BodyPublisher,
        token: String?,
    ): HttpResponse<String> = send(token, path) { header("Content-Type", "application/json").POST(body) }

    fun put(
        path: String,
        body: String,
        token: String,
    ): HttpResponse<String> = send(token, path) { PUT(HttpRequest.BodyPublishers.ofString(body)) }

    private fun send(
        token: String?,
        path: String,
        method: HttpRequest.Builder.() -> HttpRequest.Builder,
    ): HttpResponse<String> =
        http.send(
            HttpRequest
                .newBuilder(URI("http://127.0.0.1:$port$path"))
                .timeout(Duration.ofSeconds(60))
                .apply { token?.let { header("Authorization", "Bearer $it") } }
                .method()
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    /** The first line of the answer to a [request] that is sent as it is, also one that no client would send. */
    fun raw(request: String): String? =
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            socket.soTimeout = 60_000
            socket.getOutputStream().run {
                write(request.toByteArray())
                flush()
            }
            socket.getInputStream().bufferedReader().readLine()
        }

    /** The write of [run] is in flight on this replica. */
    fun entered(run: String): Boolean = entry(dir, name, run).exists()

    /** Lets this replica's writes end, those in flight and those to come. */
    fun open() = gate(dir, name).writeText("")

    /** The next step that reads on this replica needs more memory than there is. */
    fun fills() = full(dir, name).writeText("")

    /** What Kubernetes sends first. */
    fun terminate() = process.destroy()

    fun kill() {
        process.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
    }

    fun ended(within: Duration): Boolean = process.waitFor(within.toMillis(), TimeUnit.MILLISECONDS)

    val alive get() = process.isAlive

    /** Of a process that has ended. */
    val exitCode: Int get() = process.exitValue()

    fun log(): String = log.readText()

    override fun close() = kill()

    companion object {
        private val http: HttpClient = HttpClient.newHttpClient()

        internal fun entry(
            dir: Path,
            replica: String,
            run: String,
        ): Path = dir.resolve(replica).resolve("entered-$run")

        internal fun gate(
            dir: Path,
            replica: String,
        ): Path = dir.resolve(replica).resolve("open")

        internal fun full(
            dir: Path,
            replica: String,
        ): Path = dir.resolve(replica).resolve("full")
    }
}

object ReplicaProcess {
    @JvmStatic
    fun main(args: Array<String>) {
        val (name, config) = args
        val dir = Path.of(args[2])
        val release =
            write {
                Files.writeString(Replica.entry(dir, name, "${it.run}"), "")
                while (!opened(Replica.gate(dir, name))) Thread.sleep(50)
                StepAnswer.Done()
            }
        val type =
            read {
                if (Files.deleteIfExists(Replica.full(dir, name))) fill()
                StepAnswer.Done()
            }
        val workflows =
            StandIns(
                linkedMapOf("read_type" to type, "release" to release, "read_tail" to read()),
                Duration.ofMinutes(5),
            )
        serve(
            ConfigFactory
                .parseFile(File(config))
                .withFallback(ConfigFactory.parseResources("application.conf"))
                .resolve(),
            { _, _, _ -> workflows },
            { EveryClient(workflows) },
        )
    }

    /** Another step may have taken all memory at this moment; the write in flight is not to meet that. */
    private fun opened(gate: Path) =
        try {
            gate.exists()
        } catch (_: OutOfMemoryError) {
            false
        }

    /** To the end of the heap, which is free again as soon as the error has left this function. */
    private fun fill() {
        val held = ArrayList<ByteArray>(100_000)
        while (true) held.add(ByteArray(1 shl 20))
    }
}
