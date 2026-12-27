// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import org.apache.arrow.vector.BaseVariableWidthVector
import org.apache.arrow.vector.FieldVector
import org.tatrman.charon.core.DRIVER_LIMIT_NAME
import org.tatrman.charon.core.RowsTooWideException
import java.sql.SQLException

/**
 * What a database driver keeps on the heap for one row: an array for the row and one for each cell. Computed for the
 * PostgreSQL driver, which keeps a whole fetch, and the one before until the new one is complete.
 */
internal fun driverRowBytes(
    columns: List<FieldVector>,
    row: Int,
): Long =
    ROW_BYTES +
        columns.sumOf {
            CELL_BYTES + if (it is BaseVariableWidthVector && !it.isNull(row)) it.getValueLength(row).toLong() else 0L
        }

/** Runs [step] of the driver, and names the reason when it was the driver's own limit for a fetch. */
internal fun <T> withinDriverLimit(step: () -> T): T =
    try {
        step()
    } catch (e: SQLException) {
        // The PostgreSQL driver reports it as a lost connection; only the name of its setting tells.
        if (e.message.orEmpty().contains(DRIVER_LIMIT_NAME)) throw RowsTooWideException(e)
        throw e
    }

/** What the rows of one fetch, or the rows that wait to be inserted, may take on the heap. */
internal const val DRIVER_ROWS_BYTES = 4L * 1024 * 1024

private const val ROW_BYTES = 40L
private const val CELL_BYTES = 30L

/**
 * How many rows the driver is asked for at a time. It starts small and follows the widest row of the last fetch, so
 * that the rows of one fetch take about [DRIVER_ROWS_BYTES]. A fetch is asked for before its rows are known: where the
 * rows suddenly grow wide, one fetch can take more. The rows are therefore never more than [MOST].
 */
internal class FetchSize(
    private val chunkRows: Int,
) {
    var rows = minOf(FIRST, chunkRows)
        private set
    private var seen = 0
    private var widest = 1L

    /** Counts a row of [bytes], and says whether the fetch is used up, so that [rows] is what to ask for now. */
    fun count(bytes: Long): Boolean {
        widest = maxOf(widest, bytes)
        if (++seen < rows) return false
        rows = minOf(DRIVER_ROWS_BYTES / widest, rows * GROWTH, MOST, chunkRows.toLong()).toInt().coerceAtLeast(1)
        seen = 0
        widest = 1
        return true
    }

    companion object {
        const val FIRST = 10
        const val MOST = 10_000L
        private const val GROWTH = 8L
    }
}
