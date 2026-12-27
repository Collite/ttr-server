// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import java.io.InputStream

/**
 * Reads [value] once and lets it go with its last byte. An Arrow reader lives until its move has ended, and would keep a
 * whole value on the heap beside the finished one.
 */
internal class ReadOnce(
    value: ByteArray,
) : InputStream() {
    private var rest: ByteArray? = value
    private var next = 0

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(
        into: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (length == 0) return 0
        val value = rest ?: return -1
        val count = minOf(length, value.size - next)
        if (count > 0) value.copyInto(into, offset, next, next + count)
        next += count
        if (next >= value.size) rest = null
        return if (count > 0) count else -1
    }

    override fun available(): Int = rest?.let { it.size - next } ?: 0

    override fun close() {
        rest = null
    }
}
