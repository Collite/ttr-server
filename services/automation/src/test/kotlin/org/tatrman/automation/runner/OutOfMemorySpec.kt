// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import org.tatrman.automation.OwnTemporaryFiles
import org.tatrman.automation.byLackOfMemory
import io.grpc.Status
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.TokenKind
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWrites
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.ErReadScope
import org.tatrman.query.v1.RunRequest
import org.tatrman.worker.v1.ResultBatch
import java.io.File
import java.io.IOException
import java.sql.SQLException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

/** A full memory of this process, in each form in which it arrives, is told as such, and never as another's fault. */
class OutOfMemorySpec :
    StringSpec({
        val heap = OutOfMemoryError("Java heap space")

        "the error, whoever wrapped it, and no other failure" {
            val ring = IllegalStateException("a")
            ring.initCause(IllegalStateException("b", ring))
            val full =
                listOf(
                    heap,
                    SQLException("the result could not be read", heap),
                    Status.CANCELLED.withCause(heap).asException(),
                    Status.UNKNOWN.withCause(IOException("broken", heap)).asRuntimeException(),
                    SQLException("Invalid Error: Java heap space"),
                    SQLException("Invalid Error: Java heap space\n\nLINE 1: SELECT 1"),
                    SQLException("Invalid Error: Cannot reserve 65536 bytes of direct buffer memory (allocated: 1)"),
                )
            val other =
                listOf(
                    ring,
                    Status.CANCELLED.asException(),
                    Status.UNKNOWN.withDescription("Java heap space").asException(),
                    SQLException("Conversion Error: Could not convert string 'Java heap space' to INT32"),
                    SQLException("Binder Error: no such column\n\nInvalid Error: Java heap space"),
                    IllegalStateException("Invalid Error: Java heap space"),
                )
            full.filterNot { it.byLackOfMemory() } shouldBe emptyList()
            other.filter { it.byLackOfMemory() } shouldBe emptyList()
        }

        /** What the driver gives in a process that has too little heap: its words are not ours, and may change. */
        "the words of the database's own driver in a full heap are known" {
            val process =
                ProcessBuilder(
                    File(System.getProperty("java.home"), "bin/java").path,
                    OwnTemporaryFiles.option,
                    "-Xmx96m",
                    "-XX:+UseSerialGC",
                    "-cp",
                    System.getProperty("java.class.path"),
                    FullHeap::class.java.name,
                ).redirectErrorStream(true).start()
            // It ends itself; this is for the day on which it does not. The first load of the database's library can take
            // minutes on a busy machine.
            process.toHandle().onExit().orTimeout(300, TimeUnit.SECONDS).exceptionally {
                process.destroyForcibly()
                null
            }
            val lines = process.inputStream.bufferedReader().readLines()
            process.waitFor(10, TimeUnit.SECONDS) shouldBe true
            val met = lines.filter { it.startsWith("MET ") }
            withClue(lines.joinToString("\n")) {
                // The form without the error behind it, which only its words tell.
                met.filter { "SQLException" in it && "cause=null" in it }.shouldNotBeEmpty()
                met.filterNot { it.startsWith("MET true ") } shouldBe emptyList()
            }
        }

        "so are those of the database's own memory, and the same words from the data are none" {
            DuckDbCombiner(listOf("SET memory_limit = '8MB'", "SET temp_directory = ''")).use { db ->
                val full =
                    shouldThrow<SQLException> {
                        db.query(
                            "SELECT max(t) FROM (SELECT DISTINCT md5(range::VARCHAR) AS t FROM range(3000000))",
                            mapOf(),
                        )
                    }
                withClue("$full") { full.byLackOfMemory() shouldBe true }
            }
            DuckDbCombiner(DuckDb.CLOSED).use { db ->
                for (text in listOf("Java heap space", "Invalid Error: Java heap space", "Out of Memory Error: no")) {
                    val other = shouldThrow<SQLException> { db.query("SELECT CAST('$text' AS INTEGER)", mapOf()) }
                    withClue("$other") {
                        other.message.orEmpty() shouldContain text
                        other.byLackOfMemory() shouldBe false
                    }
                }
            }
        }

        for (status in listOf(Status.CANCELLED, Status.UNKNOWN)) {
            "a read, a query, a write and a call that end as ${status.code} for lack of memory say so" {
                val door = door(status.withCause(heap))
                for (ask in listOf<suspend () -> Any>({ door.read(read) }, { door.query(ask) })) {
                    val refused = shouldThrow<AutomationException> { ask() }
                    (refused.detail as JsonObject).getValue("code").jsonPrimitive.content shouldBe "out-of-memory"
                    refused.message shouldBe "this service had no memory left for the answer"
                }
                // Whether it was done is as unknown as after any other status.
                shouldThrow<DoorWriteFailure.Unknown> { door.write(write) }.code shouldBe "out-of-memory"
                door.call(call) shouldBe CallOutcome.NoAnswer("this service had no memory left for the answer")
                door.call(call.copy(checkOnly = true)) shouldBe
                    CallOutcome.NotSent("this service had no memory left for the answer", true, "out-of-memory")
            }

            "the same status without it stays as it was" {
                val door = door(status, checked = true)
                val refused = shouldThrow<AutomationException> { door.read(read) }
                (refused.detail as JsonObject).getValue("code").jsonPrimitive.content shouldBe status.code.name
                shouldThrow<DoorWriteFailure.Unknown> { door.write(write) }.code shouldBe status.code.name
                door.call(call) shouldBe CallOutcome.NoAnswer("${status.code}: no reason was given")
            }
        }
    })

