// SPDX-License-Identifier: Apache-2.0
package shared.formatter.output

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.apache.parquet.format.Util
import shared.formatter.core.ColumnMeta
import shared.formatter.core.FormatOptions
import shared.formatter.core.InMemoryRowIterable
import shared.formatter.snapshot.SnapshotIo
import shared.formatter.types.LogicalType
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * What a file says about its `double` columns: their column order, and the smallest and largest value and null count of
 * the row group and its pages. A reader skips data by these, so a writer that fills them in by other rules can make it
 * drop rows, and the Parquet 1.18 column order makes some readers refuse the file. The values read back the same in
 * either case. The fixture has the rows below, was written by [ParquetWriter] on parquet 1.14.3 and is never written again.
 */
class ParquetDoubleStatisticsSpec :
    StringSpec({
        val nan = Double.NaN
        val inf = Double.POSITIVE_INFINITY
        val columns =
            listOf("mixed", "nan_first", "nan_last", "nan_only", "finite", "minus_zero", "plus_zero", "zeros", "nulls")
        val rows =
            listOf(
                arrayOf<Any?>(1.5, nan, -2.5, nan, -2.5, -0.0, 0.0, 0.0, null),
                arrayOf<Any?>(nan, -2.5, 0.0, nan, 1.5, -0.0, 0.0, -0.0, null),
                arrayOf<Any?>(-0.0, 1.5, 1.5, null, null, null, null, null, null),
                arrayOf<Any?>(0.0, 3.5, 3.5, nan, 3.5, -0.0, 0.0, 0.0, null),
                arrayOf<Any?>(null, null, null, nan, 0.25, -0.0, 0.0, -0.0, null),
                arrayOf<Any?>(-inf, 0.5, nan, nan, 7.0, -0.0, 0.0, 0.0, null),
                arrayOf<Any?>(inf, 0.5, nan, nan, -7.0, -0.0, 0.0, -0.0, null),
            )

        "double columns carry the column order and statistics of a file written on parquet 1.14.3" {
            val meta = columns.map { ColumnMeta(it, LogicalType.Double, nullable = true) }
            val written = ParquetWriter.write(InMemoryRowIterable(meta, rows), FormatOptions()).bytes
            doubleFacts(written) shouldBe doubleFacts(SnapshotIo.read("parquet/doubles-parquet-1.14.3.parquet"))
        }
    })

/** Column name to its column order, and the bounds and null counts of its row group and its pages, from the file itself. */
private fun doubleFacts(file: ByteArray): Map<String, String> {
    val footerLength = ByteBuffer.wrap(file, file.size - 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
    val footer = Util.readFileMetaData(ByteArrayInputStream(file, file.size - 8 - footerLength, footerLength))
    return footer.row_groups
        .single()
        .columns
        .mapIndexed { i, chunk ->
            val group = chunk.meta_data.statistics
            val pages =
                if (chunk.isSetColumn_index_offset) {
                    val at = chunk.column_index_offset.toInt()
                    val index = Util.readColumnIndex(ByteArrayInputStream(file, at, chunk.column_index_length))
                    "min ${index.min_values.map(::double)} max ${index.max_values.map(::double)} " +
                        "nulls ${index.null_counts} null pages ${index.null_pages} ${index.boundary_order}"
                } else {
                    "no index"
                }
            chunk.meta_data.path_in_schema.single() to
                "${footer.column_orders[i]} group: min ${double(group.min_value)} max ${double(group.max_value)} " +
                "nulls ${group.null_count} pages: $pages"
        }.toMap()
}

/** `-0.0`, `0.0` and `NaN` stay apart. */
private fun double(bytes: ByteBuffer?): String =
    if (bytes == null || !bytes.hasRemaining()) {
        "-"
    } else {
        bytes
            .duplicate()
            .order(ByteOrder.LITTLE_ENDIAN)
            .double
            .toString()
    }
