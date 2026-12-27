// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import com.google.protobuf.ByteString
import com.google.protobuf.UnsafeByteOperations
import org.tatrman.charon.core.ValueTooLargeException
import org.apache.arrow.memory.BufferAllocator
import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.ipc.ArrowReader
import org.apache.arrow.vector.ipc.ArrowStreamReader
import org.apache.arrow.vector.types.pojo.Schema
import java.io.ByteArrayInputStream
import java.nio.ByteOrder

/**
 * Arrow IPC ↔ worker-chunk helpers shared by the worker gateways.
 *
 * **Chunk convention (mocked-suite contract, Stage 3.1):** each worker chunk's
 * `ipc_payload` (Metis `ArrowChunk.ipc_payload` / worker `ResultBatch.arrow_ipc`)
 * is a **self-contained** Arrow IPC stream — schema + one record batch + EOS —
 * matching the Polars `_serialize_record_batch` convention the explore
 * confirmed. Charon reads each payload standalone and re-assembles. The exact
 * runtime convention against the live Metis/Polars pods is reconciled in the
 * integration suite (testing policy §4); the Charon-side wiring is what these
 * helpers verify.
 */
internal object WorkerArrowCodec {
    /**
     * The chunks of a stage-in, each a stream of its own with the schema, made one by one as they are sent. No batches
     * give one chunk with the schema alone, for an empty DataFrame.
     *
     * What is sent is counted with every schema. A chunk that would pass [maxBytes] is not made: a worker stores a
     * frame only after it has read the whole stream, so breaking off here stores nothing.
     */
    fun chunks(
        schema: Schema,
        batches: List<VectorSchemaRoot>,
        maxBytes: Long,
        reserve: (Long) -> Unit,
    ): Sequence<ByteString> =
        sequence {
            var sent = 0L
            for (one in batches.map { listOf(it) }.ifEmpty { listOf(emptyList()) }) {
                val chunk =
                    try {
                        finishedValue(schema, one, maxBytes - sent, reserve)
                    } catch (e: ValueTooLargeException) {
                        throw ValueTooLargeException(sent + e.bytes)
                    }
                sent += chunk.size
                yield(UnsafeByteOperations.unsafeWrap(chunk))
            }
        }

    /**
     * Collects the chunks of a scan-out and stops as soon as their batches are over [maxBytes], counted as the move
     * counts them: without the schema that each chunk repeats.
     */
    class Collected(
        private val maxBytes: Long,
        /** Hears the bytes of all chunks so far. As much again is needed to make one stream of them. */
        private val reserve: (Long) -> Unit,
    ) {
        val chunks = mutableListOf<ByteString>()
        private var bytes = 0L
        private var batchBytes = 0L
        private var schemaBytes = -1

        fun add(chunk: ByteString) {
            if (schemaBytes < 0) schemaBytes = schemaBytesOf(chunk)
            bytes += chunk.size()
            batchBytes += (chunk.size() - schemaBytes - END_MARK).coerceAtLeast(0)
            if (batchBytes > maxBytes) throw ValueTooLargeException(batchBytes)
            reserve(bytes)
            chunks += chunk
        }

        /** The message with the schema: a mark, the length of the metadata, the metadata. */
        private fun schemaBytesOf(chunk: ByteString): Int {
            if (chunk.size() < 8) return 0
            val head = chunk.substring(0, 8).asReadOnlyByteBuffer().order(ByteOrder.LITTLE_ENDIAN)
            return if (head.getInt(0) == -1) 8 + head.getInt(4) else 0
        }
    }

    private const val END_MARK = 8

    /**
     * Re-assemble a list of standalone IPC-stream [payloads] into a single
     * coherent IPC stream and return an [ArrowReader] over it. Empty / schema-
     * only payloads contribute their schema (from the first non-null payload)
     * and no rows. Returns `null` if there are no payloads at all.
     */
    fun payloadsToReader(
        payloads: List<ByteString>,
        alloc: BufferAllocator,
    ): ArrowReader? {
        if (payloads.isEmpty()) return null
        val ownedBatches = mutableListOf<VectorSchemaRoot>()
        var schema: Schema? = null
        try {
            for (payload in payloads) {
                ArrowStreamReader(payload.newInput(), alloc).use { rd ->
                    if (schema == null) schema = rd.vectorSchemaRoot.schema
                    while (rd.loadNextBatch()) {
                        val src = rd.vectorSchemaRoot
                        if (src.rowCount == 0) continue
                        val owned = VectorSchemaRoot.create(src.schema, alloc)
                        ownedBatches.add(owned)
                        for (i in 0 until src.schema.fields.size) {
                            val dst = owned.getVector(i)
                            dst.reAlloc()
                            src.getVector(i).makeTransferPair(dst).transfer()
                        }
                        owned.rowCount = src.rowCount
                    }
                }
            }
            val finalSchema = schema ?: return null
            val bytes = finishedValue(finalSchema, ownedBatches)
            return ArrowStreamReader(ByteArrayInputStream(bytes), alloc)
        } finally {
            ownedBatches.forEach { it.close() }
        }
    }

    /** The schema of the first payload (for a describe probe). */
    fun schemaOf(
        payload: ByteArray,
        alloc: BufferAllocator,
    ): Schema = ArrowStreamReader(ByteArrayInputStream(payload), alloc).use { it.vectorSchemaRoot.schema }
}
