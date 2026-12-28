// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A stored value of [size] bytes, or of a size that is not known. The first read looks at its beginning.
 *
 * Arrow takes that as the length of the first message and asks for so much heap before it reads on. A value that is
 * something else, a text for example, can so ask for gigabytes, and the move would be answered as one that lacks memory.
 */
internal class StoredStream(
    private val value: InputStream,
    private val size: Long?,
) : InputStream() {
    private val start by lazy { ByteArrayInputStream(checked(value.readNBytes(START))) }

    private fun checked(first: ByteArray): ByteArray {
        if (first.size < START) throw IOException("it ends after ${first.size} bytes, no Arrow stream is that short")
        val numbers = ByteBuffer.wrap(first).order(ByteOrder.LITTLE_ENDIAN)
        // Streams of old Arrow versions begin with the length, without the mark.
        val length = numbers.getInt().let { if (it == MARK) numbers.getInt() else it }
        val left = (size ?: Long.MAX_VALUE) - numbers.position()
        if (length < 0 || length > left) throw IOException("it does not begin like an Arrow stream")
        return first
    }

    override fun read(): Int = if (start.available() > 0) start.read() else value.read()

    override fun read(
        into: ByteArray,
        offset: Int,
        length: Int,
    ): Int = (if (start.available() > 0) start else value).read(into, offset, length)

    override fun available(): Int = value.available()

    override fun close() = value.close()

    private companion object {
        const val START = 8
        const val MARK = -1
    }
}
