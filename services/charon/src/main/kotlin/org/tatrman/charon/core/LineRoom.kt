// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.core

import io.netty.util.internal.PlatformDependent
import org.apache.arrow.memory.BufferAllocator
import org.apache.arrow.memory.OutOfMemoryException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * What the one line to Redis takes outside the heap, in the same count as the batches of the moves.
 *
 * The client collects an answer in a buffer that grows with it and that it keeps for as long as the line lives, so the
 * largest answer so far stays counted. While the buffer grows, the old and the new one are there together. A write
 * takes a buffer as large as its value until it is sent.
 *
 * Room is taken before a command goes out. A move that gets none has therefore written nothing, and can say so.
 */
class LineRoom internal constructor(
    private val all: BufferAllocator,
    private val waitMillis: Long,
) {
    // One answer at a time makes the buffer grow, or two would each count the same growth.
    private val growing = ReentrantLock(true)
    private val kept = ArrayDeque<BufferAllocator>()

    @Volatile
    private var losses = 0

    /** Counted for good, until the line is lost. */
    @Volatile
    var keptBytes: Long = 0
        private set

    /** Runs [read], whose answer has about [bytes]. */
    fun <T> forRead(
        bytes: Long,
        read: () -> T,
    ): T {
        val need = needFor(bytes)
        if (bytes <= SMALL || need <= keptBytes) return read()
        if (!growing.tryLock(waitMillis, TimeUnit.MILLISECONDS)) {
            throw NoRoomException("other large values are being read from Redis")
        }
        try {
            val more = need - keptBytes
            if (more <= 0) return read()
            val growth = take(more)
            val before = losses
            var answered = false
            try {
                return take(need).use { read() }.also { answered = true }
            } finally {
                // After a failure too: how far the buffer has grown is not known. Unless it went with its line.
                if (answered || losses == before) keep(growth, more) else growth.close()
            }
        } finally {
            growing.unlock()
        }
    }

    /** Runs [write], which sends [bytes]. */
    fun <T> forWrite(
        bytes: Long,
        write: () -> T,
    ): T = if (bytes <= SMALL) write() else take(needFor(bytes)).use { write() }

    /** The line is gone, and its buffer with it. */
    @Synchronized
    fun lineLost() {
        losses++
        kept.forEach { it.close() }
        kept.clear()
        keptBytes = 0
    }

    @Synchronized
    private fun keep(
        growth: BufferAllocator,
        bytes: Long,
    ) {
        kept += growth
        keptBytes += bytes
    }

    /** An allocator that nobody allocates from: it holds [bytes] of the common count until it is closed. */
    private fun take(bytes: Long): BufferAllocator {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis)
        while (true) {
            try {
                val taken = all.newChildAllocator("redis-line", bytes, bytes)
                if (javaHasRoomFor(bytes)) return taken
                taken.close()
            } catch (e: OutOfMemoryException) {
                if (bytes > all.limit) throw e
            }
            if (System.nanoTime() - end >= 0) {
                throw NoRoomException("$bytes bytes more are needed for the line to Redis, other moves hold them")
            }
            Thread.sleep(POLL_MILLIS)
        }
    }

    /**
     * The pool of the batches also holds blocks that are partly used, or free for the next batch. The count does not see
     * them, but Java's limit does. Both Arrow and the client take their memory through this one library.
     */
    private fun javaHasRoomFor(bytes: Long): Boolean {
        val used = PlatformDependent.usedDirectMemory()
        return used < 0 || PlatformDependent.maxDirectMemory() - used >= bytes
    }

    companion object {
        /** Smaller values are not counted: what stays free in every count is enough for them. */
        const val SMALL = 1024L * 1024
        private const val POLL_MILLIS = 20L
        private const val STEP = 4L * 1024 * 1024

        /** The client's buffers grow in steps of 4 MiB. */
        internal fun needFor(bytes: Long): Long = (bytes / STEP + 1) * STEP + SMALL
    }
}

/**
 * Counts a buffer as Arrow's pool stores it. The pool knows four sizes between a power of two and the next, and cuts
 * them from pieces of 4 MiB; a larger buffer is made by itself, as large as asked. Without this, Arrow's count can be a
 * quarter below what it has taken.
 */
internal object PoolSizes : org.apache.arrow.memory.rounding.RoundingPolicy {
    private const val KIB = 1024L
    private const val PIECE = 4L * 1024 * 1024

    override fun getRoundedSize(size: Long): Long {
        val step =
            if (size > PIECE || size <= 4 * KIB) {
                KIB
            } else {
                // A quarter of the power of two below.
                java.lang.Long.highestOneBit(size - 1) / 4
            }
        return (size + step - 1) / step * step
    }
}
