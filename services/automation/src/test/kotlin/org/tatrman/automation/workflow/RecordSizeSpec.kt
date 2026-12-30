// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.OwnTemporaryFiles
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.RecipePiece
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.PartsDoor
import java.io.File
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** Whether the record of a decision by a key keeps the rows it was given, and the number of bytes it says when it does not. */
class RecordSizeSpec :
    StringSpec({
        fun table(seed: Int): (Long) -> JsonObject {
            val random = Random(seed)
            val blocks = List(seed.coerceAtMost(1)) { listOf(1L, 10L, ODD.random(random), 7L) + values(random) }
            val invoices = List(seed * 3) { listOf(1L, 7L, it.toLong(), BigDecimal("20.50")) + values(random) }
            return { keep -> TYPED.decide(blocks, invoices, keep).record }
        }

        fun bytes(kept: JsonElement) = kept.toString().toByteArray().size

        "rows that are not kept are told by the exact number of bytes they would have" {
            for (seed in 0..20) {
                withClue("seed $seed") {
                    val record = table(seed)
                    val whole = record(Long.MAX_VALUE)
                    val none = record(0)
                    for (part in listOf("inputs", "explain")) {
                        none.getValue(part) shouldBe notKept(whole.getValue(part))
                    }
                }
            }
        }

        "rows of as many values as the bound are kept, and with one more they are not, however few their bytes are" {
            val blocks = listOf(listOf(1L, 10L, "active", 7L) + values(Random(1)))
            val invoices = List(3) { listOf(1L, 7L, it.toLong(), BigDecimal("20.50")) + values(Random(it)) }

            fun record(most: Long) = TYPED.decide(blocks, invoices, Long.MAX_VALUE, most).record.getValue("inputs")
            val kept = record(Long.MAX_VALUE)
            valuesOf(kept.jsonObject) shouldBe 48
            record(48) shouldBe kept
            record(47) shouldBe notKept(kept)
        }

        "what has as many bytes as the bound is kept, and with one more it is not" {
            val record = table(5)
            for (part in listOf("inputs", "explain")) {
                val kept = record(Long.MAX_VALUE).getValue(part)
                val bytes = bytes(kept)
                withClue("$part, $bytes bytes") {
                    record(bytes + 1L).getValue(part) shouldBe kept
                    record(bytes.toLong()).getValue(part) shouldBe kept
                    record(bytes - 1L).getValue(part) shouldBe notKept(kept)
                }
            }
        }

        "a value that no text has fails the decision with the same words, wherever it is and whatever the bound" {
            // The database takes it, as a number.
            val strange: Any = 5
            val block = listOf(1L, 10L, "active", 7L)
            val invoice = listOf(1L, 7L, 100L, BigDecimal("20.50"))
            val none = List<Any?>(COLUMNS.size) { null }
            val inBlocks = listOf(listOf(1L, strange, "active", 7L) + none) to listOf(invoice + none)
            val inLast = listOf(block + none) to listOf(invoice + none, listOf(1L, 7L, strange, null) + none)
            for ((blocks, invoices) in listOf(inBlocks, inLast)) {
                for (keep in listOf(0L, Long.MAX_VALUE)) {
                    val failed = shouldThrow<NotDecided> { TYPED.decide(blocks, invoices, keep) }
                    failed.message shouldBe "it gives a value of a type that no text has"
                    failed.record.containsKey("inputs") shouldBe false
                }
            }
        }

        "rows that are not kept take no memory of their own" {
            said(Large::class.java, Large.HEAP_MIB) shouldContain "decided 1: {\"notKept\":true,\"bytes\":"
        }

        "a decision made again from its record does not write the rows once more" {
            said(Again::class.java, Again.HEAP_MIB) shouldContain "decided again 1"
        }
    }) {
    /** The rows are small, and written out they take more than half of the heap. */
    object Again {
        const val HEAP_MIB = 192

        @JvmStatic
        fun main(args: Array<String>) {
            val sized = Sized(List(60) { ManifestColumn("n_$it", "int") })
            val more = List(60) { 5L }
            val invoices = List(20_000) { listOf(1L, 7L, it.toLong(), null) + more }
            val record = sized.decide(listOf(listOf(1L, 10L, "active", 7L) + more), invoices, Long.MAX_VALUE).record
            println("decided: ${JsonSize.of(record.getValue("inputs"))} bytes are kept")
            println("decided again ${sized.again(record).verdicts.rows.size}")
        }
    }

    /** A decision over rows that would need more than the whole heap, were each of their texts there by itself. */
    object Large {
        const val HEAP_MIB = 128

        @JvmStatic
        fun main(args: Array<String>) {
            // Every row has the same text, so the rows themselves are small.
            val text = "x".repeat(1024 * 1024)
            val more = COLUMNS.map { if (it.type == "text") text else null }
            val invoices = List(HEAP_MIB) { listOf(1L, 7L, it.toLong(), null) + more }
            val decided = TYPED.decide(listOf(listOf(1L, 10L, "active", 7L) + more), invoices, 16_777_216)
            println("decided ${decided.verdicts.rows.size}: ${decided.record["inputs"]}")
        }
    }
}

