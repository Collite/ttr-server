// SPDX-License-Identifier: Apache-2.0
package org.tatrman.pgmq

import com.zaxxer.hikari.HikariDataSource
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.dx.protocol.Completion
import org.tatrman.dx.protocol.CompletionStatus
import org.tatrman.dx.protocol.DxJson
import org.tatrman.dx.protocol.DxReadJson
import org.tatrman.dx.protocol.Usage
import org.tatrman.dx.protocol.WorkItem
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Tests at-least-once delivery across Kotlin and Python. A producer sends the
 * `workItem.json` fixture on a `work_noop*` queue. A consumer fetches it,
 * "writes annotations" (one `fake_silver` row keyed by `run_id`, ON CONFLICT DO
 * NOTHING), **dies before ack**; after vt the item comes back (read_ct 2), the second
 * attempt finds its own row, posts the Completion on `done` and acks in one
 * transaction. Asserted: exactly one Completion, exactly one row, written by attempt 1.
 *
 * Kotlin ↔ Kotlin always runs. Kotlin → Python and Python → Kotlin drive the
 * worker peer in this Server checkout through `uv` (`UV`, or `uv` on PATH). Without the peer
 * or `uv` they are reported as skipped. With `-Pdx.requirePeer=true` or `DX_REQUIRE_PEER=true`,
 * a missing peer or a missing `uv` fails the spec. Consumers decode with the tolerant
 * reader [DxReadJson]; the fixture comparison stays strict ([DxJson]).
 */
