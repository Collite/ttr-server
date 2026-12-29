// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.journal

import com.google.protobuf.ByteString
import io.grpc.Status
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.ManifestVerdictSchema
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.ServiceTokens
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.runner.ArrowTables
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorRead
import org.tatrman.automation.runner.DoorWrite
import org.tatrman.automation.runner.MessageSize
import org.tatrman.automation.runner.QueryDoor
import org.tatrman.automation.runner.QueryRun
import org.tatrman.automation.runner.ReadResult
import org.tatrman.automation.runner.Table
import org.tatrman.automation.workflow.CallScope
import org.tatrman.automation.workflow.VerdictRow
import org.tatrman.plan.v1.PlanNode
import org.tatrman.query.v1.RunRequest
import org.tatrman.worker.v1.ResultBatch
import java.lang.ref.WeakReference
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** What the size of a message does to the verdicts of a step: the real door builds and measures each request. */
class VerdictMessageSizeSpec :
    StringSpec({
        val bundle = WorkflowBundles.load(WorkflowBundles.compiledNow())
        val caller = Caller("svc", "svc", emptySet(), TokenKind.SERVICE, "")
        val scope =
            CallScope(UUID.randomUUID(), "hero", RunIdentity(caller, RunAsRef.Caller, "svc-decider", credential = null))
        val now = Instant.parse("2026-01-02T03:04:09.123456Z")
        val verdictColumns =
            listOf(
                "run",
                "step",
                "route",
                "refused",
                "verdict_reason",
                "parameters_fp",
                "run_as",
            ).map { it to "text" } +
                listOf("block_id", "ordinal").map { it to "int" } +
                listOf("as_of", "written_at").map { it to "timestamp" } +
                ("amount_owed" to "decimal(12,2)")

        fun writing(
            count: Int,
            because: String = "it is owed",
            columns: List<Pair<String, String>> = verdictColumns,
            values: JsonObject = buildJsonObject { put("amount_owed", Json.parseToJsonElement("110.50")) },
            rows: List<VerdictRow> =
                List(count) {
                    VerdictRow(JsonObject(mapOf("block_id" to JsonPrimitive(1000 + it))), 0, "keep", because, values)
                },
        ) = VerdictWrite(
            bundle,
            NAME,
            bundle.pieces.getValue(NAME).recipe!!.recipe.copy(
                verdictSchema =
                    ManifestVerdictSchema(
                        NAME + "_verdict",
                        columns.map { (name, type) ->
                            buildJsonObject {
                                put("name", name)
                                put("type", type)
                            }
                        },
                    ),
            ),
            "sha256:values",
            scope,
            "each/verdict",
            2,
            now,
            rows,
        )

        /** The step's table has [there] rows of an entry before. Time passes only where it is waited. */
        class Rig(
            limit: Int,
            there: Int = 0,
            onRead: () -> Unit = {},
            ceiling: Int = 1000,
            answer: (Int) -> ResultBatch = ::written,
        ) {
            val query = Sent(limit, answer)
            var reads = 0

            /** How many rows each request had that was built to be measured. */
            val measured = mutableListOf<Int>()
            var time = 0L
            private val real =
                QueryDoor(
                    query,
                    emptyMap(),
                    ServiceTokens(emptyMap(), { error("no token is asked for") }),
                    mapOf("hero/automation_db" to "w"),
                )
            private val door =
                object : Door {
                    override suspend fun read(read: DoorRead): ReadResult {
                        reads++
                        onRead()
                        val rows = List(there) { listOf(1000L + it, 0L, "2026-01-02 03:04:07.120001") }
                        return ReadResult(Table(read.columns, rows))
                    }

                    override suspend fun write(write: DoorWrite) = real.write(write)

                    override fun size(write: DoorWrite): MessageSize? {
                        measured += write.rows.rowsCount
                        return real.size(write)
                    }
                }
            private val table =
                VerdictTable(door, { _, _ -> true }, setOf("hero/automation_db"), ceiling, { now }, { time }) {
                    time += it.toNanos()
                }

            fun replace(write: VerdictWrite) = table.replace(write, Duration.ofSeconds(20))
        }

        fun VerdictsKept.outcome() = record.getValue("outcome").jsonPrimitive.content

        /** The request that replaces [count] rows by themselves, as it left. */
        fun replacing(
            count: Int,
            because: String = "it is owed",
        ): RunRequest =
            Rig(Int.MAX_VALUE, there = count)
                .also { it.replace(writing(count, because)).failure shouldBe null }
                .query.requests
                .single()

        "a decide far over the limit is refused with its size, and its request is never built" {
            val wide = List(200) { "v${100 + it}" }
            val values = JsonObject(wide.associateWith { JsonPrimitive(1) })
            val many = writing(9_999, columns = verdictColumns + wide.map { it to "int" }, values = values)
            val rig = Rig(33_554_432, ceiling = 10_000)
            val failure = rig.replace(many).failure!!
            val least = checkNotNull(AT_LEAST.find(failure.message)) { failure.message }.groupValues[1].toInt()
            least shouldBeGreaterThan 33_554_432
            failure.message shouldContain
                "a decide of more than 16777216, half of grpc.max-message-size-bytes, is not sent"
            failure.code.value shouldBe "(own text)"
            withClue("only the empty request was measured") { rig.measured shouldBe listOf(0) }
            rig.reads shouldBe 0
            rig.query.requests.shouldBeEmpty()
        }

        "the bytes of a decide are added up without keeping its rows" {
            val passing = PassingRows(200)
            val rig = Rig(1000)
            rig.replace(writing(200, rows = passing)).failure!!.message shouldContain "need a message of at least"
            withClue("a row that the sum has gone past can be collected") { passing.heldAtTheEnd shouldBeLessThan 5 }
        }

        "a decide whose replacing request is half of the limit is written, and one byte more is not sent" {
            val size = replacing(20).serializedSize
            for (there in listOf(0, 20)) {
                val well = Rig(size * 2, there)
                withClue("$there there") { well.replace(writing(20)).failure shouldBe null }
                well.query.requests.size shouldBe 1

                val over = Rig(size * 2 - 1, there)
                val kept = over.replace(writing(20))
                kept.failure!!.message shouldBe
                    "the recipe $NAME gave 20 verdicts that need a message of $size bytes to be " +
                    "replaced, and a decide of more than ${size - 1}, half of grpc.max-message-size-bytes, is not sent"
                kept.failure!!.code.value shouldBe "(own text)"
                kept.outcome() shouldBe "not_written"
                over.reads shouldBe 0
                over.query.requests.shouldBeEmpty()
            }
        }

        "letters outside ASCII count as they travel, and not as the plan has them" {
            val request = replacing(20, "ž".repeat(200))
            request.serializedSize shouldBeGreaterThan request.source.length + 8000
            val rig = Rig(request.source.length * 2 + 2)
            val said = rig.replace(writing(20, "ž".repeat(200))).failure!!.message
            val least = checkNotNull(AT_LEAST.find(said)) { said }.groupValues[1].toInt()
            least shouldBeGreaterThan request.source.length + 8000
            least shouldBeLessThan request.serializedSize
            rig.query.requests.shouldBeEmpty()
        }

        "the rows of an entry before count in the real request: up to the whole limit it is sent, over it it is not" {
            val real =
                Rig(Int.MAX_VALUE, there = 200)
                    .also { it.replace(writing(1)).failure shouldBe null }
                    .query.requests
                    .single()
                    .serializedSize
            replacing(1).serializedSize shouldBeLessThan real / 10

            // More than half: it is what takes the earlier rows away.
            val whole = Rig(real, there = 200)
            whole.replace(writing(1)).failure shouldBe null
            whole.query.requests.size shouldBe 1

            val over = Rig(real - 1, there = 200)
            val kept = over.replace(writing(1))
            kept.failure!!.message shouldBe
                "the verdicts of the recipe $NAME were not kept: a message of $real bytes is over the limit of " +
                "${real - 1} bytes (grpc.max-message-size-bytes)"
            kept.failure!!.code.value shouldBe "(own text)"
            kept.outcome() shouldBe "not_written"
            over.reads shouldBe 1
            over.query.requests.shouldBeEmpty()
        }

        "an answer that is refused for its size ends the step at once, and the rows may be there" {
            val rig = Rig(1_000_000) { throw refused("gRPC message exceeds maximum size 1000000: 1000001") }
            val kept = rig.replace(writing(1))
            kept.failure!!.message shouldBe
                "the verdicts of the recipe $NAME were not kept: a message of 1000001 bytes is over the limit of " +
                "1000000 bytes (grpc.max-message-size-bytes)"
            kept.outcome() shouldBe "no_answer"
            rig.query.requests.size shouldBe 1
            rig.time shouldBe 0
        }

        "the same status without those words is sent again" {
            var refusals = 0
            val rig =
                Rig(1_000_000) {
                    if (refusals++ < 2) throw refused("too many requests")
                    written(it)
                }
            rig.replace(writing(1)).failure shouldBe null
            rig.query.requests.size shouldBe 3
        }

        "a read of the step's rows that is refused for its size ends the step at once" {
            val said = "a message of 11 bytes is over the limit of 10 bytes (grpc.max-message-size-bytes)"
            val rig =
                Rig(
                    1_000_000,
                    onRead = {
                        throw AutomationException(
                            ErrorCode.DOOR_REFUSED,
                            said,
                            buildJsonObject { put("code", "message-too-large") },
                        )
                    },
                )
            val kept = rig.replace(writing(1))
            kept.failure!!.message shouldBe "the verdicts of the recipe $NAME were not kept: $said"
            kept.outcome() shouldBe "not_written"
            rig.reads shouldBe 1
        }
    })

