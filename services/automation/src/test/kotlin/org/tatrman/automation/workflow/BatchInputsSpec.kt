// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.RecipePiece
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.PartsDoor
import org.tatrman.automation.runner.Table
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.automation.staging.StagingRefused
import org.tatrman.automation.staging.StagingStore
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.util.HexFormat
import java.util.UUID
import kotlin.system.measureTimeMillis

/** The rows of a decision about many candidates, as they are staged and read again. */
class BatchInputsSpec :
    StringSpec({
        val staging = LocalStagingStore(Files.createTempDirectory("batch-inputs"))
        val long = Duration.ofSeconds(20)

        fun ref() = "runs/${UUID.randomUUID()}/steps/verdicts.1.inputs.jsonl"

        fun stored(put: () -> Unit): StagingStore =
            object : StagingStore by staging {
                override fun putIfAbsent(
                    path: String,
                    bytes: ByteArray,
                ): Boolean {
                    put()
                    return true
                }
            }

        "a value of every type is the same when it is read from the store" {
            val columns =
                listOf("int", "decimal", "float", "bool", "text", "date", "timestamp", "timestamptz")
                    .map { ManifestColumn("a_$it", it) }
            val rows =
                listOf(
                    listOf(
                        9_007_199_254_740_993L,
                        "12345678901234567890.10".toBigDecimal(),
                        0.1,
                        false,
                        "a \"quoted\"\\ line\r\nand another\u2028 ž 😀 \t",
                        LocalDate.parse("2026-02-28"),
                        LocalDateTime.parse("2026-02-28T23:59:59.123456"),
                        OffsetDateTime.parse("2026-02-28T21:59:59Z"),
                    ),
                    listOf(-1L, "7.5".toBigDecimal(), Double.NEGATIVE_INFINITY, true, "", null, null, null),
                    listOf(null, "7".toBigDecimal(), Double.NaN, null, null, null, null, null),
                )
            val parts =
                mapOf(
                    "p_1" to Table(columns, rows),
                    "none" to Table(columns.take(1), emptyList()),
                    "p_2" to Table(columns.take(2), rows.map { it.take(2) }),
                )
            val ref = ref()
            val said = BatchInputs(parts, Long.MAX_VALUE).stage(staging, ref, long)
            val bytes = staging.get(ref)
            BatchInputs.tables(bytes) shouldBe parts
            said shouldBe
                JsonObject(
                    mapOf(
                        "ref" to JsonPrimitive(ref),
                        "rows" to JsonPrimitive(6),
                        "bytes" to JsonPrimitive(bytes.size),
                        "sha256" to
                            JsonPrimitive(
                                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                            ),
                    ),
                )
        }

        "what has as many bytes as the bound is kept, and with one more it is not, and nothing is written" {
            val parts =
                mapOf(
                    "p" to
                        Table(
                            listOf(ManifestColumn("id", "int"), ManifestColumn("name", "text")),
                            (1L..50L).map { listOf(it, "ž\n$it") },
                        ),
                )
            val whole = ref()
            BatchInputs(parts, Long.MAX_VALUE).stage(staging, whole, long)
            val size = staging.get(whole).size.toLong()
            BatchInputs(parts, size).stage(staging, ref(), long).keys shouldBe setOf("ref", "rows", "bytes", "sha256")
            var puts = 0
            val said = BatchInputs(parts, size - 1).stage(stored { puts++ }, ref(), long)
            said.getValue("notKept") shouldBe JsonPrimitive(true)
            said.getValue("bytes") shouldBe JsonPrimitive(size)
            said.text("why") shouldContain "at most ${size - 1}"
            puts shouldBe 0
        }

        "a store that refuses, fails or does not answer keeps nothing, and its own text is not in the record" {
            val parts = mapOf("p" to Table(listOf(ManifestColumn("id", "int")), listOf(listOf(1L))))
            for (put in listOf(
                { throw StagingRefused("the store refuses its 9 bytes", IOException("$HOST is full")) },
                { error("$HOST is away") },
                { Thread.sleep(60_000) },
            )) {
                lateinit var said: JsonObject
                measureTimeMillis {
                    said = BatchInputs(parts, 1_000).stage(stored(put), ref(), Duration.ofMillis(300))
                } shouldBeLessThan 10_000
                withClue("$said") {
                    said.getValue("notKept") shouldBe JsonPrimitive(true)
                    said.text("why") shouldBe "the staging store did not take them"
                    "$said" shouldNotContain HOST
                }
            }
        }

        "a memory that runs out while they are kept ends nothing" {
            val parts = mapOf("p" to Table(listOf(ManifestColumn("id", "int")), listOf(listOf(1L))))
            for (put in listOf(
                { throw OutOfMemoryError("Java heap space") },
                { throw IOException("the client broke", OutOfMemoryError("Java heap space")) },
            )) {
                val said = BatchInputs(parts, 1_000).stage(stored(put), ref(), long)
                said.getValue("notKept") shouldBe JsonPrimitive(true)
                said.text("why") shouldBe "the service had no memory left for them"
            }
            // Also while their text is made, before the store is asked.
            val broken = Table(listOf(ManifestColumn("id", "int")), Breaking())
            val said = BatchInputs(mapOf("p" to broken), 1_000).stage(stored { error("not reached") }, ref(), long)
            said.text("why") shouldBe "the service had no memory left for them"
        }

        "rows with a value that no text has are not kept, and that fails nothing" {
            val parts = mapOf("p" to Table(listOf(ManifestColumn("id", "int")), listOf(listOf(5))))
            val said = BatchInputs(parts, 1_000).stage(staging, ref(), long)
            said.getValue("notKept") shouldBe JsonPrimitive(true)
            said.text("why") shouldContain "of a type that no text has"
        }

        val bundle = WorkflowBundles.load(WorkflowBundles.compiledNow())
        val caller = Caller("svc", "svc", emptySet(), TokenKind.SERVICE, "")
        val identity = RunIdentity(caller, RunAsRef.Caller, "svc", credential = null)

        fun decide(
            door: PartsDoor,
            name: String,
            recipe: RecipePiece,
            key: Map<String, BoundValue>? = null,
        ) = Decisions(door, 1_000, 1_000_000, Long.MAX_VALUE).decide(
            DecisionAsk(
                name,
                "sha256:f",
                recipe,
                CallScope(UUID.randomUUID(), "hero", identity),
                "verdicts",
                bundle.modelFp,
                key,
                Instant.parse("2026-01-02T03:04:05Z"),
                long,
            ),
        )

        /** The batch's record as the ledger gives it back, and its rows as the store does. */
        fun Decided.kept(
            name: String,
            recipe: RecipePiece,
        ): RecordedDecision {
            val ref = ref()
            checkNotNull(inputs).stage(staging, ref, long)
            return RecordedDecision(
                name,
                recipe,
                Json.parseToJsonElement("$record").jsonObject,
                BatchInputs.tables(staging.get(ref)),
            )
        }

        val nowhere = PartsDoor()

        "each candidate of a batch is decided again as the batch decided it, and nothing is read" {
            val payments =
                PartsDoor(
                    listOf("block_id", "order_number", "state", "customer") to
                        listOf(
                            listOf(1L, 10L, "active", 7L),
                            listOf(2L, 20L, "active", 8L),
                            listOf(3L, 30L, "removed", 9L),
                        ),
                    listOf("block_id", "customer", "invoice_id", "open_amount") to
                        listOf(
                            listOf(1L, 7L, 100L, "90.00".toBigDecimal()),
                            listOf(1L, 7L, 101L, "20.5".toBigDecimal()),
                            listOf(2L, 8L, 102L, null),
                        ),
                )
            val lines =
                PartsDoor(
                    listOf("line_id", "quantity", "item") to listOf(listOf(1L, 5L, 1L), listOf(2L, 5L, 2L)),
                    listOf("line_id", "low", "high") to listOf(listOf(1L, 6L, 9L)),
                )
            val notices =
                PartsDoor(
                    listOf("block_id", "order_number", "state") to
                        listOf(listOf(1L, 95_000L, "active"), listOf(2L, 0L, "removed")),
                )
            for ((name, door, count) in listOf(
                Triple("release_payment_block", payments, 3),
                Triple("line_fits", lines, 2),
                // No row of its table is for the second one: it has a verdict without a route.
                Triple("notify_block", notices, 2),
            )) {
                val recipe = bundle.pieces.getValue(name).recipe!!
                val batch = decide(door, name, recipe)
                ("inputs" in batch.record) shouldBe false
                val kept = batch.kept(name, recipe)
                val candidates = batch.verdicts.rows.groupBy { it.candidate }
                withClue(name) { candidates.size shouldBe count }
                for ((candidate, rows) in candidates) {
                    withClue("$name $candidate") {
                        val key = checkNotNull(kept.candidate(candidate))
                        val again = Decisions(nowhere, 1_000, 1_000_000, Long.MAX_VALUE).again(kept, key, long)!!
                        again.verdicts.rows shouldBe rows
                        again.explained.size shouldBe 1
                    }
                }
                val other = JsonObject(mapOf(recipe.recipe.keyColumns.single() to JsonPrimitive(99)))
                Decisions(nowhere, 1_000, 1_000_000, Long.MAX_VALUE)
                    .again(kept, checkNotNull(kept.candidate(other)), long)!!
                    .found shouldBe false
            }
        }

        "a key is a candidate's only with the columns of the recipe, each with a value of its type" {
            val recipe = bundle.pieces.getValue("still_blocked").recipe!!
            val kept = RecordedDecision("still_blocked", recipe, JsonObject(emptyMap()), emptyMap())

            fun key(text: String) = kept.candidate(Json.parseToJsonElement(text).jsonObject)
            for (no in listOf(
                "{}",
                """{"block": 1}""",
                """{"block_id": 1, "order_number": 2}""",
                """{"block_id": null}""",
                """{"block_id": "1"}""",
                """{"block_id": 1.5}""",
                """{"block_id": [1]}""",
            )) {
                withClue(no) { key(no) shouldBe null }
            }
            key("""{"block_id": 2.0}""")!!.mapValues { it.value.value } shouldBe mapOf("block_id" to 2L)
        }

        "a decision by a key keeps its rows in its record, and has none for the store" {
            val recipe = bundle.pieces.getValue("still_blocked").recipe!!
            val door = PartsDoor(listOf("block_id", "order_number", "state") to listOf(listOf(1L, 10L, "active")))
            val decided = decide(door, "still_blocked", recipe, mapOf("block_id" to BoundValue("int", 1L)))
            ("inputs" in decided.record) to decided.inputs shouldBe (true to null)
        }
    })

/** Stands for what the installation has set up, and no caller may read. */
private const val HOST = "store.internal"

private fun JsonObject.text(name: String) = (getValue(name) as JsonPrimitive).content

/** One row that is there to be counted, and for which there is no memory when it is written. */
private class Breaking : AbstractList<List<Any?>>() {
    private var reads = 0
    override val size = 1

    override fun get(index: Int): List<Any?> =
        if (reads++ == 0) listOf(1L) else throw OutOfMemoryError("Java heap space")
}
