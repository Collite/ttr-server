// SPDX-License-Identifier: Apache-2.0
package shared.formatter.output

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.apache.avro.generic.GenericRecord
import org.apache.hadoop.conf.Configuration
import org.apache.parquet.avro.AvroParquetReader
import org.apache.parquet.hadoop.ParquetFileReader
import org.apache.parquet.io.InputFile
import shared.formatter.core.ColumnMeta
import shared.formatter.core.FormatOptions
import shared.formatter.core.InMemoryRowIterable
import shared.formatter.snapshot.SnapshotIo
import shared.formatter.types.LogicalType
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.ByteBuffer
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime

private const val FIXTURE = "parquet/all-types-parquet-1.14.3.parquet"

/**
 * The file format across parquet upgrades. The fixture was written by [ParquetWriter] on parquet 1.14.3 and is never
 * written again: a file somebody kept must read the same. The schema of a file written now is pinned as text, because
 * that is what other tools see.
 */
class ParquetCompatibilitySpec :
    StringSpec({
        val columns =
            listOf(
                ColumnMeta("id", LogicalType.Int64, nullable = false),
                ColumnMeta("price", LogicalType.Double, nullable = true),
                ColumnMeta("amount", LogicalType.Decimal(precision = 12, scale = 2), nullable = true),
                ColumnMeta("name", LogicalType.StringT, nullable = true),
                ColumnMeta("active", LogicalType.Bool, nullable = true),
                ColumnMeta("created_on", LogicalType.Date, nullable = true),
                ColumnMeta("created_at", LogicalType.Timestamp, nullable = true),
                ColumnMeta("seen_at", LogicalType.TimestampTz, nullable = true),
                ColumnMeta("raw", LogicalType.Bytes, nullable = true),
            )
        val rows =
            listOf(
                arrayOf<Any?>(
                    1L,
                    19.95,
                    BigDecimal("-123.45"),
                    "Žluťoučký kůň",
                    true,
                    LocalDate.of(2026, 5, 13),
                    LocalDateTime.of(2026, 5, 13, 9, 30, 0),
                    Instant.parse("2026-05-13T07:30:00.123Z"),
                    byteArrayOf(0, 1, -1),
                ),
                arrayOf<Any?>(2L, null, null, null, null, null, null, null, null),
            )

        fun written() = ParquetWriter.write(InMemoryRowIterable(columns, rows), FormatOptions()).bytes

        "a file written on parquet 1.14.3 reads back the same values" {
            valuesOf(SnapshotIo.read(FIXTURE)) shouldBe EXPECTED
        }

        "a file written now reads back the same values" {
            valuesOf(written()) shouldBe EXPECTED
        }

        "the schema of a file written now is the one written on parquet 1.14.3" {
            schemaOf(written()) shouldBe schemaOf(SnapshotIo.read(FIXTURE))
            schemaOf(written()) shouldBe EXPECTED_SCHEMA
        }
    })

private val EXPECTED =
    listOf(
        listOf(
            "id=1",
            "price=19.95",
            "amount=-123.45",
            "name=Žluťoučký kůň",
            "active=true",
            "created_on=20586",
            "created_at=1778664600000",
            "seen_at=1778657400123",
            "raw=0001ff",
        ),
        listOf(
            "id=2",
            "price=null",
            "amount=null",
            "name=null",
            "active=null",
            "created_on=null",
            "created_at=null",
            "seen_at=null",
            "raw=null",
        ),
    )

private val EXPECTED_SCHEMA =
    """
    message shared.formatter.Result {
      required int64 id;
      optional double price;
      optional binary amount (DECIMAL(12,2));
      optional binary name (STRING);
      optional boolean active;
      optional int32 created_on (DATE);
      optional int64 created_at (TIMESTAMP(MILLIS,true));
      optional int64 seen_at (TIMESTAMP(MILLIS,true));
      optional binary raw;
    }

    """.trimIndent()

private fun valuesOf(bytes: ByteArray): List<List<String>> {
    val input: InputFile = InMemoryInputFile(bytes)
    return AvroParquetReader.builder<GenericRecord>(input).withConf(Configuration()).build().use { reader ->
        generateSequence { reader.read() }
            .map { record -> record.schema.fields.map { "${it.name()}=${shown(it.name(), record.get(it.name()))}" } }
            .toList()
    }
}

private fun shown(
    column: String,
    value: Any?,
): String {
    if (value !is ByteBuffer) return value.toString()
    val bytes = ByteArray(value.remaining()).also { value.duplicate().get(it) }
    return if (column == "amount") {
        BigDecimal(BigInteger(bytes), 2).toPlainString()
    } else {
        bytes.joinToString("") { "%02x".format(it) }
    }
}

private fun schemaOf(bytes: ByteArray): String =
    ParquetFileReader.open(InMemoryInputFile(bytes)).use {
        it.footer.fileMetaData.schema
            .toString()
    }
