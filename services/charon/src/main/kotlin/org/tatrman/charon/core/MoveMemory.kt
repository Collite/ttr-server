// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.core

import com.sun.management.HotSpotDiagnosticMXBean
import io.grpc.Context
import org.apache.arrow.memory.AllocationListener
import org.apache.arrow.memory.BufferAllocator
import org.apache.arrow.memory.OutOfMemoryException
import org.apache.arrow.memory.RootAllocator
import org.slf4j.LoggerFactory
import java.lang.management.ManagementFactory
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

private val log = LoggerFactory.getLogger(MoveMemory::class.java)

/**
 * The memory that all moves of this charon share.
 *
 * **On the heap** lie the value that was read from Redis and the finished value for the target. Java cannot limit them
 * for one move, so a move reserves their bytes here ([Share.reserve]) before it takes them.
 *
 * **Outside the heap** lie Arrow's batches and the buffers of the line to Redis ([line]). [allocator] counts both, and its
 * limit makes a move fail with an exception before Java itself runs out.
 *
 * Every move has a [Share] with an allocator of its own. What is still held there when the move has ended can never be
 * given back: it is [lostBytes].
 */
class MoveMemory(
    /** For all moves together, on the heap. */
    val heapBytes: Long,
    /** For all moves together, outside the heap. */
    val directBytes: Long,
    /** How long a move that holds nothing waits for room. */
    private val waitMillis: Long = 30_000,
) {
    val allocator: BufferAllocator = RootAllocator(AllocationListener.NOOP, directBytes, PoolSizes)

    /** The room of the line to Redis, in the same count. */
    val line = LineRoom(allocator, minOf(waitMillis, LINE_WAIT_MILLIS))

    private val allUnits = units(heapBytes).coerceAtLeast(1)

    // Fair: a large move gets its turn, small ones do not pass it for ever.
    private val room = Semaphore(allUnits, true)
    private val lost = AtomicLong()
    private val moves = AtomicLong()

    fun reservedBytes(): Long = (allUnits - room.availablePermits()).toLong() * UNIT

    /** Held by moves. What the line to Redis keeps is not among it. */
    fun heldBytes(): Long = (allocator.allocatedMemory - line.keptBytes).coerceAtLeast(0)

    /** Held by moves that have ended. Only a restart gives it back. */
    fun lostBytes(): Long = lost.get()

    /**
     * Whether so much is lost that one value of [largest] bytes no longer fits beside it. Work that goes on never
     * counts, however heavy it is: only bytes of moves that have ended.
     */
    fun isLost(largest: Long): Boolean = lost.get() > (directBytes - largest).coerceAtLeast(0)

    fun open(): Share = Share("move-${moves.incrementAndGet()}")

    /** What one move holds. Closing it gives everything back. */
    inner class Share internal constructor(
        private val name: String,
    ) : AutoCloseable {
        val allocator: BufferAllocator = this@MoveMemory.allocator.newChildAllocator(name, 0, Long.MAX_VALUE)
        private var held = 0

        // Of the call that asked for the move; the move may go on in other threads.
        private val caller = Context.current()

        /**
         * Raises what this move holds to [bytes]. A move that holds nothing yet waits for its turn; one that holds
         * something does not, or two of them could wait for each other for ever. A move that needs more than there is
         * for all takes everything, so it runs alone.
         *
         * Memory is not all that a move waits for. A move out of a table keeps its connection while it waits here, and
         * one into a table keeps its memory while it waits for a connection. If they share a pool, each can wait for the
         * other, until the first of the two limits ends it (30 seconds each, by default).
         */
        fun reserve(bytes: Long) {
            val wanted = units(bytes).coerceAtMost(allUnits)
            val more = wanted - held
            if (more <= 0) return
            val got =
                when {
                    held > 0 -> room.tryAcquire(more)
                    // A small one may pass those that wait: it hardly delays them.
                    more <= SMALL_UNITS && room.tryAcquire(more) -> true
                    else -> waitFor(more)
                }
            if (!got) {
                throw NoRoomException("${more.toLong() * UNIT} bytes more are needed, other moves hold the memory")
            }
            held = wanted
        }

        private fun waitFor(more: Int): Boolean {
            val left = caller.deadline?.timeRemaining(TimeUnit.MILLISECONDS) ?: Long.MAX_VALUE
            val got = room.tryAcquire(more, minOf(waitMillis, left), TimeUnit.MILLISECONDS)
            if (got && caller.isCancelled) {
                room.release(more)
                throw NoRoomException("the caller has gone while the move waited")
            }
            return got
        }

        override fun close() {
            try {
                val left = allocator.allocatedMemory
                if (left > 0) {
                    log.error(
                        "{} has ended and still holds {} bytes outside the heap; {} lost",
                        name,
                        left,
                        lost.addAndGet(left),
                    )
                }
                allocator.close()
            } catch (e: IllegalStateException) {
                log.debug("the allocator of {} was not empty", name, e)
            } finally {
                // Also when the lines above fail, for lack of memory for example: other moves wait for this room.
                room.release(held)
                held = 0
            }
        }
    }

    companion object {
        private const val UNIT = 1024L
        private const val SMALL_UNITS = 1024

        /** A move that waits for the line may hold memory that others wait for, so it does not wait long. */
        private const val LINE_WAIT_MILLIS = 5_000L

        private fun units(bytes: Long): Int = ((bytes + UNIT - 1) / UNIT).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()

        /** A part of what this Java has, on the heap and outside. */
        fun ofThisJvm(
            heapShare: Double = 0.4,
            directShare: Double = 0.92,
            waitMillis: Long = 30_000,
        ): MoveMemory {
            val heap = Runtime.getRuntime().maxMemory()
            // 0 means that nothing was set; Java then takes the size of the heap.
            val direct =
                ManagementFactory
                    .getPlatformMXBean(HotSpotDiagnosticMXBean::class.java)
                    .getVMOption("MaxDirectMemorySize")
                    .value
                    .toLong()
                    .takeIf { it > 0 } ?: heap
            return MoveMemory((heap * heapShare).toLong(), (direct * directShare).toLong(), waitMillis)
        }
    }
}

/** There is no room for a move now, because others hold it. */
class NoRoomException(
    message: String,
) : RuntimeException(message)

/** Whether memory was the reason, on the heap or outside it. */
internal fun isOutOfMemory(e: Throwable): Boolean =
    generateSequence(e) { it.cause }
        .take(10)
        .any {
            it is OutOfMemoryError || it is OutOfMemoryException || it is NoRoomException || it is RowsTooWideException
        }