/**
 * Makes each row when it is asked for, and counts at the last one how many of the earlier rows somebody holds. What is
 * watched is the name of the key's column, a text of its own in each row: a message keeps it as it is.
 */
private class PassingRows(
    override val size: Int,
) : AbstractList<VerdictRow>() {
    private val names = mutableListOf<WeakReference<String>>()
    var heldAtTheEnd = -1
        private set

    override fun get(index: Int): VerdictRow {
        if (index == size - 1) {
            System.gc()
            heldAtTheEnd = names.count { it.get() != null }
        }
        val name = "block_id".toCharArray().concatToString()
        names += WeakReference(name)
        val candidate = JsonObject(mapOf(name to JsonPrimitive(1000 + index)))
        return VerdictRow(candidate, 0, "keep", "it is owed", JsonObject(emptyMap()))
    }
}

private const val NAME = "release_payment_block"
private val AT_LEAST = Regex("need a message of at least (\\d+) bytes to be replaced")

private fun refused(text: String) = Status.RESOURCE_EXHAUSTED.withDescription(text).asRuntimeException()

private fun written(rows: Int): ResultBatch {
    val columns =
        listOf(ManifestColumn("seq", "int"), ManifestColumn("rows_affected", "bigint"), ManifestColumn("prior", "text"))
    val answer = ArrowTables.encode(Table(columns, List(rows) { listOf(it.toLong(), 1L, null) }))
    return ResultBatch.newBuilder().setArrowIpc(ByteString.copyFrom(answer)).build()
}

/** Keeps the requests that leave, and answers each by its number of rows. */
private class Sent(
    override val maxMessageBytes: Int,
    private val answer: (Int) -> ResultBatch,
) : QueryRun {
    val requests = mutableListOf<RunRequest>()

    override fun run(request: RunRequest): Flow<ResultBatch> =
        flow {
            requests += request
            val plan = PlanNode.parseFrom(request.source.toByteArray(Charsets.ISO_8859_1))
            emit(answer(plan.rowWrites.rowsCount))
        }
}
