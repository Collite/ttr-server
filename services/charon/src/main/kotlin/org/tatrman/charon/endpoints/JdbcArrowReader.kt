// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import org.apache.arrow.memory.BufferAllocator
import org.apache.arrow.vector.BaseFixedWidthVector
import org.apache.arrow.vector.BaseVariableWidthVector
import org.apache.arrow.vector.BigIntVector
import org.apache.arrow.vector.BitVector
import org.apache.arrow.vector.DateDayVector
import org.apache.arrow.vector.DecimalVector
import org.apache.arrow.vector.FieldVector
import org.apache.arrow.vector.Float4Vector
import org.apache.arrow.vector.Float8Vector
import org.apache.arrow.vector.IntVector
import org.apache.arrow.vector.SmallIntVector
import org.apache.arrow.vector.TimeStampMicroTZVector
import org.apache.arrow.vector.TimeStampMicroVector
import org.apache.arrow.vector.TinyIntVector
import org.apache.arrow.vector.VarBinaryVector
import org.apache.arrow.vector.VarCharVector
import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.ipc.ArrowReader
import org.apache.arrow.vector.types.pojo.Schema
import org.slf4j.LoggerFactory
import org.tatrman.charon.core.DecimalTooLargeException
import org.tatrman.charon.core.RoundsDecimals
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.ResultSet
import java.sql.SQLException

private val log = LoggerFactory.getLogger(JdbcArrowReader::class.java)

/**
 * A streaming [ArrowReader] over a JDBC `ResultSet` (charon/contracts.md §5
 * extract direction). Each [loadNextBatch] pulls up to [chunkRows] rows from
 * the cursor into the reader's reused [VectorSchemaRoot] — **bounded memory**,
 * no full materialisation (Stage 2.1 T5). Wide rows make smaller batches: a
 * batch ends before its buffers take more than [maxBatchBytes]. Only a single
 * row that is wider than that takes more.
 *
 * The buffers are sized for the rows that are expected, from the batch before.
 * Vectors that grow while they are filled double, and end up to twice as large
 * as their rows. The first batch is small, to learn how wide the rows are.
 * The same root is reloaded in place
 * per batch (exactly as `ArrowStreamReader` does); `ArrowPipe` deep-copies
 * each batch on the target side, so reuse is safe.
 *
 * The Arrow [schema] is precomputed from the `ResultSetMetaData`
 * ([org.tatrman.charon.core.DbTypeMapping.schemaFromMetadata]); this
 * reader only fills cells. [closeReadSource] closes the `ResultSet` and the
 * caller-supplied [onClose] (statement + connection return-to-pool).
 */