@Tags("component")
class WorkItemRoundTripSpec :
    StringSpec({
        val pg = pgmqPostgres()
        lateinit var ds: HikariDataSource
        lateinit var q: Pgmq
        // vt outlasts a consumer's whole start (a `uv run` cold start for the Python peer) between the
        // "crashed" and the "still hidden" read. The sleeps scale with the visibility timeout.
        val vt = 5
        val peerVt = 10
        val fixtures = File(requireNotNull(System.getProperty("dx.fixtures")))
        val itemJson = File(fixtures, "workItem.json").readText()
        val peer = System.getProperty("dx.workerDocprocDir")?.let(::File)
        val requirePeer = System.getProperty("dx.requirePeer") == "true"
        val uvCommand = uvCommand()
        val peerLegs = peer != null && uvCommand != null

        fun dsn() = "postgresql://${pg.username}:${pg.password}@${pg.host}:${pg.getMappedPort(5432)}/${pg.databaseName}"

        fun sql(statement: String) = ds.connection.use { c -> c.createStatement().use { it.execute(statement) } }

        fun silverRows(): List<Pair<String, Int>> =
            ds.connection.use { c ->
                c.createStatement().use { st ->
                    st.executeQuery("SELECT writer, read_ct FROM fake_silver WHERE run_id = 'step-1/1'").use { rs ->
                        buildList { while (rs.next()) add(rs.getString(1) to rs.getInt(2)) }
                    }
                }
            }

        /** Drains `done` and answers the completions found there. */
        fun completions(): List<Completion> =
            q.read(Queues.DONE, 30, qty = 10).map { m ->
                q.delete(Queues.DONE, m.msgId)
                DxReadJson.decodeFromString(Completion.serializer(), m.body)
            }

        /** The Kotlin consumer: the same noop step as the Python peer's `consume`. */
        fun kotlinConsume(
            queue: String,
            crashBeforeAck: Boolean,
            vt: Int,
        ): String {
            val m = q.read(queue, vt).singleOrNull() ?: return "empty"
            val item = DxReadJson.decodeFromString(WorkItem.serializer(), m.body)
            ds.connection.use { c ->
                c
                    .prepareStatement(
                        "INSERT INTO fake_silver (run_id, writer, read_ct) VALUES (?, 'kotlin', ?) " +
                            "ON CONFLICT (run_id) DO NOTHING",
                    ).use {
                        it.setString(1, item.runId)
                        it.setInt(2, m.readCount)
                        it.executeUpdate()
                    }
            }
            if (crashBeforeAck) return "crashed:${m.readCount}"
            val done =
                Completion(
                    runId = item.runId,
                    stepId = item.stepId,
                    status = CompletionStatus.SUCCEEDED,
                    artefactRef = "pipeline://run_artefacts/${item.runId}",
                    usage = Usage(latencyMs = 1),
                )
            ds.connection.use { c ->
                c.autoCommit = false
                q.send(Queues.DONE, DxJson.encodeToString(Completion.serializer(), done), conn = c)
                check(q.delete(queue, m.msgId, conn = c)) { "ack lost" }
                c.commit()
            }
            return "completed:${m.readCount}"
        }

        /**
         * Run `uv` in the peer checkout. Output goes to a file, not a pipe (a full pipe would block the
         * child before `waitFor` returns); a timed-out child is killed so it cannot keep a DB connection.
         */
        fun uv(
            timeoutSeconds: Long,
            vararg args: String,
        ): String {
            val log = File.createTempFile("dx-peer", ".log")
            try {
                val p =
                    ProcessBuilder(listOf(checkNotNull(uvCommand)) + args)
                        .directory(peer)
                        .redirectErrorStream(true)
                        .redirectOutput(log)
                        .start()
                if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                    p.destroyForcibly().waitFor()
                    error("python peer timed out: ${log.readText()}")
                }
                val out = log.readText()
                check(p.exitValue() == 0) { "python peer failed: $out" }
                return out
            } finally {
                log.delete()
            }
        }

        fun python(vararg args: String): String =
            uv(180, "run", "--locked", "python", "tests/roundtrip_peer.py", *args, "--dsn", dsn())
                .trim()
                .lines()
                .last()

        fun pyStatus(line: String): Pair<String, Int?> {
            val o = Json.parseToJsonElement(line).jsonObject
            return o.getValue("status").jsonPrimitive.content to o["readCt"]?.jsonPrimitive?.int
        }

        beforeSpec {
            check(peer != null || !requirePeer) {
                "dx.requirePeer: workers/worker-docproc/tests/roundtrip_peer.py is missing from this Server checkout"
            }
            check(uvCommand != null || !requirePeer) {
                "dx.requirePeer: uv is not on PATH and UV is not set, so the Python peer cannot run"
            }
            pg.start()
            ds = migratedPool(pg)
            q = Pgmq(ds)
            listOf("work_noop", "work_noop_kp", "work_noop_pk", Queues.DONE).forEach { q.ensureQueue(it) }
            sql(
                "CREATE TABLE fake_silver (run_id TEXT PRIMARY KEY, writer TEXT NOT NULL, read_ct INT NOT NULL, " +
                    "written_at TIMESTAMPTZ NOT NULL DEFAULT now())",
            )
            println(
                when {
                    peer == null -> "pgmq python peer: not found — cross-language legs skipped"
                    uvCommand == null -> "pgmq python peer: uv not found — cross-language legs skipped"
                    else -> "pgmq python peer: ${peer.absolutePath} (uv: $uvCommand)"
                },
            )
            // one sync up front, so no leg's timing includes building the peer's environment
            if (peerLegs) uv(600, "sync", "--locked")
        }
        beforeEach { sql("TRUNCATE fake_silver") }
        afterSpec {
            ds.close()
            pg.stop()
        }

        "Kotlin → Kotlin: a crash before ack is redelivered after vt and completes exactly once" {
            q.send("work_noop", itemJson)
            kotlinConsume("work_noop", crashBeforeAck = true, vt) shouldBe "crashed:1"
            kotlinConsume("work_noop", crashBeforeAck = false, vt) shouldBe "empty"
            Thread.sleep(vt * 1000L + 500)
            kotlinConsume("work_noop", crashBeforeAck = false, vt) shouldBe "completed:2"
            completions().map { it.runId to it.status } shouldBe listOf("step-1/1" to CompletionStatus.SUCCEEDED)
            silverRows() shouldBe listOf("kotlin" to 1)
            q.metrics("work_noop").queueLength shouldBe 0L
        }

        "Kotlin → Python: the Python worker crashes before ack, is redelivered, completes once".config(
            enabled = peerLegs,
        ) {
            q.send("work_noop_kp", itemJson)
            pyStatus(python("consume", "--queue", "work_noop_kp", "--vt", "$peerVt", "--crash-before-ack")) shouldBe
                ("crashed" to 1)
            pyStatus(python("consume", "--queue", "work_noop_kp", "--vt", "$peerVt")) shouldBe ("empty" to null)
            Thread.sleep(peerVt * 1000L + 500)
            pyStatus(python("consume", "--queue", "work_noop_kp", "--vt", "$peerVt")) shouldBe ("completed" to 2)
            completions().map { it.runId to it.status } shouldBe listOf("step-1/1" to CompletionStatus.SUCCEEDED)
            silverRows() shouldBe listOf("python" to 1)
            q.metrics("work_noop_kp").queueLength shouldBe 0L
        }

        "Python → Kotlin: the mirror — Python produces, the Kotlin consumer crashes, is redelivered, completes once"
            .config(
                enabled = peerLegs,
            ) {
                python(
                    "produce",
                    "--queue",
                    "work_noop_pk",
                    "--file",
                    File(fixtures, "workItem.json").absolutePath,
                ) shouldContain
                    "\"sent\""
                // the Python producer's message body is the fixture, key for key
                DxJson.decodeFromString(WorkItem.serializer(), q.read("work_noop_pk", 0).single().body) shouldBe
                    DxJson.decodeFromString(WorkItem.serializer(), itemJson)
                kotlinConsume("work_noop_pk", crashBeforeAck = true, peerVt) shouldBe "crashed:2"
                kotlinConsume("work_noop_pk", crashBeforeAck = false, peerVt) shouldBe "empty"
                Thread.sleep(peerVt * 1000L + 500)
                kotlinConsume("work_noop_pk", crashBeforeAck = false, peerVt) shouldBe "completed:3"
                completions().map { it.runId to it.status } shouldBe listOf("step-1/1" to CompletionStatus.SUCCEEDED)
                silverRows() shouldBe listOf("kotlin" to 2)
            }
    })

/** `UV` if it is set, else the first executable `uv` on PATH; null when neither exists. */
private fun uvCommand(): String? =
    System.getenv("UV")?.takeIf { it.isNotBlank() }
        ?: System
            .getenv("PATH")
            .orEmpty()
            .split(File.pathSeparator)
            .filter { it.isNotEmpty() }
            .map { File(it, "uv") }
            .firstOrNull { it.isFile && it.canExecute() }
            ?.absolutePath
