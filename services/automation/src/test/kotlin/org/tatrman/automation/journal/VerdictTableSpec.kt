// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.journal

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.cibseven.bpm.engine.OptimisticLockingException
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.ManifestVerdictSchema
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorRead
import org.tatrman.automation.runner.DoorWrite
import org.tatrman.automation.runner.DoorWriteFailure
import org.tatrman.automation.runner.ReadResult
import org.tatrman.automation.runner.Table
import org.tatrman.automation.runner.WriteResult
import org.tatrman.automation.workflow.CallScope
import org.tatrman.automation.workflow.Refusal
import org.tatrman.automation.workflow.VerdictRow
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.RowWriteOp
import org.tatrman.plan.v1.SchemaCode
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** What leaves for the verdict table, and what each answer to it means. */
class VerdictTableSpec :
    StringSpec({
        val bundle = WorkflowBundles.load(WorkflowBundles.compiledNow())
        val caller = Caller("svc", "svc", emptySet(), TokenKind.SERVICE, "")
        val scope =
            CallScope(UUID.randomUUID(), "hero", RunIdentity(caller, RunAsRef.Caller, "svc-decider", credential = null))
        val start = Instant.parse("2026-01-02T03:04:05Z")
        val sent = Instant.parse("2026-01-02T03:04:09.123456789Z")

        fun schema(
            vararg columns: Pair<String, String>,
            entity: String = NAME + "_verdict",
        ) = ManifestVerdictSchema(
            entity,
            columns.map { (name, type) ->
                buildJsonObject {
                    put("name", name)
                    put("type", type)
                }
            },
        )
        val shape =
            arrayOf(
                "run" to "text",
                "step" to "text",
                "block_id" to "int",
                "ordinal" to "int",
                "route" to "text",
                "refused" to "text",
                "as_of" to "timestamp",
                "verdict_reason" to "text",
                "amount_owed" to "decimal(12,2)",
                "parameters_fp" to "text",
                "run_as" to "text",
                "written_at" to "timestamp",
            )

        fun row(
            block: Int,
            amount: JsonElement = Json.parseToJsonElement("110.50"),
            ordinal: Int = 0,
        ) = VerdictRow(
            JsonObject(mapOf("block_id" to JsonPrimitive(block))),
            ordinal,
            "keep",
            "it is owed",
            buildJsonObject { put("amount_owed", amount) },
        )

        fun writing(
            rows: List<VerdictRow> = listOf(row(1)),
            schema: ManifestVerdictSchema = schema(*shape),
        ) = VerdictWrite(
            bundle,
            NAME,
            bundle.pieces
                .getValue(NAME)
                .recipe!!
                .recipe
                .copy(verdictSchema = schema),
            "sha256:values",
            scope,
            "each/verdict",
            2,
            start,
            rows,
        )

        /** Time passes only where it is waited. */
        class Rig(
            val door: TableDoor = TableDoor(),
            writable: Set<String> = setOf("hero/automation_db"),
            ceiling: Int = 1000,
            entries: VerdictEntries = VerdictEntries { _, _ -> true },
            /** What each wait gets more, 1 for half of it. */
            chance: () -> Double = { 0.0 },
        ) {
            var time = 0L
            val pauses = mutableListOf<Long>()
            private val table =
                VerdictTable(door, entries, writable, ceiling, { sent }, { time }, chance) {
                    pauses += it.toMillis()
                    time += it.toNanos()
                }

            fun replace(
                write: VerdictWrite = writing(),
                time: Duration = Duration.ofSeconds(20),
            ) = table.replace(write, time)
        }

        fun VerdictsKept.outcome() = record.getValue("outcome").jsonPrimitive.content

        fun VerdictsKept.lost() =
            record["lost"]
                ?.jsonArray
                .orEmpty()
                .map {
                    it.jsonObject
                        .getValue("outcome")
                        .jsonPrimitive.content
                }

        "the rows that the step has are deleted by their whole key, and the new ones inserted, in one request" {
            val rig = Rig(TableDoor(listOf(listOf(1L, 0L, WRITTEN), listOf(7L, 1L, WRITTEN))))
            val kept = rig.replace(writing(listOf(row(1), row(2))))
            kept.failure shouldBe null
            kept.outcome() shouldBe "written"

            val read = rig.door.reads.single()
            read.sql shouldBe
                "SELECT \"block_id\", \"ordinal\", CAST(\"written_at\" AS VARCHAR) AS \"written_at\" " +
                "FROM \"${NAME}_verdict\" WHERE \"run\" >= :run AND \"run\" <= :run AND \"step\" >= :step AND \"step\" <= :step"
            read.bindings.mapValues { it.value.value } shouldBe
                mapOf("run" to scope.run.toString(), "step" to "each/verdict")
            read.storage shouldBe "automation_db"
            read.identity shouldBe scope.identity

            val write = rig.door.writes.single()
            write.storage shouldBe "automation_db"
            write.identity shouldBe scope.identity
            val rows = write.rows.rowsList
            rows.map { it.op } shouldContainExactly
                listOf(RowWriteOp.DELETE, RowWriteOp.DELETE, RowWriteOp.INSERT, RowWriteOp.INSERT)
            rows.map { it.target.schemaCode to it.target.name }.distinct() shouldBe
                listOf(SchemaCode.ER to "${NAME}_verdict")
            write.where(0) shouldBe
                mapOf(
                    "run" to "${scope.run}",
                    "step" to "each/verdict",
                    "block_id" to "1",
                    "ordinal" to "0",
                    "written_at" to "2026-01-02T03:04:07.120001",
                )
            write.where(1).getValue("block_id") shouldBe "7"
            write.values(2) shouldBe
                mapOf(
                    "run" to "${scope.run}",
                    "step" to "each/verdict",
                    "block_id" to "1",
                    "ordinal" to "0",
                    "route" to "keep",
                    "refused" to null,
                    "as_of" to "2026-01-02T03:04:05",
                    "verdict_reason" to "it is owed",
                    "amount_owed" to "110.5",
                    "parameters_fp" to "sha256:values",
                    "run_as" to "svc-decider",
                    "written_at" to "2026-01-02T03:04:09.123456",
                )
        }

        "a refused candidate has a row that says why, and no route" {
            val rig = Rig()
            val refused = Refusal("value_missing", listOf("amount_owed"))
            val row =
                VerdictRow(
                    JsonObject(mapOf("block_id" to JsonPrimitive(3))),
                    0,
                    null,
                    null,
                    buildJsonObject {},
                    refused,
                )
            rig.replace(writing(listOf(row))).failure shouldBe null
            val values =
                rig.door.writes
                    .single()
                    .values(0)
            values.getValue("route") shouldBe null
            values.getValue("refused") shouldBe refused.json().toString()
        }

        "nothing to delete and nothing to insert is no request" {
            val rig = Rig()
            rig.replace(writing(emptyList())).failure shouldBe null
            rig.door.reads.size shouldBe 1
            rig.door.writes.shouldBeEmpty()
        }

        "every value goes with its own row, and none beside the plan" {
            val rig = Rig(TableDoor(listOf(listOf(1L, 0L, WRITTEN))))
            rig.replace(writing(listOf(row(1), row(2)))).failure shouldBe null
            rig.door.writes
                .single()
                .parameters shouldBe emptyList()
        }

        "an evaluation without rows clears what an entry before it left" {
            val rig = Rig(TableDoor(listOf(listOf(1L, 0L, WRITTEN))))
            rig.replace(writing(emptyList())).failure shouldBe null
            rig.door.writes
                .single()
                .rows.rowsList
                .map { it.op } shouldBe listOf(RowWriteOp.DELETE)
        }

        "a send after a lost answer reads again, so a request that was committed is replaced" {
            val door = TableDoor()
            door.answers += {
                door.rows = listOf(listOf(1L, 0L, WRITTEN))
                throw DoorWriteFailure.Unknown("worker_stream_failed", "gone")
            }
            val rig = Rig(door)
            val kept = rig.replace()
            kept.failure shouldBe null
            kept.outcome() shouldBe "written"
            kept.lost() shouldBe listOf("no_answer")
            door.reads.size shouldBe 2
            door.writes.map { w -> w.rows.rowsList.map { it.op } } shouldContainExactly
                listOf(listOf(RowWriteOp.INSERT), listOf(RowWriteOp.DELETE, RowWriteOp.INSERT))
            rig.pauses shouldBe listOf(200L)
        }

        "without an answer it is sent again, with longer pauses up to 5 s, until the step's time is over" {
            val door = TableDoor()
            door.always = { throw DoorWriteFailure.Unknown("query_failed", "gone from db1") }
            val rig = Rig(door)
            val kept = rig.replace(time = Duration.ofSeconds(30))
            kept.failure!!.code.value shouldBe "deadline-exceeded"
            kept.outcome() shouldBe "no_answer"
            // 26.2 s; one more wait would end after the step's time.
            rig.pauses shouldBe listOf(200L, 400L, 800L, 1_600L, 3_200L, 5_000L, 5_000L, 5_000L, 5_000L)
            door.writes.size shouldBe rig.pauses.size + 1
        }

        "a write that query has no room for is sent as long as the step has time, and never waits longer than 7.5 s" {
            val door = TableDoor()
            door.always = { throw DoorWriteFailure.Refused("query_unavailable", "no room") }
            val rig = Rig(door, chance = { 0.999 })
            val kept = rig.replace(time = Duration.ofSeconds(120))
            kept.outcome() shouldBe "not_written"
            rig.pauses.max() shouldBe 7_497L
            (120_000L - rig.pauses.sum() <= 7_500L) shouldBe true
        }

        "a pause is measured as it was drawn: a longer one does not begin when the time ends within it" {
            for ((chance, sends) in listOf(0.0 to 2, 0.9 to 1)) {
                val door = TableDoor()
                door.always = { throw DoorWriteFailure.Refused("query_unavailable", "no room") }
                Rig(door, chance = { chance }).replace(time = Duration.ofMillis(250))
                withClue("chance $chance") { door.writes.size shouldBe sends }
            }
        }

        "a run that is cancelled during a pause sends nothing after it" {
            val door = TableDoor()
            door.always = { throw DoorWriteFailure.Refused("query_unavailable", "no room") }
            val rig = Rig(door, entries = { _, again -> !again })
            val kept = rig.replace()
            kept.outcome() shouldBe "not_written"
            kept.failure!!.message shouldBe "nothing more is sent for this run"
            rig.pauses shouldBe listOf(200L)
            door.writes.size shouldBe 1
        }

        "a failed row is sent once more, and a second failure fails the step" {
            val once = TableDoor()
            once.answers += { throw DoorWriteFailure.RowFailed(0, "worker_execution_failed", "duplicate") }
            Rig(once).replace().failure shouldBe null
            once.writes.size shouldBe 2

            val always = TableDoor()
            always.always = { throw DoorWriteFailure.RowFailed(0, "worker_execution_failed", "duplicate") }
            val kept = Rig(always).replace()
            kept.failure!!.code.value shouldBe "worker_execution_failed"
            kept.outcome() shouldBe "not_written"
            always.writes.size shouldBe 2
        }

        "a policy's refusal fails the step at once; after a lost answer the rows may still be there" {
            val door = TableDoor()
            door.always = { throw DoorWriteFailure.Refused("access_denied", "no") }
            val kept = Rig(door).replace()
            kept.failure!!.code.value shouldBe "access_denied"
            kept.outcome() shouldBe "not_written"
            door.writes.size shouldBe 1

            val later = TableDoor()
            later.answers += { throw DoorWriteFailure.Unknown("query_failed", "gone") }
            later.always = { throw DoorWriteFailure.Refused("access_denied", "no") }
            val after = Rig(later).replace()
            after.failure!!.code.value shouldBe "access_denied"
            after.outcome() shouldBe "no_answer"
        }

        "an identity provider that is away is asked again" {
            val door = TableDoor()
            door.answers += { throw DoorWriteFailure.Refused("identity-unavailable", "away") }
            Rig(door).replace().failure shouldBe null
            door.writes.size shouldBe 2
        }

        "a read that the policy refuses fails the step, and nothing is written" {
            val door = TableDoor()
            door.onRead = {
                throw AutomationException(
                    ErrorCode.DOOR_REFUSED,
                    "no",
                    buildJsonObject { put("code", "access_denied") },
                )
            }
            val kept = Rig(door).replace()
            kept.failure!!.code.value shouldBe "access_denied"
            door.reads.size shouldBe 1
            door.writes.shouldBeEmpty()
        }

        "keys that may not be all there are fail the step" {
            for ((rig, why) in listOf(
                Rig(TableDoor(listOf(listOf(1L, 0L, WRITTEN), listOf(2L, 0L, WRITTEN))), ceiling = 2) to "the ceiling",
                Rig(TableDoor(warnings = setOf("top_n_applied"))) to "a cut",
                Rig(TableDoor(warnings = setOf("security_predicate_applied"))) to "a row policy",
            )) {
                withClue(why) {
                    rig.replace().failure!!.message shouldContain "could not be read whole"
                    rig.door.writes.shouldBeEmpty()
                }
            }
        }

        "a time with an offset is written as the same moment in UTC" {
            for ((type, given, bound) in listOf(
                Triple("timestamp", "2026-01-02T00:30:00+02:00", "2026-01-01T22:30"),
                Triple("timestamptz", "2026-02-28T20:15:30.250-05:00", "2026-03-01T01:15:30.250"),
                Triple("timestamp", "2026-03-01T00:30:00Z", "2026-03-01T00:30"),
                Triple("timestamp", "2026-03-01T00:30:00", "2026-03-01T00:30"),
            )) {
                withClue(given) {
                    VerdictValues.literal("r", "at", type, JsonPrimitive(given)).datetimeValue shouldBe bound
                }
            }
        }

        "more rows than could be read back are not sent" {
            val full = Rig(ceiling = 2)
            val kept = full.replace(writing(listOf(row(1), row(1, ordinal = 1))))
            kept.failure!!.message shouldContain
                "gave 2 verdicts, and a decide of 2 (query.maxLimit) or more is not sent"
            kept.outcome() shouldBe "not_written"
            full.door.reads.shouldBeEmpty()
            full.door.writes.shouldBeEmpty()

            val below = Rig(ceiling = 3)
            below.replace(writing(listOf(row(1), row(1, ordinal = 1)))).failure shouldBe null
            below.door.writes.size shouldBe 1
        }

        "a storage that takes no rows is not asked" {
            for (rig in listOf(Rig(writable = emptySet()), Rig(writable = setOf("hero/erp_db")))) {
                rig.replace().failure!!.message shouldContain "not-writable"
                rig.door.reads.shouldBeEmpty()
                rig.door.writes.shouldBeEmpty()
            }
            val unlisted = Rig()
            unlisted.replace(writing(schema = schema(*shape, entity = "elsewhere"))).failure!!.message shouldContain
                "not-writable"
            unlisted.door.reads.shouldBeEmpty()
        }

        "an entry that is over sends nothing, and one that was overtaken has no answer" {
            val over = Rig(entries = { _, _ -> false })
            val kept = over.replace()
            kept.failure shouldBe null
            kept.outcome() shouldBe "not_sent"
            over.door.writes.shouldBeEmpty()

            val overtaken = Rig(entries = { _, _ -> throw OptimisticLockingException("another") })
            shouldThrow<OptimisticLockingException> { overtaken.replace() }
            overtaken.door.writes.shouldBeEmpty()
        }

        "a number that the table would not hold exactly fails the step" {
            val exact = Rig()
            exact.replace(writing(listOf(row(1, Json.parseToJsonElement("1234567890123.4500"))))).failure shouldBe null
            val long = Rig()
            long
                .replace(writing(listOf(row(1, Json.parseToJsonElement("1234567890123.4567")))))
                .failure!!
                .message shouldContain "amount_owed has more than 15 digits"
            long.door.writes.shouldBeEmpty()
        }

        "a value that the table has no column for fails the step" {
            val rig = Rig()
            val columns = shape.filter { it.first != "amount_owed" }.toTypedArray()
            rig.replace(writing(schema = schema(*columns))).failure!!.message shouldContain "has no column amount_owed"
            rig.door.writes.shouldBeEmpty()
        }

        "a recipe of a build without a place for the step is told apart" {
            VerdictTable.fits(writing().recipe) shouldBe true
            for (gone in listOf(setOf("step", "ordinal"), setOf("step"), setOf("ordinal"))) {
                val old = shape.filter { it.first !in gone }.toTypedArray()
                withClue("$gone") { VerdictTable.fits(writing(schema = schema(*old)).recipe) shouldBe false }
            }
            VerdictTable.fits(writing().recipe.copy(verdictSchema = null)) shouldBe false
        }
    })

