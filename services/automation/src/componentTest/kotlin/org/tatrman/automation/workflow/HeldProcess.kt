// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.OwnTemporaryFiles
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.journal.Pause
import shared.libs.db.common.DatabaseConnection
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.io.path.createFile
import kotlin.io.path.exists
import kotlin.io.path.readLines

/**
 * A replica in a process of its own that a spec kills. It and the spec's own replica share [dir]: every write is noted
 * there before it is made, and in this process a write that [hold] names waits until the spec calls [open].
 */
class HeldProcess(
    val dir: Path,
    hold: String = "",
    /** What runs in the process, with the database's host and port, [dir] and [hold] as its arguments. */
    main: Class<*> = Main::class.java,
) : AutoCloseable {
    private val log = File.createTempFile("held-process", ".log")
    private val process: Process

    init {
        val db = LedgerTestDb.config
        process =
            ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java").path,
                OwnTemporaryFiles.option,
                // As the service is started: without it no set can be staged.
                "--add-opens=java.base/java.nio=ALL-UNNAMED",
                "-Xmx512m",
                "-cp",
                System.getProperty("java.class.path"),
                main.name,
                db.getString("host"),
                db.getString("port"),
                dir.toString(),
                hold,
            ).redirectErrorStream(true).redirectOutput(log).start()
    }

    fun <T : Any> awaiting(
        what: String,
        read: () -> T?,
    ): T =
        try {
            await(what, Duration.ofSeconds(90)) {
                check(process.isAlive) { "the process ended by itself" }
                read()
            }
        } catch (e: IllegalStateException) {
            throw IllegalStateException("${e.message}; its process says:\n${log.readText().takeLast(3000)}", e)
        }

    fun open() = dir.resolve("open").createFile()

    fun kill() = check(process.destroyForcibly().waitFor(10, TimeUnit.SECONDS)) { "the process does not end" }

    override fun close() = kill()

    object Main {
        @JvmStatic
        fun main(args: Array<String>) {
            val (host, port, dir, hold) = args
            val db = database(host, port)
            val service = DatabaseConnection(db).also { it.init() }.getDataSource()
            WorkflowEngine(
                db,
                service,
                workflows(Path.of(dir), hold),
                WorkflowConfig("replica-0"),
                Pause(service),
            ).start()
            Thread.sleep(Long.MAX_VALUE)
        }
    }

    companion object {
        /** The specs' database, for a process that did not start it. */
        fun database(
            host: String,
            port: String,
        ): Config =
            ConfigFactory.parseString(
                """{type = POSTGRES, host = "$host", port = "$port", database = automation, user = automation, password = automation}""",
            )

        private const val CALLED = "wf_demo_orders_fetch_000000000000"

        /** A read, a write in a workflow it calls, a write of its own and a read. */
        fun workflows(
            dir: Path,
            hold: String = "",
        ): Workflows {
            val write =
                write {
                    Files.writeString(
                        dir.resolve("writes"),
                        "${it.run} ${it.path}\n",
                        StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND,
                    )
                    while (it.path == hold && !dir.resolve("open").exists()) Thread.sleep(20)
                    StepAnswer.Done()
                }
            val time = Duration.ofMinutes(5)
            val fetch =
                StandIns(linkedMapOf("read_a" to read(), "write_y" to write), time, "demo.orders.fetch", CALLED)
            return Served(
                StandIns(
                    linkedMapOf(
                        "read_type" to read(),
                        "fetch" to StandIns.DO,
                        "release" to write,
                        "read_tail" to read(),
                    ),
                    time,
                ),
                fetch,
                called = { fetch.workflow.processKey },
            )
        }

        /** The writes made so far, as `run step`. */
        fun writes(dir: Path): List<String> =
            dir.resolve("writes").let { if (it.exists()) it.readLines() else emptyList() }
    }
}
