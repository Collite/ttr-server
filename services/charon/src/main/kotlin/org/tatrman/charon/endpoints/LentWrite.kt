// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import io.lettuce.core.codec.ByteArrayCodec
import io.lettuce.core.protocol.CommandArgs
import io.netty.buffer.ByteBuf
import java.util.concurrent.atomic.AtomicInteger

private val CRLF = "\r\n".toByteArray()

/**
 * The arguments of an EVAL that sets two keys. The client may read the values until [takeBack].
 *
 * The client keeps a command that Redis has not answered, also when nobody waits for it any more, and with it the
 * arguments. A Redis that is silent for some minutes would so fill the heap.
 */
internal class LentWrite(
    script: ByteArray,
    private val keys: List<ByteArray>,
    values: List<ByteArray>,
) : CommandArgs<ByteArray, ByteArray>(ByteArrayCodec.INSTANCE) {
    @Volatile
    private var lent: Pair<ByteArray, List<ByteArray>>? = script to values
    private val valueCount = values.size

    // Counted, not marked: the client may write a command again on a new line, while the old one still writes it.
    private val attempts = AtomicInteger()
    private val broken = AtomicInteger()

    fun takeBack() {
        lent = null
    }

    /**
     * Asked after [takeBack]: whether the values were never in a whole command. The client sends nothing of a command
     * that breaks while it is written into the buffer, so Redis cannot have got them.
     */
    val neverSent: Boolean
        get() {
            // In this order: an attempt that begins in between can only make the answer more careful.
            val failed = broken.get()
            return failed == attempts.get()
        }

    override fun count(): Int = 2 + keys.size + valueCount

    /**
     * The client does not send a command that was given up. If it is given up in the very moment of the sending, Redis
     * must still get a whole command, for the order of the answers, but never a value that is not the caller's: it
     * gets a script that does nothing.
     */
    override fun encode(buf: ByteBuf) {
        // Before the values are looked at: who takes them back and then sees no attempt knows that they are not used.
        attempts.incrementAndGet()
        try {
            encodeWhole(buf)
        } catch (e: Throwable) {
            broken.incrementAndGet()
            throw e
        }
    }

    private fun encodeWhole(buf: ByteBuf) {
        val (script, values) = lent ?: (NOTHING to List(valueCount) { ByteArray(0) })
        val count = keys.size.toString().toByteArray()
        // At once: a buffer that grows with the value is there twice each time.
        buf.ensureWritable((listOf(script, count) + keys + values).sumOf { it.size + WORD_BYTES })
        for (part in listOf(script, count) + keys + values) {
            buf.writeByte('$'.code)
            buf.writeBytes(part.size.toString().toByteArray())
            buf.writeBytes(CRLF)
            buf.writeBytes(part)
            buf.writeBytes(CRLF)
        }
    }

    override fun toString(): String = "LentWrite"

    private companion object {
        /** The length of a word and the line ends, at most. */
        const val WORD_BYTES = 16
        val NOTHING = "return redis.status_reply('given up')".toByteArray()
    }
}
