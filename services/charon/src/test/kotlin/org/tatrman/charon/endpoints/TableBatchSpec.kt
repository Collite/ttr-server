// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import org.apache.arrow.memory.BufferAllocator
import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.ipc.ArrowStreamReader
import org.apache.arrow.vector.types.FloatingPointPrecision
import org.apache.arrow.vector.types.pojo.ArrowType
import org.apache.arrow.vector.types.pojo.Field
import org.apache.arrow.vector.types.pojo.Schema
import org.tatrman.charon.core.MoveMemory
import java.io.ByteArrayInputStream
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.sql.ResultSet

private const val MIB = 1024L * 1024L

/** The last batch of a table is sized like the one before, however few rows are left for it. */
private const val LAST = JdbcArrowReader.MAX_BATCH_BYTES

/** A table that a function makes, cell by cell: no database, and nothing of it is in memory. */
private fun table(
    rows: Int,
    fetches: MutableList<Int> = mutableListOf(),
    cell: (Int, Int) -> Any?,
): ResultSet {
    var row = -1
    var empty = false
    // As the PostgreSQL driver: a new size counts from the next fetch on.
    var size = FetchSize.FIRST
    var left = 0
    return Proxy.newProxyInstance(
        ResultSet::class.java.classLoader,
        arrayOf(ResultSet::class.java),
    ) { _, method, args ->
        fun value() = cell(row, args[0] as Int - 1).also { empty = it == null }
        when (method.name) {
            "next" -> {
                if (left == 0) {
                    fetches += size
                    left = size
                }
                left--
                ++row < rows
            }
            "setFetchSize" -> {
                size = args[0] as Int
                null
            }
            "wasNull" -> empty
            "getLong", "getInt", "getShort", "getByte", "getDouble" -> value() ?: zero(method.returnType)
            "getBoolean" -> value() ?: false
            "getString", "getBigDecimal", "getBytes" -> value()
            "close" -> null
            else -> error(method.name)
        }
    } as ResultSet
}

private fun zero(type: Class<*>): Any =
    when (type) {
        Long::class.java -> 0L
        Int::class.java -> 0
        Short::class.java -> 0.toShort()
        Byte::class.java -> 0.toByte()
        else -> 0.0
    }

private val long = ArrowType.Int(64, true)
private val text = ArrowType.Utf8.INSTANCE

private fun schema(vararg types: ArrowType) = Schema(types.mapIndexed { i, it -> Field.nullable("c$i", it) })

/** Keeps every batch as a target does until its commit, and looks at what that holds. */
private class Kept(
    private val allocator: BufferAllocator,
    schema: Schema,
    rows: ResultSet,
    chunkRows: Int = 65_536,
) : AutoCloseable {
    val reader = JdbcArrowReader(allocator, rows, schema, chunkRows) {}
    val batches = mutableListOf<VectorSchemaRoot>()
    var largest = 0L
    val held get() = allocator.allocatedMemory
    val used get() = reader.bytesRead()

    fun one(): Boolean {
        val before = held
        if (!reader.loadNextBatch()) return false
        largest = maxOf(largest, held - before)
        val from = reader.vectorSchemaRoot
        val own = VectorSchemaRoot.create(from.schema, allocator)
        from.fieldVectors.forEachIndexed { i, it -> it.makeTransferPair(own.getVector(i)).transfer() }
        own.rowCount = from.rowCount
        batches += own
        return true
    }

    fun all() = apply { while (one()) Unit }

    override fun close() {
        batches.forEach { it.close() }
        reader.close()
    }
}