class JdbcArrowReader(
    allocator: BufferAllocator,
    private val rs: ResultSet,
    private val arrowSchema: Schema,
    private val chunkRows: Int,
    private val maxBatchBytes: Long = MAX_BATCH_BYTES,
    private val onClose: () -> Unit,
) : ArrowReader(allocator),
    RoundsDecimals {
    private var bytes: Long = 0

    override val rounded = sortedMapOf<String, Int>()

    /** Bytes of one row that are the same for every row: numbers, offsets and the marks for empty cells. */
    private val fixedWidth: Double by lazy { vectorSchemaRoot.fieldVectors.sumOf { fixedWidth(it) } }

    private val fetch = FetchSize(chunkRows)

    /** Bytes of one row in each column of text or binary, on average in the batch before; `null` before the first. */
    private var widths: DoubleArray? = null

    override fun readSchema(): Schema = arrowSchema

    override fun bytesRead(): Long = bytes

    override fun loadNextBatch(): Boolean {
        val root = vectorSchemaRoot
        val texts = root.fieldVectors.filterIsInstance<BaseVariableWidthVector>()
        // Asked first, so that the end of the table costs no buffers.
        if (!next()) {
            root.rowCount = 0
            // The value is still to be built and sent, and may wait for memory. The connection is not needed for that.
            giveBackEarly()
            return false
        }
        val rows = allocate(root, texts)
        // Counted here: the offsets of a vector say nothing about a row whose cell is empty.
        val used = LongArray(texts.size)
        val widest = LongArray(texts.size)
        var rowIdx = 0
        do {
            for (colIdx in 0 until root.fieldVectors.size) {
                setCell(root.fieldVectors[colIdx], colIdx + 1, rowIdx)
            }
            for (i in texts.indices) {
                val length = if (texts[i].isNull(rowIdx)) 0L else texts[i].getValueLength(rowIdx).toLong()
                used[i] += length
                widest[i] = maxOf(widest[i], length)
            }
            if (fetch.count(driverRowBytes(root.fieldVectors, rowIdx))) rs.fetchSize = fetch.rows
            rowIdx++
        } while (rowIdx < rows && hasRoom(texts, used, widest, rows) && next())
        root.rowCount = rowIdx
        widths = DoubleArray(texts.size) { used[it].toDouble() / rowIdx }
        bytes += root.fieldVectors.sumOf { it.bufferSize.toLong() }
        return true
    }

    private fun next(): Boolean = !givenBack && withinDriverLimit { rs.next() }

    private var givenBack = false

    private fun giveBackEarly() {
        if (givenBack) return
        try {
            closeReadSource()
        } catch (e: SQLException) {
            // All rows are here. A connection that fails to close does not change them.
            log.warn("closing the rows of a table failed after the last one: {}", e.message)
        }
    }

    /** Takes the buffers for the next batch, and says how many rows it may have. */
    private fun allocate(
        root: VectorSchemaRoot,
        texts: List<BaseVariableWidthVector>,
    ): Int {
        val known = widths
        // A little more than the rows before: a batch that is slightly wider then needs no second one.
        val text = DoubleArray(texts.size) { ((known?.get(it) ?: FIRST_TEXT_WIDTH) * 1.1).coerceAtLeast(1.0) }
        // Each buffer is rounded up: a small one to a KiB, which counts in a table of many columns, a larger one by up
        // to a quarter.
        val rounding = (root.fieldVectors.size + texts.size) * 1024L
        val fitting =
            (
                (maxBatchBytes - rounding) * 4 / 5 /
                    (fixedWidth + text.sum()).coerceAtLeast(
                        1.0,
                    )
            ).toInt().coerceAtLeast(1)
        val rows = minOf(chunkRows, fitting, if (known == null) FIRST_ROWS else Int.MAX_VALUE)
        var next = 0
        for (vector in root.fieldVectors) {
            if (vector is BaseVariableWidthVector) {
                vector.setInitialCapacity(rows, text[next++])
            } else {
                vector.setInitialCapacity(rows)
            }
        }
        root.allocateNew()
        return rows
    }

    /**
     * Whether one more row like the widest of this batch fits. In the first batch, whose rows were not known, the
     * buffers may grow a little; a later batch ends instead, and the next one is sized for its rows.
     */
    private fun hasRoom(
        texts: List<BaseVariableWidthVector>,
        used: LongArray,
        widest: LongArray,
        rows: Int,
    ): Boolean {
        var held = fixedWidth * rows
        var grows = false
        for (i in texts.indices) {
            val needed = used[i] + widest[i]
            val there = texts[i].byteCapacity.toLong()
            grows = grows || needed > there
            held += if (needed > there) 2 * needed else there
        }
        return !grows || (widths == null && held <= maxBatchBytes / 4)
    }

    private fun fixedWidth(vector: FieldVector): Double =
        when (vector) {
            is BitVector -> 2.0 / 8
            is BaseFixedWidthVector -> vector.typeWidth + 1.0 / 8
            else -> BaseVariableWidthVector.OFFSET_WIDTH + 1.0 / 8
        }

    private fun setCell(
        vec: FieldVector,
        jdbcCol: Int,
        row: Int,
    ) {
        when (vec) {
            is TinyIntVector -> {
                val v = rs.getByte(jdbcCol)
                if (rs.wasNull()) vec.setNull(row) else vec.setSafe(row, v.toInt())
            }
            is SmallIntVector -> {
                val v = rs.getShort(jdbcCol)
                if (rs.wasNull()) vec.setNull(row) else vec.setSafe(row, v.toInt())
            }
            is IntVector -> {
                val v = rs.getInt(jdbcCol)
                if (rs.wasNull()) vec.setNull(row) else vec.setSafe(row, v)
            }
            is BigIntVector -> {
                val v = rs.getLong(jdbcCol)
                if (rs.wasNull()) vec.setNull(row) else vec.setSafe(row, v)
            }
            is Float4Vector -> {
                val v = rs.getFloat(jdbcCol)
                if (rs.wasNull()) vec.setNull(row) else vec.setSafe(row, v)
            }
            is Float8Vector -> {
                val v = rs.getDouble(jdbcCol)
                if (rs.wasNull()) vec.setNull(row) else vec.setSafe(row, v)
            }
            is DecimalVector -> {
                val v: BigDecimal? = rs.getBigDecimal(jdbcCol)
                if (v == null) vec.setNull(row) else vec.setSafe(row, fitted(v, vec))
            }
            is BitVector -> {
                val v = rs.getBoolean(jdbcCol)
                if (rs.wasNull()) vec.setNull(row) else vec.setSafe(row, if (v) 1 else 0)
            }
            is VarCharVector -> {
                val v = rs.getString(jdbcCol)
                if (v == null) vec.setNull(row) else vec.setSafe(row, v.toByteArray(Charsets.UTF_8))
            }
            is DateDayVector -> {
                val v = rs.getDate(jdbcCol)
                if (v == null) vec.setNull(row) else vec.setSafe(row, (v.toLocalDate().toEpochDay()).toInt())
            }
            is TimeStampMicroVector -> {
                val v = rs.getTimestamp(jdbcCol)
                if (v == null) vec.setNull(row) else vec.setSafe(row, micros(v))
            }
            is TimeStampMicroTZVector -> {
                val v = rs.getTimestamp(jdbcCol)
                if (v == null) vec.setNull(row) else vec.setSafe(row, micros(v))
            }
            is VarBinaryVector -> {
                val v = rs.getBytes(jdbcCol)
                if (v == null) vec.setNull(row) else vec.setSafe(row, v)
            }
            else -> error("JdbcArrowReader: no cell setter for ${vec.javaClass.simpleName} (col $jdbcCol)")
        }
    }

    /** [amount] with the decimals of its column: an average or a quotient in a view often has more than that. */
    private fun fitted(
        amount: BigDecimal,
        column: DecimalVector,
    ): BigDecimal {
        val kept = amount.setScale(column.scale, RoundingMode.HALF_UP)
        if (kept.precision() > column.precision) {
            // Of the rounded one: 38 nines and .5 need 39 digits.
            val before = kept.precision() - kept.scale()
            throw DecimalTooLargeException(
                column.name,
                "an amount has $before digits before the point, and ${column.precision - column.scale} can be copied",
            )
        }
        if (kept.compareTo(amount) != 0) rounded[column.name] = column.scale
        return kept
    }

    private fun micros(ts: java.sql.Timestamp): Long {
        // Microseconds since the epoch via Instant — correct for pre-1970
        // timestamps too (the old millis*1000 + nanos hand-math was
        // inconsistent for negative epochs). Instant.nano is always 0..1e9.
        val instant = ts.toInstant()
        return instant.epochSecond * 1_000_000 + instant.nano / 1_000
    }

    override fun closeReadSource() {
        if (givenBack) return
        givenBack = true
        try {
            rs.close()
        } finally {
            onClose()
        }
    }

    companion object {
        /** What one batch may take outside the heap. */
        const val MAX_BATCH_BYTES = 16L * 1024 * 1024
        private const val FIRST_ROWS = 1_000
        private const val FIRST_TEXT_WIDTH = 16.0
    }
}
