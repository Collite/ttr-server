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

    // Fair, here and outside the heap: first come, first served. Only very small ones may pass.
    private val room = Semaphore(allUnits, true)

    // What large moves may take outside the heap together. The rest is for the line to Redis and for small tables.
    private val outsideUnits = units(directBytes * 4 / 7)
    private val outside = Semaphore(outsideUnits, true)

    // A part of that rest, for small moves of known size. They wait for each other here, and never for a large one.
    private val smallUnits = units(directBytes / 8).coerceAtLeast(1)
    private val small = Semaphore(smallUnits, true)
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
        private var heldOutside = 0
        private var heldSmall = 0

        // Of the call that asked for the move; the move may go on in other threads.
        private val caller = Context.current()

        private val opened = System.nanoTime()
        private var outsideWait = 0L
        private var heapWait = 0L
        private var heapAsked = 0L

        /** Where the time went. For a table everything is read before the heap is asked for, and sent after it. */
        fun times(): String {
            val now = System.nanoTime()
            val asked = if (heapAsked == 0L) now else heapAsked
            val before = asked - opened - outsideWait
            val after = if (heapAsked == 0L) 0L else now - heapAsked - heapWait

            fun ms(nanos: Long) = nanos / 1_000_000
            return "waited for room outside the heap ${ms(outsideWait)}, on it ${ms(heapWait)}; " +
                "before the heap ${ms(before)}, after it ${ms(after)} ms"
        }

        // All waits of this move together.
        private var waitLeft = TimeUnit.MILLISECONDS.toNanos(waitMillis)

        /**
         * Raises what this move holds to [bytes]. A move that holds nothing yet waits; one that holds
         * something does not, or two of them could wait for each other for ever. A move that needs more than there is
         * for all takes everything, so it runs alone.
         *
         * Memory is not all that a move waits for. A move into a table keeps its memory while it waits for a
         * connection. A move out of a table has given its connection back when it waits here.
         */
        fun reserve(bytes: Long) {
            val wanted = units(bytes).coerceAtMost(allUnits)
            if (wanted <= held) return
            take(room, wanted - held, wait = held == 0)
            held = wanted
        }

        /** The same outside the heap. Who needs both kinds asks for this one first, so that no two wait for each other. */
        fun reserveOutside(bytes: Long) {
            val wanted = units(bytes).coerceAtMost(outsideUnits)
            if (wanted <= heldOutside) return
            take(outside, wanted - heldOutside, wait = heldOutside == 0)
            heldOutside = wanted
        }

        /** The same for a small move, which has a count of its own and so passes the large ones that wait. */
        fun reserveSmall(bytes: Long) {
            val wanted = units(bytes).coerceAtMost(smallUnits)
            if (wanted <= heldSmall) return
            take(small, wanted - heldSmall, wait = heldSmall == 0)
            heldSmall = wanted
        }

        /**
         * The same for a table that turns out to be large while it is read: all of [bytes] or nothing, and no wait,
         * for it has rows and a connection. It does not pass those that wait already. Because all that the table can
         * still need is taken at once, two that grow beside each other never stand in each other's way.
         */
        fun tryOutside(bytes: Long): Boolean {
            if (heldOutside > 0) return true
            val wanted = units(bytes).coerceAtMost(outsideUnits)
            // With a time, even none, the queue counts. Without one a semaphore lets this call pass it.
            if (!outside.tryAcquire(wanted, 0, TimeUnit.NANOSECONDS)) return false
            heldOutside = wanted
            return true
        }

        private fun take(
            from: Semaphore,
            more: Int,
            wait: Boolean,
        ) {
            val asked = System.nanoTime()
            if (from === room && heapAsked == 0L) heapAsked = asked
            val got =
                when {
                    !wait -> from.tryAcquire(more)
                    // A small one may pass those that wait: it hardly delays them.
                    more <= SMALL_UNITS && from.tryAcquire(more) -> true
                    else -> waitFor(from, more)
                }
            val waited = System.nanoTime() - asked
            if (from === room) heapWait += waited else outsideWait += waited
            if (!got) {
                throw NoRoomException("${more.toLong() * UNIT} bytes more are needed, other moves hold the memory")
            }
        }

        private fun waitFor(
            from: Semaphore,
            more: Int,
        ): Boolean {
            val start = System.nanoTime()
            val callerLeft = caller.deadline?.timeRemaining(TimeUnit.NANOSECONDS) ?: Long.MAX_VALUE
            val got = from.tryAcquire(more, minOf(waitLeft, callerLeft), TimeUnit.NANOSECONDS)
            waitLeft = (waitLeft - (System.nanoTime() - start)).coerceAtLeast(0)
            if (got && caller.isCancelled) {
                from.release(more)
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
                outside.release(heldOutside)
                heldOutside = 0
                small.release(heldSmall)
                heldSmall = 0
            }
        }
    }

    companion object {
        private const val UNIT = 1024L
        private const val SMALL_UNITS = 1024

        /** A move that waits for the line may hold memory that others wait for, so it does not wait long. */
        private const val LINE_WAIT_MILLIS = 5_000L

        private fun units(bytes: Long): Int =
            ((bytes.coerceIn(0, Long.MAX_VALUE - UNIT) + UNIT - 1) / UNIT).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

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

/** A table turned out to be large, and others hold the room it needs. Nothing is written yet, so it can start again. */
class OutgrownException : RuntimeException("the table is large, and other moves hold the memory it needs")

/** Whether memory was the reason, on the heap or outside it. */
internal fun isOutOfMemory(e: Throwable): Boolean =
    generateSequence(e) { it.cause }
        .take(10)
        .any {
            it is OutOfMemoryError ||
                it is OutOfMemoryException ||
                it is NoRoomException ||
                it is RowsTooWideException ||
                it is OutgrownException
        }