class TableBatchSpec :
    StringSpec({
        fun <T> memory(use: (BufferAllocator) -> T): T {
            val memory = MoveMemory(MIB, 185 * MIB)
            return memory.allocator.use(use)
        }

        val wide = "x".repeat(20_000)
        val shapes =
            mapOf<String, Triple<Schema, Int, (Int, Int) -> Any?>>(
                "two numbers a row" to Triple(schema(long, long), 1_500_000) { row, _ -> row.toLong() },
                "ten numbers a row" to
                    Triple(schema(*Array(10) { long }), 300_000) { row, col -> row.toLong() * col },
                "every width" to
                    Triple(
                        schema(
                            ArrowType.Int(8, true),
                            ArrowType.Int(16, true),
                            ArrowType.Int(32, true),
                            ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE),
                            ArrowType.Decimal(38, 2, 128),
                            ArrowType.Bool.INSTANCE,
                        ),
                        500_000,
                    ) { row, col ->
                        when (col) {
                            0 -> (row % 100).toByte()
                            1 -> (row % 100).toShort()
                            2 -> row
                            3 -> row / 3.0
                            4 -> BigDecimal(row)
                            else -> row % 2 == 0
                        }
                    },
                "a number and a short text" to
                    Triple(schema(long, text), 700_000) { row, col ->
                        if (col ==
                            0
                        ) {
                            row.toLong()
                        } else {
                            "twenty letters: %05d".format(row % 99_999)
                        }
                    },
                "a number and a text of 1,000" to
                    Triple(schema(long, text), 30_000) { row, col -> if (col == 0) row.toLong() else wide.take(1_000) },
                "a number and a text of 20,000" to
                    Triple(schema(long, text), 1_500) { row, col -> if (col == 0) row.toLong() else wide },
                "text that is mostly missing" to
                    Triple(schema(long, text), 600_000) { row, col ->
                        if (col ==
                            0
                        ) {
                            row.toLong()
                        } else {
                            wide.take(50).takeIf { row % 50 == 0 }
                        }
                    },
            )
        for ((name, shape) in shapes) {
            "$name: the batches take little more than their rows, each within its limit" {
                val (columns, rows, cell) = shape
                memory { allocator ->
                    Kept(allocator, columns, table(rows, cell = cell)).use { kept ->
                        kept.all()
                        kept.batches.sumOf { it.rowCount } shouldBe rows
                        (kept.held - LAST).toDouble() / kept.used shouldBeLessThan 1.3
                        kept.largest shouldBeLessThanOrEqual JdbcArrowReader.MAX_BATCH_BYTES
                    }
                }
            }
        }

        for ((columns, rows) in mapOf(300 to 20_000, 1_600 to 3_000)) {
            "a table of $columns columns: no batch is over its limit, and a few rows take little" {
                val mixed = schema(*Array(columns) { if (it % 2 == 0) long else text })
                val cell = { row: Int, col: Int -> if (col % 2 == 0) row.toLong() else "twenty letters: $row" }
                memory { allocator ->
                    Kept(allocator, mixed, table(rows, cell = cell)).use { kept ->
                        kept.all()
                        kept.batches.sumOf { it.rowCount } shouldBe rows
                        kept.largest shouldBeLessThanOrEqual JdbcArrowReader.MAX_BATCH_BYTES
                        (kept.held - LAST).toDouble() / kept.used shouldBeLessThan 1.3
                    }
                }
            }
        }

        "a few very wide rows among narrow ones do not make every batch small" {
            val rows = 200_000
            val huge = "x".repeat(3_000_000)
            memory { allocator ->
                Kept(
                    allocator,
                    schema(long, text),
                    table(rows) { row, col ->
                        when {
                            col == 0 -> row.toLong()
                            row % 50_000 == 7 -> huge
                            else -> "short"
                        }
                    },
                ).use { kept ->
                    kept.all()
                    kept.batches.sumOf { it.rowCount } shouldBe rows
                    kept.batches.size shouldBeLessThanOrEqualTo 40
                    kept.held shouldBeLessThanOrEqual 80 * MIB
                }
            }
        }

        "a row that is wider than a whole batch is moved by itself" {
            val huge = "x".repeat(20 * MIB.toInt())
            memory { allocator ->
                Kept(allocator, schema(long, text), table(3) { row, col -> if (col == 0) row.toLong() else huge }).use {
                    it.all()
                    it.batches.map { batch -> batch.rowCount } shouldBe listOf(1, 1, 1)
                }
            }
        }

        "chunk_rows stays the most rows of a batch" {
            memory { allocator ->
                Kept(allocator, schema(long), table(5_000) { row, _ -> row.toLong() }, chunkRows = 1_500).use { kept ->
                    kept.all().batches.map { it.rowCount } shouldBe listOf(1_000, 1_500, 1_500, 1_000)
                }
            }
        }

        "every cell arrives, empty ones too, whatever the batches are" {
            val cell = { row: Int, col: Int ->
                when {
                    (row + col) % 7 == 0 -> null
                    col % 2 == 0 -> row.toLong() * col
                    row in 3_000..3_050 -> wide.take(row)
                    else -> "$row/$col"
                }
            }
            memory { allocator ->
                Kept(
                    allocator,
                    schema(long, text, text, long).let { schema(long, text, long, text) },
                    table(9_000, cell = cell),
                ).use { kept ->
                    kept.all()
                    var row = 0
                    for (batch in kept.batches) {
                        repeat(batch.rowCount) { i ->
                            for (col in 0..3) {
                                batch.getVector(col).getObject(i)?.let { if (it is Long) it else "$it" } shouldBe
                                    cell(row, col)
                            }
                            row++
                        }
                    }
                    row shouldBe 9_000
                }
            }
        }

        for ((name, width) in mapOf("numbers" to 0, "text of 1,000" to 1_000, "text of 20,000" to 20_000)) {
            "the rows that the driver fetches at a time follow their width: $name" {
                val fetches = mutableListOf<Int>()
                val rows = if (width == 0) 200_000 else 80_000_000 / width
                val cell = { row: Int, col: Int -> if (col == 0) row.toLong() else wide.take(width) }
                memory { allocator ->
                    Kept(allocator, schema(long, text), table(rows, fetches, cell)).use { it.all() }
                }
                fetches.first() shouldBe FetchSize.FIRST
                val bytes = 100L + width
                fetches.drop(1).maxOf { it * bytes } shouldBeLessThanOrEqual DRIVER_ROWS_BYTES
                // Not needlessly small either: that would be a journey to the database for every few rows.
                fetches.last() shouldBe minOf(10_000L, DRIVER_ROWS_BYTES / bytes).toInt()
            }
        }

        "after a wide row the fetches shrink, and grow again after it" {
            val fetches = mutableListOf<Int>()
            val huge = "x".repeat(3_000_000)
            memory { allocator ->
                Kept(
                    allocator,
                    schema(long, text),
                    table(100_000, fetches) { row, col ->
                        when {
                            col == 0 -> row.toLong()
                            row == 50_000 -> huge
                            else -> "short"
                        }
                    },
                ).use { it.all() }
            }
            fetches.min() shouldBe 1
            fetches.last() shouldBe 10_000
            fetches.size shouldBeLessThanOrEqualTo 25
        }

        "chunk_rows is also the most rows of a fetch" {
            val fetches = mutableListOf<Int>()
            memory { allocator ->
                val rows = table(9_000, fetches) { row, _ -> row.toLong() }
                Kept(allocator, schema(long), rows, chunkRows = 1_500).use { it.all() }
            }
            fetches.max() shouldBe 1_500
        }

        "an empty table, and the end of any table, take no buffers" {
            memory { allocator ->
                Kept(allocator, schema(long, text), table(0) { _, _ -> null }).use { kept ->
                    kept.one() shouldBe false
                    kept.held shouldBe 0
                }
                Kept(allocator, schema(long), table(1_000) { row, _ -> row.toLong() }).use { kept ->
                    kept.one() shouldBe true
                    val held = kept.held
                    kept.one() shouldBe false
                    kept.held shouldBe held
                }
            }
        }

        "a stored value takes little more than its bytes when it is read back" {
            // 65,536 numbers and their marks are a little more than half a MiB.
            memory { allocator ->
                val columns = schema(long, long)
                val value =
                    Kept(allocator, columns, table(66_536) { row, _ -> row.toLong() }).use { kept ->
                        kept.all()
                        kept.batches.map { it.rowCount } shouldBe listOf(1_000, 65_536)
                        finishedValue(columns, kept.batches)
                    }
                ArrowStreamReader(ByteArrayInputStream(value), allocator).use { reader ->
                    reader.loadNextBatch()
                    reader.loadNextBatch()
                    (allocator.allocatedMemory.toDouble() / value.size) shouldBeLessThan 1.26
                }
            }
        }
    })
