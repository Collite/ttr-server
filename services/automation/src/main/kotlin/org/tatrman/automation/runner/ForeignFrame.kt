// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import kotlinx.serialization.Serializable
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.ipc.ArrowStreamReader
import org.apache.arrow.vector.types.FloatingPointPrecision
import org.apache.arrow.vector.types.pojo.ArrowType
import org.tatrman.automation.bundle.ManifestColumn
import java.io.ByteArrayInputStream

internal const val FOREIGN_FRAME_BYTES = 1_048_576

@Serializable
internal data class ForeignField(
    val name: String,
    val nullable: Boolean,
    val physical: String,
    val required: Boolean,
    val type: String,
)

internal class ForeignFrame(
    val fields: List<ForeignField>,
    val keys: List<String>,
) {
    private val arrowTypes =
        fields.map { field ->
            require(field.required && field.name.isNotEmpty()) { "foreign frame columns must be named and required" }
            when (field.physical) {
                "int64" -> ArrowType.Int(64, true).also { require(field.type == "integer") }
                "float64" ->
                    ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE).also {
                        require(
                            field.type == "double",
                        )
                    }
                else -> throw IllegalArgumentException("unsupported foreign physical type")
            }
        }
    val columns = fields.map { ManifestColumn(it.name, if (it.physical == "int64") "int" else "float") }

    init {
        require(
            fields.size in 1..32 &&
                fields
                    .distinctBy {
                        it.name
                    }.size == fields.size,
        ) { "invalid foreign frame declaration" }
        require(
            keys.all { key ->
                fields.any { field ->
                    field.name == key &&
                        !field.nullable &&
                        field.physical == "int64"
                }
            },
        ) {
            "foreign candidate keys must be non-null Int64 columns"
        }
    }

    fun encode(table: Table): ByteArray =
        ArrowTables.encode(table, fields.filterNot { it.nullable }.map { it.name }.toSet()).also {
            require(it.size <= FOREIGN_FRAME_BYTES) { "foreign IPC exceeds its byte limit" }
        }

    fun decode(bytes: ByteArray): Table = decode(listOf(bytes), querySource = false)

    fun decodeSource(streams: List<ByteArray>): Table = decode(streams, querySource = true)

    private fun decode(
        streams: List<ByteArray>,
        querySource: Boolean,
    ): Table {
        require(
            streams.sumOf { it.size.toLong() } in 1L..FOREIGN_FRAME_BYTES.toLong(),
        ) { "foreign IPC exceeds its byte limit" }
        val rows = mutableListOf<List<Any?>>()
        RootAllocator(16L * FOREIGN_FRAME_BYTES).use { allocator ->
            for (bytes in streams) read(bytes, allocator, rows, querySource)
        }
        return Table(columns, rows).also { table ->
            require(table.keyValues(keys).distinct().size == rows.size) { "foreign candidate keys must be unique" }
        }
    }

    private fun read(
        bytes: ByteArray,
        allocator: RootAllocator,
        rows: MutableList<List<Any?>>,
        querySource: Boolean,
    ) {
        val source = ByteArrayInputStream(bytes)
        ArrowStreamReader(source, allocator).use { reader ->
            val root = reader.vectorSchemaRoot
            val actual = root.schema.fields
            require(actual.size == fields.size) { "foreign Arrow field count mismatch" }
            for ((i, field) in fields.withIndex()) {
                val got = actual[i]
                require(
                    got.name == field.name &&
                        got.type == arrowTypes[i] &&
                        (querySource || got.isNullable == field.nullable) &&
                        got.dictionary == null &&
                        got.children.isEmpty(),
                ) {
                    "foreign Arrow schema mismatch for ${field.name}"
                }
            }
            while (reader.loadNextBatch()) {
                require(rows.size + root.rowCount <= 1024) { "foreign IPC exceeds its row limit" }
                for (row in 0 until root.rowCount) {
                    rows +=
                        root.fieldVectors.mapIndexed { i, vector ->
                            vector.getObject(row).also { value ->
                                require(
                                    value != null || fields[i].nullable,
                                ) { "foreign non-null column contains null" }
                                require(value !is Double || value.isFinite()) { "foreign float must be finite" }
                            }
                        }
                }
            }
            require(source.available() == 0) { "foreign IPC has trailing bytes" }
        }
    }
}