private const val NAME = "release_payment_block"

/** A time as PostgreSQL casts it to text. */
private const val WRITTEN = "2026-01-02 03:04:07.120001"

/** A door to one verdict table: [rows] are the keys it reads. */
private class TableDoor(
    @Volatile var rows: List<List<Any?>> = emptyList(),
    private val warnings: Set<String> = emptySet(),
) : Door {
    val reads = mutableListOf<DoorRead>()
    val writes = mutableListOf<DoorWrite>()

    /** What the next writes meet, one each; then [always]. */
    val answers = ArrayDeque<() -> Unit>()
    var always: () -> Unit = {}
    var onRead: () -> Unit = {}

    override suspend fun read(read: DoorRead): ReadResult {
        reads += read
        onRead()
        return ReadResult(Table(read.columns, rows), warnings)
    }

    override suspend fun write(write: DoorWrite): WriteResult {
        writes += write
        (answers.removeFirstOrNull() ?: always)()
        return WriteResult(write.rows.rowsList.map { 1L }, write.rows.rowsList.map { null })
    }
}

private fun bound(at: Expression): String? {
    at.exprCase shouldBe Expression.ExprCase.LITERAL
    val value = at.literal
    return when {
        value.isNull -> null
        value.hasIntValue() -> "${value.intValue}"
        value.hasFloatValue() -> "${value.floatValue}"
        value.hasDatetimeValue() -> value.datetimeValue
        else -> value.stringValue
    }
}

private fun DoorWrite.where(row: Int): Map<String, String?> {
    val all = rows.getRows(row).where.function
    all.operation shouldBe "and"
    return all.operandsList.associate {
        it.function.operation shouldBe "eq"
        it.function
            .getOperands(0)
            .columnRef.name to bound(it.function.getOperands(1))
    }
}

private fun DoorWrite.values(row: Int): Map<String, String?> =
    rows.getRows(row).valuesList.associate { it.name to bound(it.value) }
