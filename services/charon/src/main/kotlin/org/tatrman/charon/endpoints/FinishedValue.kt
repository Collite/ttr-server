// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.VectorUnloader
import org.apache.arrow.vector.ipc.ArrowStreamWriter
import org.apache.arrow.vector.ipc.WriteChannel
import org.apache.arrow.vector.ipc.message.IpcOption
import org.apache.arrow.vector.ipc.message.MessageSerializer
import org.apache.arrow.vector.types.pojo.Schema
import org.tatrman.charon.core.ValueTooLargeException
import java.nio.ByteBuffer
import java.nio.channels.WritableByteChannel

/**
 * One Arrow IPC stream: the schema, then each of [batches] that has rows, then the end mark. No batches give a stream
 * of the schema alone. The batches stay as they are.
 *
 * The stream is written twice, the first time only to count it. So a value over [maxBytes] is refused with
 * [ValueTooLargeException] before its array exists, [reserve] hears the exact size, and the array never has to grow:
 * one that grows needs up to three times the value on the heap.
 */
internal fun finishedValue(
    schema: Schema,
    batches: List<VectorSchemaRoot>,
    maxBytes: Long = Long.MAX_VALUE,
    reserve: (Long) -> Unit = {},
): ByteArray {
    val count = Counted()
    writeStream(schema, batches, count)
    if (count.bytes > minOf(maxBytes, Int.MAX_VALUE - 8L)) throw ValueTooLargeException(count.bytes)
    reserve(count.bytes)
    val value = Filled(ByteArray(count.bytes.toInt()))
    writeStream(schema, batches, value)
    return value.bytes
}

private fun writeStream(
    schema: Schema,
    batches: List<VectorSchemaRoot>,
    to: WritableByteChannel,
) {
    val out = WriteChannel(to)
    MessageSerializer.serialize(out, schema, IpcOption.DEFAULT)
    for (batch in batches) {
        if (batch.rowCount == 0) continue
        VectorUnloader(batch).recordBatch.use { MessageSerializer.serialize(out, it, IpcOption.DEFAULT) }
    }
    ArrowStreamWriter.writeEndOfStream(out, IpcOption.DEFAULT)
}

private abstract class AlwaysOpen : WritableByteChannel {
    override fun isOpen() = true

    override fun close() = Unit
}

private class Counted : AlwaysOpen() {
    var bytes = 0L

    override fun write(src: ByteBuffer): Int {
        val more = src.remaining()
        bytes += more
        src.position(src.limit())
        return more
    }
}

private class Filled(
    val bytes: ByteArray,
) : AlwaysOpen() {
    private var next = 0

    override fun write(src: ByteBuffer): Int {
        val more = src.remaining()
        src.get(bytes, next, more)
        next += more
        return more
    }
}