/** Fills its heap and lets the driver load and read in what is left, again and again. */
object FullHeap {
    @JvmStatic
    fun main(args: Array<String>) {
        val columns = listOf(ManifestColumn("a", "int"), ManifestColumn("b", "text"))
        val table = Table(columns, List(9_999) { listOf(it.toLong(), "x".repeat(900)) })
        val sql = "SELECT a, b, b || 'y' AS c FROM t"

        fun DuckDbCombiner.read() = query(sql, emptyMap())
        // All classes are there before the memory is short.
        DuckDbCombiner(DuckDb.CLOSED).use {
            it.load("t", table)
            it.read()
        }
        println("met ${SQLException("none").byLackOfMemory()}")
        val met = LinkedHashSet<String>()
        val until = System.nanoTime() + Duration.ofSeconds(40).toNanos()
        var free = 0
        while (System.nanoTime() < until && met.none { "SQLException" in it && "cause=null" in it }) {
            // Between nothing and 12 MB is left.
            free = (free + 37) % 400
            // What fails before the read is not looked at, and the next round makes it again.
            runCatching {
                DuckDbCombiner(DuckDb.CLOSED).use { db ->
                    db.load("t", table)
                    var hog: ArrayList<ByteArray>? = ArrayList(20_000)
                    runCatching { while (true) hog!!.add(ByteArray(32 * 1024)) }
                    repeat(minOf(free, hog!!.size)) { hog!!.removeLast() }
                    val failure = runCatching { db.read() }.exceptionOrNull()
                    hog = null
                    failure?.let {
                        val said = "${it.javaClass.name} cause=${it.cause?.javaClass?.name} ${it.message}"
                        met += "${it.byLackOfMemory()} $said"
                    }
                }
            }
        }
        met.forEach { println("MET $it") }
        Runtime.getRuntime().halt(0)
    }
}

/** A door behind which every request ends with [status]; with [checked] only after its check. */
private fun door(
    status: Status,
    checked: Boolean = false,
): Door {
    val query =
        object : QueryRun {
            override fun run(request: RunRequest): Flow<ResultBatch> = flow { throw status.asException() }

            override suspend fun compile(request: RunRequest): CompileResponse =
                if (checked) {
                    CompileResponse
                        .newBuilder()
                        .setPlan(PlanNode.getDefaultInstance())
                        .setErReads(ErReadScope.getDefaultInstance())
                        .build()
                } else {
                    throw status.asException()
                }
        }
    return QueryDoor(
        query,
        mapOf("demo/erp_db" to "r"),
        ServiceTokens(emptyMap(), { error("no token is asked for") }),
        mapOf("demo/automation_db" to "w"),
        mapOf("demo/erp" to ProcedureRoute("erp-write", "erp-main")),
    )
}

private val IDENTITY =
    RunIdentity(Caller("s", "svc", emptySet(), TokenKind.SERVICE, "t"), RunAsRef.Caller, "svc", credential = null)
private val TIME: Duration = Duration.ofSeconds(20)

private val ask =
    DoorQuery(UUID.randomUUID(), "q", "demo", "erp_db", "select 1", emptyMap(), IDENTITY, "fp", 10, TIME)

private val read =
    DoorRead(
        run = UUID.randomUUID(),
        island = "verdict/part",
        world = "demo",
        storage = "erp_db",
        sql = "select 1",
        bindings = emptyMap(),
        identity = IDENTITY,
        modelFp = "fp",
        readCeiling = 10,
        columns = emptyList(),
        timeout = TIME,
    )

private val write =
    DoorWrite(
        UUID.randomUUID(),
        "decide",
        "demo",
        "automation_db",
        RowWrites.newBuilder().addRows(RowWrite.getDefaultInstance()).build(),
        emptyList(),
        IDENTITY,
        "fp",
        TIME,
    )

private val call =
    DoorCall(
        identity = IDENTITY,
        world = "demo",
        connection = "erp",
        procedure = "erp.release_order",
        args = emptyList(),
        outs = emptyList(),
        checkOnly = false,
        correlationId = "run/release",
        timeout = TIME,
    )
