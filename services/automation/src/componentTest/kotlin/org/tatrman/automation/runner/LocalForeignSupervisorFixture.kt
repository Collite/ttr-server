// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.URI
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Opt-in disposable local supervisor. The normal application bootstrap never starts it. */
internal class LocalForeignSupervisorFixture private constructor(
    private val podman: List<String>,
    private val owner: String,
    val worker: LocalHttpForeignWorker,
) {
    suspend fun awaitRunning() {
        withTimeout(3_500) {
            while (containers(runningOnly = true).isEmpty()) delay(40)
            check(containers(runningOnly = true).size == 1) { "more than one owned worker was running" }
        }
    }

    suspend fun awaitClean() {
        withTimeout(5_000) {
            while (containers(runningOnly = false).isNotEmpty()) delay(40)
        }
    }

    private suspend fun containers(runningOnly: Boolean): List<String> =
        command("ps", if (runningOnly) "-q" else "-aq", "--filter", "label=org.tatrman.au.local-foreign=$owner")
            .lineSequence()
            .filter { it.isNotBlank() }
            .toList()

    private suspend fun command(vararg args: String): String =
        runInterruptible(Dispatchers.IO) {
            val process = ProcessBuilder(podman + args).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            try {
                check(
                    process.waitFor(4, TimeUnit.SECONDS) && process.exitValue() == 0,
                ) { "local Podman inspection failed" }
                process.inputStream.bufferedReader().use { it.readText() }
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }

    companion object {
        val enabled: Boolean
            get() = System.getenv("AU_D324_PYTHON") != null && System.getenv("AU_D324_IMAGE") != null

        suspend fun run(block: suspend (LocalForeignSupervisorFixture) -> Unit) {
            val owner = identifier()
            val token = identifier() + identifier()
            val cli = System.getenv("AU_D324_PODMAN") ?: "/opt/podman/bin/podman"
            val connection = System.getenv("AU_D324_PODMAN_CONNECTION")
            val image = requireNotNull(System.getenv("AU_D324_IMAGE"))
            val python = requireNotNull(System.getenv("AU_D324_PYTHON"))
            val command =
                listOf(
                    python,
                    "-m",
                    "workers_polars.local_foreign_supervisor",
                    "--podman",
                    cli,
                    "--image",
                    image,
                    "--owner",
                    owner,
                ) +
                    (connection?.let { listOf("--connection", it) } ?: emptyList())

            fun process(args: List<String>): Process =
                ProcessBuilder(command + args)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .apply {
                        environment()["AU_D324_LOOPBACK_TOKEN"] = token
                        environment()["PYTHONPATH"] =
                            Path
                                .of("../../workers/worker-polars/src")
                                .toAbsolutePath()
                                .normalize()
                                .toString()
                    }.start()

            val probe = process(listOf("--probe"))
            try {
                runInterruptible(Dispatchers.IO) {
                    check(probe.waitFor(17, TimeUnit.SECONDS) && probe.exitValue() == 0) { "confinement probe failed" }
                    check(probe.inputStream.bufferedReader().use { it.readText().trim() } == "confined")
                }
            } finally {
                stop(probe)
            }

            val supervisor = process(emptyList())
            try {
                val port =
                    withTimeout(5_000) {
                        runInterruptible(Dispatchers.IO) {
                            supervisor.inputStream
                                .bufferedReader()
                                .readLine()
                                ?.toInt()
                                ?: error("local foreign supervisor did not bind")
                        }
                    }
                val worker = LocalHttpForeignWorker(URI.create("http://127.0.0.1:$port"), token)
                val fixture =
                    LocalForeignSupervisorFixture(
                        listOf(cli) + (connection?.let { listOf("--connection", it) } ?: emptyList()),
                        owner,
                        worker,
                    )
                try {
                    block(fixture)
                } finally {
                    withContext(NonCancellable) {
                        worker.close()
                        stop(supervisor)
                        fixture.awaitClean()
                    }
                }
            } finally {
                stop(supervisor)
            }
        }

        private fun identifier() = UUID.randomUUID().toString().replace("-", "")

        private suspend fun stop(process: Process) {
            withContext(NonCancellable + Dispatchers.IO) {
                if (process.isAlive) {
                    process.destroy()
                    if (!process.waitFor(12, TimeUnit.SECONDS)) {
                        process.destroyForcibly()
                        check(process.waitFor(3, TimeUnit.SECONDS)) { "local supervisor did not stop" }
                    }
                }
                process.inputStream.close()
                process.outputStream.close()
                process.errorStream.close()
            }
        }
    }
}