/** What the program [main] says in a process of its own with a heap of [mib] MiB. */
internal fun said(
    main: Class<*>,
    mib: Int,
): String {
    val log = File.createTempFile("record-size", ".log")
    val java = File(System.getProperty("java.home"), "bin/java").path
    val process =
        ProcessBuilder(
            java,
            OwnTemporaryFiles.option,
            "-Xmx${mib}m",
            "-cp",
            System.getProperty("java.class.path"),
            main.name,
        ).redirectErrorStream(true)
            .redirectOutput(log)
            .start()
    try {
        withClue(log.path) { process.waitFor(180, TimeUnit.SECONDS) shouldBe true }
    } finally {
        process.destroyForcibly()
    }
    return log.readText().also { log.delete() }
}

/** The recipe of the payment blocks, with [more] columns in both of its parts. */
private class Sized(
    more: List<ManifestColumn>,
) {
    private val bundle = WorkflowBundles.load(WorkflowBundles.compiledNow())
    private val blocks = listOf("block_id", "order_number", "state", "customer") + more.map { it.name }
    private val invoices = listOf("block_id", "customer", "invoice_id", "open_amount") + more.map { it.name }

    private val piece: RecipePiece =
        bundle.pieces.getValue(RECIPE).recipe!!.let { piece ->
            val parts = piece.recipe.parts.map { it.copy(columns = it.columns + more) }
            val texts = RecipePiece.files(piece.body).associate { (file, _) -> file to piece.statement(file) }
            RecipePiece(piece.body.copy(recipe = piece.recipe.copy(parts = parts)), texts)
        }

    fun decide(
        ofBlocks: List<List<Any?>>,
        ofInvoices: List<List<Any?>>,
        keep: Long,
        values: Long = Long.MAX_VALUE,
    ): Decided {
        val caller = Caller("svc", "svc", emptySet(), TokenKind.SERVICE, "")
        val run = CallScope(UUID.randomUUID(), "hero", RunIdentity(caller, RunAsRef.Caller, "svc", credential = null))
        val key = mapOf("block_id" to BoundValue("INTEGER", 1L))
        val start = Instant.parse("2026-01-02T03:04:05Z")
        val time = Duration.ofSeconds(120)
        return Decisions(
            PartsDoor(blocks to ofBlocks, invoices to ofInvoices),
            100_000,
            keep,
            Long.MAX_VALUE,
            maxRecordValues = values,
        ).decide(DecisionAsk(RECIPE, "sha256:f", piece, run, "verdict", bundle.modelFp, key, start, time))
    }

    fun again(record: JsonObject): Decided =
        Decisions(
            PartsDoor(),
            0,
            Long.MAX_VALUE,
            Long.MAX_VALUE,
        ).again(RECIPE, piece, record, Duration.ofSeconds(120))!!
}

private const val RECIPE = "release_payment_block"

private val TYPED by lazy { Sized(COLUMNS) }

private val COLUMNS =
    listOf("text", "int", "decimal", "float", "bool", "date", "timestamp", "timestamptz")
        .map { ManifestColumn("a_$it", it) }

/** Texts of every length in UTF-8, with what JSON escapes, and halves of surrogate pairs. */
private val ODD =
    listOf(
        "",
        "plain",
        "\"quoted\" and \\ and /",
        "\b\t\n\u000B\u000C\r\u0000\u0001\u001F\u007F\u0080",
        "žluťoučký kůň",
        "€ \u2028 \uFFFF",
        "\uD83D\uDE00 and \uD83D",
        "\uDE00\uD83D",
        "\uD83D\u0000\uDE00",
    )

private fun values(random: Random): List<Any?> {
    val at = LocalDateTime.ofEpochSecond(random.nextLong(-2_000_000_000, 4_000_000_000), 0, ZoneOffset.UTC)
    val fine = at.plusNanos(1_000L * random.nextInt(1_000_000))
    val whole = BigInteger(80, java.util.Random(random.nextLong()))
    return listOf(
        List(random.nextInt(4)) { ODD.random(random) }.joinToString(""),
        listOf(random.nextLong(), Long.MIN_VALUE, 0L).random(random),
        listOf(BigDecimal(whole, 12), BigDecimal(whole).negate(), BigDecimal("0.000000000001")).random(random),
        listOf(
            random.nextDouble() * 1e300,
            -0.0,
            1e-7,
            5.0,
            Double.NaN,
            Double.NEGATIVE_INFINITY,
            Double.POSITIVE_INFINITY,
        ).random(random),
        random.nextBoolean(),
        LocalDate.ofEpochDay(random.nextLong(-100_000, 100_000)),
        listOf(at, fine).random(random),
        listOf(at, fine).random(random).atOffset(ZoneOffset.ofHours(random.nextInt(-12, 14))) as OffsetDateTime,
    ).map { value -> value.takeIf { random.nextInt(5) > 0 } }
}

/** What the record has in the place of [kept]: its bytes, and for the rows of the parts how many values they have. */
private fun notKept(kept: JsonElement): JsonElement =
    buildJsonObject {
        put("notKept", true)
        put("bytes", kept.toString().toByteArray().size)
        if (kept is JsonObject) put("values", valuesOf(kept))
    }

private fun valuesOf(inputs: JsonObject): Int =
    inputs.values.sumOf { part ->
        part.jsonObject
            .getValue("rows")
            .jsonArray
            .sumOf { it.jsonArray.size }
    }
