// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.postgres.pipeline

import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.grpc.Status
import io.grpc.StatusException
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import org.tatrman.worker.postgres.pipeline.ProcedureFixture.Companion.call
import org.tatrman.worker.postgres.pipeline.ProcedureFixture.Companion.row
import org.tatrman.worker.v1.ExecuteRequest
import org.tatrman.worker.v1.GetCapabilitiesRequest
import org.tatrman.worker.v1.ResultBatch
import org.tatrman.worker.v1.WorkerServiceGrpcKt.WorkerServiceCoroutineStub
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * The worker as a process of its own, killed in the middle of a call. The caller gets a gRPC status, and the procedure
 * has run at most once, whatever became of its change.
 */
@Tags("component")
class ProcedureKillSpec :
    StringSpec({
        val db = ProcedureFixture()
        beforeSpec { db.start() }
        afterSpec { db.close() }
        beforeTest { db.reset() }

        fun slow(
            seconds: Long,
            procedure: String = "sales.slow",
        ) = call(procedure, listOf("p_order" to seconds, "p_action_id" to "a-1"))

        /** Sends [request], does [meanwhile] once [db] is where it should be, and returns the status the caller got. */
        suspend fun statusOf(
            worker: WorkerProcess,
            request: ExecuteRequest,
            reached: () -> Boolean,
            meanwhile: () -> Unit,
        ): Status.Code =
            coroutineScope {
                val answer: Deferred<Result<List<ResultBatch>>> =
                    async(Dispatchers.IO) { runCatching { worker.stub.execute(request).toList() } }
                eventually(10.seconds) { reached() shouldBe true }
                meanwhile()
                (answer.await().exceptionOrNull() as StatusException).status.code
            }

        "the worker reports the connection and answers a call" {
            WorkerProcess(db).use { worker ->
                worker.stub
                    .getCapabilities(GetCapabilitiesRequest.getDefaultInstance())
                    .procedureConnectionsList shouldContain "writer"
                row(worker.stub.execute(call("sales.release_order")).toList()).first() shouldBe ("code" to 0)
            }
        }

        "killed during the procedure: a status, one execution, and nothing stays" {
            WorkerProcess(db).use { worker ->
                statusOf(worker, slow(6), { db.calling() == 1L }) { worker.kill() } shouldBe Status.Code.UNAVAILABLE
            }
            // Nobody is left to cancel the statement: it runs to its end and finds nobody to commit it.
            eventually(15.seconds) { db.calling() shouldBe 0L }
            db.runs() shouldBe 1L
            db.calls() shouldBe 0L
        }

        "killed inside the commit: a status, one execution, and the change stays" {
            WorkerProcess(db).use { worker ->
                statusOf(worker, slow(4, "sales.late_commit"), { db.committing() == 1L }) {
                    db.calls() shouldBe 0L
                    worker.kill()
                } shouldBe Status.Code.UNAVAILABLE
            }
            // The database had the commit already. This is why the answer may not say that nothing stayed.
            eventually(15.seconds) { db.calls() shouldBe 1L }
            db.runs() shouldBe 1L
        }

        "the session killed during the procedure: a status, and nothing stays" {
            WorkerProcess(db).use { worker ->
                statusOf(worker, slow(20), { db.calling() == 1L }) { db.terminate("query ILIKE 'CALL %'") } shouldBe
                    Status.Code.UNAVAILABLE
            }
            db.runs() shouldBe 1L
            db.calls() shouldBe 0L
        }

        "the session killed when its commit is durable already: a status, and the change stays" {
            // A standby that never answers holds the commit after it was written.
            db.execute("ALTER SYSTEM SET synchronous_standby_names = 'nobody'", "SELECT pg_reload_conf()")
            try {
                WorkerProcess(db).use { worker ->
                    statusOf(worker, slow(0), { db.sessions("wait_event = 'SyncRep'") == 1L }) {
                        db.terminate("wait_event = 'SyncRep'")
                    } shouldBe Status.Code.UNAVAILABLE
                }
                db.calls() shouldBe 1L
                db.runs() shouldBe 1L
            } finally {
                db.execute("ALTER SYSTEM RESET synchronous_standby_names", "SELECT pg_reload_conf()")
            }
        }

        "a passed deadline cancels the statement and undoes the call" {
            WorkerProcess(db).use { worker ->
                val impatient = worker.stub.withDeadlineAfter(2, TimeUnit.SECONDS)
                val failure = runCatching { impatient.execute(slow(25)).toList() }.exceptionOrNull()
                (failure as StatusException).status.code shouldBe Status.Code.DEADLINE_EXCEEDED
                eventually(5.seconds) { db.calling() shouldBe 0L }
                db.runs() shouldBe 1L
                db.calls() shouldBe 0L
                // The worker is well, and so is its connection.
                row(worker.stub.execute(call("sales.release_order")).toList()).first() shouldBe ("code" to 0)
            }
        }
    })

private fun ProcedureFixture.terminate(what: String) =
    execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE pid <> pg_backend_pid() AND $what")

/** The worker's own main class in a second JVM, with one writing connection to [db]. */
private class WorkerProcess(
    db: ProcedureFixture,
) : AutoCloseable {
    private val grpcPort = freePort(InetAddress.getLoopbackAddress())
    private val output = File.createTempFile("worker-postgres-", ".log").apply { deleteOnExit() }
    private val process: Process =
        ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path,
            "-Xmx256m",
            "--add-opens=java.base/java.nio=ALL-UNNAMED",
            "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
            "-Dconnections.writer.host=${db.pg.host}",
            "-Dconnections.writer.port=${db.pg.firstMappedPort}",
            "-Dconnections.writer.database=${db.pg.databaseName}",
            "-Dconnections.writer.username=${db.pg.username}",
            "-Dconnections.writer.password=${db.pg.password}",
            "-Dconnections.writer.read-only=false",
            "org.tatrman.worker.postgres.ApplicationKt",
        ).apply {
            environment()["CLASSPATH"] = System.getProperty("java.class.path")
            environment()["POSTGRES_USE_FIXTURE"] = "true" // no translate here, and a call needs none
            environment()["POSTGRES_SERVER_PORT"] = freePort(null).toString()
            environment()["POSTGRES_SERVER_GRPC_PORT"] = grpcPort.toString()
            environment()["POSTGRES_SERVER_GRPC_BIND_ADDRESS"] = "127.0.0.1"
        }.redirectErrorStream(true)
            .redirectOutput(output)
            .start()
    private val channel: ManagedChannel =
        ManagedChannelBuilder.forAddress("127.0.0.1", grpcPort).usePlaintext().build()
    val stub = WorkerServiceCoroutineStub(channel)

    init {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (runCatching { Socket("127.0.0.1", grpcPort).close() }.isFailure) {
            if (!process.isAlive || System.nanoTime() > until) {
                val tail = output.readLines().takeLast(30).joinToString("\n")
                close()
                error("the worker process did not start:\n$tail")
            }
            Thread.sleep(200)
        }
    }

    /** SIGKILL: no shutdown hook, no goodbye to the database. */
    fun kill() {
        process.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
    }

    override fun close() {
        channel.shutdownNow()
        kill()
        output.delete()
    }

    private companion object {
        /** Free on [address], where the worker will listen; null is all interfaces. */
        fun freePort(address: InetAddress?): Int = ServerSocket(0, 1, address).use { it.localPort }
    }
}
