// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import com.google.protobuf.ByteString
import com.google.protobuf.CodedInputStream
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.tatrman.automation.OwnTemporaryFiles
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.TokenKind
import org.tatrman.plan.v1.PlanNode
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.ErReadScope
import org.tatrman.query.v1.RunRequest
import org.tatrman.worker.v1.ResultBatch
import java.io.File
import java.nio.ByteBuffer
import java.time.Duration
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Four parts at the message's limit that come at the same moment, in a heap that is tight for them, again and again in one process. */
class LargeMessagesSpec :
    StringSpec({
        fun said(shape: String): List<String> {
            val process =
                ProcessBuilder(
                    File(System.getProperty("java.home"), "bin/java").path,
                    OwnTemporaryFiles.option,
                    "-Xmx${HEAP_MIB}m",
                    "-XX:+UseSerialGC",
                    "--add-opens=java.base/java.nio=ALL-UNNAMED",
                    "-cp",
                    System.getProperty("java.class.path"),
                    FourLargeParts::class.java.name,
                    shape,
                ).redirectErrorStream(true).start()
            // It ends itself; this is for the day on which it does not.
            process.toHandle().onExit().orTimeout(150, TimeUnit.SECONDS).exceptionally {
                process.destroyForcibly()
                null
            }
            val lines = process.inputStream.bufferedReader().readLines()
            process.waitFor(10, TimeUnit.SECONDS) shouldBe true
            return lines
        }

        // A date has 4 bytes in its message and 29 in the heap: the bound is met while more messages still wait.
        for (shape in listOf("numbers", "dates")) {
            "parts of $shape that hold more than they may are refused each time, and never fill the heap" {
                val lines = said(shape)
                withClue(lines.joinToString("\n")) {
                    lines.filter { it.startsWith("ROUND ") } shouldBe List(ROUNDS) { "ROUND $it TooMuchHeld" }
                }
            }
        }

        "parts that hold no more than they may are read each time" {
            val lines = said("texts")
            withClue(lines.joinToString("\n")) {
                lines.filter { it.startsWith("ROUND ") } shouldBe List(ROUNDS) { "ROUND $it 39996 rows" }
            }
        }
    })

private const val HEAP_MIB = 448

/** More than the service allows by default: so the messages have no room beside all rows. */
private const val SHARE = 70
private const val ROUNDS = 6
private const val PARTS = 4

/** The process: what its rounds say. */
object FourLargeParts {
    @JvmStatic
    fun main(args: Array<String>) {
        val (columns, row) = shape(args[0])
        val message = message(columns, row)
        println("message ${message.remaining()}")
        repeat(ROUNDS) { round ->
            val door = door(message)
            val held = HeldRows(Runtime.getRuntime().maxMemory() / 100 * SHARE)
            val said =
                try {
                    val read = read(columns, held)
                    val parts = runBlocking(Dispatchers.IO) { List(PARTS) { async { door.read(read) } }.awaitAll() }
                    "${parts.sumOf { it.table.rows.size }} rows"
                } catch (e: Throwable) {
                    generateSequence(e) { it.cause }.joinToString(" <- ") { it.javaClass.simpleName }
                }
            println("ROUND $round $said")
        }
        Runtime.getRuntime().halt(0)
    }

    /** Beside the heap, as in another process: what a read has of it is its own copy. By itself, or [main] keeps what it is made of. */
    private fun message(
        columns: List<ManifestColumn>,
        row: (Int) -> List<Any?>,
    ): ByteBuffer {
        val stream = ArrowTables.encode(Table(columns, List(9_999, row)))
        val bytes =
            ResultBatch
                .newBuilder()
                .setBatchRowCount(
                    9_999,
                ).setArrowIpc(ByteString.copyFrom(stream))
                .build()
                .toByteArray()
        return ByteBuffer.allocateDirect(bytes.size).put(bytes).flip()
    }

    private fun shape(name: String): Pair<List<ManifestColumn>, (Int) -> List<Any?>> =
        when (name) {
            "numbers" -> List(406) { ManifestColumn("n$it", "int") } to { i -> List(406) { 1_000L * i + 1_000 + it } }
            "dates" -> {
                val first = LocalDate.of(2026, 1, 2)
                List(810) { ManifestColumn("d$it", "date") } to { i -> List(810) { first.plusDays(i % 300L) } }
            }
            else ->
                listOf(ManifestColumn("id", "int"), ManifestColumn("note", "text")) to
                    { i -> listOf(i + 1_000L, "ž" + "x".repeat(3_300)) }
        }

    /** All parts have come before the first is made into rows. */
    private fun door(message: ByteBuffer): Door {
        val there = AtomicInteger()
        val all = CompletableDeferred<Unit>()
        val query =
            object : QueryRun {
                override fun run(request: RunRequest): Flow<ResultBatch> =
                    flow {
                        emit(ResultBatch.parseFrom(CodedInputStream.newInstance(message.duplicate())))
                        if (there.incrementAndGet() == PARTS) all.complete(Unit)
                        all.await()
                    }

                override suspend fun compile(request: RunRequest): CompileResponse =
                    CompileResponse
                        .newBuilder()
                        .setPlan(PlanNode.getDefaultInstance())
                        .setErReads(ErReadScope.getDefaultInstance())
                        .build()
            }
        return QueryDoor(
            query,
            mapOf("w/s" to "r"),
            ServiceTokens(emptyMap(), { error("no token is asked for") }),
        )
    }

    private fun read(
        columns: List<ManifestColumn>,
        held: HeldRows,
    ) = DoorRead(
        UUID.randomUUID(),
        "part",
        "w",
        "s",
        "SELECT 1",
        emptyMap(),
        RunIdentity(Caller("svc", "svc", emptySet(), TokenKind.SERVICE, ""), RunAsRef.Caller, "svc", credential = null),
        "sha256:m",
        10_000,
        columns,
        Duration.ofSeconds(100),
        held = held,
    )
}
