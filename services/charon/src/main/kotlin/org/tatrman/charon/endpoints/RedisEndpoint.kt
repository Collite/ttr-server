// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import org.tatrman.charon.core.CommitUnknownException
import org.tatrman.charon.core.Integrity
import org.tatrman.charon.core.LineRoom
import org.tatrman.charon.core.LocationKind
import org.tatrman.charon.core.Source
import org.tatrman.charon.core.Target
import org.tatrman.charon.core.WriteRefusedException
import org.tatrman.charon.core.isOutOfMemory
import io.lettuce.core.ClientOptions
import io.lettuce.core.RedisChannelHandler
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.RedisCommandTimeoutException
import io.lettuce.core.RedisConnectionStateListener
import io.lettuce.core.RedisException
import io.lettuce.core.RedisFuture
import io.lettuce.core.RedisURI
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.sync.RedisCommands
import io.lettuce.core.codec.ByteArrayCodec
import io.lettuce.core.output.StatusOutput
import io.lettuce.core.protocol.CommandType
import io.lettuce.core.protocol.DecodeBufferPolicies
import io.lettuce.core.resource.ClientResources
import io.lettuce.core.resource.NettyCustomizer
import io.netty.channel.Channel
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.ipc.ArrowStreamReader
import org.apache.arrow.vector.types.pojo.Schema
import org.slf4j.LoggerFactory
import org.tatrman.transfer.v1.DescribeResult
import org.tatrman.transfer.v1.EvictResult
import org.tatrman.transfer.v1.RedisEntry
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private val log = LoggerFactory.getLogger(RedisEndpoint::class.java)

/**
 * The narrow Redis command surface Charon's [RedisEndpoint] needs.
 *
 * `RedisCommands<K,V>` is a 19-inheritance-deep union of every Redis
 * command group (string, hash, sorted set, stream, JSON, vector, …)
 * and proxies it via mockk/byte-buddy blow the JVM method limit
 * (`Method[] too large`). The endpoint only needs six: get, a set
 * of two keys, del, exists, strlen, pttl — so we declare them on a small
 * interface and have Lettuce's `RedisCommands` fulfil it via a thin
 * default impl.
 *
 * Tests mock this interface directly; production uses [LettuceRedisOps]
 * which delegates to a `StatefulRedisConnection<ByteArray, ByteArray>`.
 */
interface RedisOps {
    fun get(key: ByteArray): ByteArray?

    /** Sets [key] to [value] and [otherKey] to [otherValue] in one step, both with the same time to live, if any.
     *  Either both are set or neither is, and then the older values stay. Throws [RedisCommandExecutionException]
     *  only when Redis has refused the one and only try, so that nothing was set. */
    fun setBoth(
        key: ByteArray,
        value: ByteArray,
        otherKey: ByteArray,
        otherValue: ByteArray,
        ttlSeconds: Long?,
    )

    fun del(vararg keys: ByteArray): Long

    fun exists(vararg keys: ByteArray): Long

    fun strlen(key: ByteArray): Long

    fun pttl(key: ByteArray): Long

    /** Fails with [RedisSilentException] while Redis lets commands wait without an answer. Costs nothing otherwise. */
    fun checkAnswers() = Unit
}

/** Redis did not answer earlier commands in time, and does not answer now. The command was not sent. */
class RedisSilentException : RedisException("Redis has not answered for a while, nothing was sent to it")

/** Memory ran out before the command was whole, so Redis got nothing of it. */
class NotSentException(
    cause: Throwable,
) : RuntimeException("not sent to Redis: ${cause.message}", cause)

/** The production impl — thin delegates onto Lettuce's sync commands. */
class LettuceRedisOps internal constructor(
    private val connection: StatefulRedisConnection<ByteArray, ByteArray>,
    private val setBothScript: String,
) : RedisOps {
    constructor(connection: StatefulRedisConnection<ByteArray, ByteArray>) : this(connection, SET_BOTH)

    /**
     * Waits for a lost line as long as a command would. Lettuce itself takes commands without a line too, and keeps each
     * with its whole value until Redis is back, also after its time has run out: a few large ones fill the heap.
     */
    private val sync: RedisCommands<ByteArray, ByteArray>
        get() {
            checkAnswers()
            val end = System.nanoTime() + connection.timeout.toNanos()
            while (!connection.isOpen) {
                if (System.nanoTime() - end > 0) {
                    silent = true
                    throw RedisCommandTimeoutException("no connection to Redis for ${connection.timeout}")
                }
                Thread.sleep(50)
            }
            return connection.sync()
        }

    /** A command has waited its whole time, and Redis has not answered since. */
    @Volatile
    private var silent = false
    private var question: RedisFuture<String>? = null

    /**
     * When Redis was silent before, it is asked first, for a second at most. Otherwise every large move would wait for
     * the whole time limit again, and hold its share of the memory while others need it. One question at a time.
     */
    override fun checkAnswers() {
        if (!silent) return
        val asked =
            synchronized(this) {
                question?.takeUnless { it.isDone } ?: if (connection.isOpen) {
                    connection.async().ping().also { question = it }
                } else {
                    null
                }
            }
        val answered =
            asked != null &&
                asked.await(SILENCE_CHECK_MILLIS, TimeUnit.MILLISECONDS) &&
                !asked.toCompletableFuture().isCompletedExceptionally
        if (!answered) throw RedisSilentException()
        silent = false
    }

    private fun <T> watched(ask: RedisCommands<ByteArray, ByteArray>.() -> T): T {
        val commands = sync
        try {
            return commands.ask()
        } catch (e: RedisCommandTimeoutException) {
            silent = true
            throw e
        }
    }

    /** How often the line to Redis was lost. */
    private val lostLines = AtomicInteger()

    /** Told when the line is lost, and the client's buffers with it. */
    @Volatile
    internal var onLineLost: () -> Unit = {}

    init {
        connection.addListener(
            object : RedisConnectionStateListener {
                override fun onRedisDisconnected(connection: RedisChannelHandler<*, *>) {
                    lostLines.incrementAndGet()
                    onLineLost()
                }
            },
        )
    }

    override fun get(key: ByteArray): ByteArray? = watched { get(key) }

    override fun setBoth(
        key: ByteArray,
        value: ByteArray,
        otherKey: ByteArray,
        otherValue: ByteArray,
        ttlSeconds: Long?,
    ) {
        val ttl = ttlSeconds?.toString().orEmpty().toByteArray(Charsets.UTF_8)
        val write = LentWrite(setBothScript.toByteArray(), listOf(key, otherKey), listOf(value, otherValue, ttl))
        val before = lostLines.get()
        try {
            watched { dispatch(CommandType.EVAL, StatusOutput(ByteArrayCodec.INSTANCE), write) }
        } catch (e: RedisCommandExecutionException) {
            if (lostLines.get() == before) throw e
            // Lettuce sends a write without an answer again on the next line. This refusal is the repeat's.
            throw RedisException("the connection was lost during the write, the repeat was refused: ${e.message}", e)
        } catch (e: Throwable) {
            write.takeBack()
            if (write.neverSent && isOutOfMemory(e)) throw NotSentException(e)
            throw e
        } finally {
            write.takeBack()
        }
    }

    override fun del(vararg keys: ByteArray): Long = watched { del(*keys) }

    override fun exists(vararg keys: ByteArray): Long = watched { exists(*keys) }

    override fun strlen(key: ByteArray): Long = watched { strlen(key) }

    override fun pttl(key: ByteArray): Long = watched { pttl(key) }

    internal companion object {
        private const val SILENCE_CHECK_MILLIS = 1_000L

        /**
         * One script and not MULTI: all moves share one connection, and a MULTI would take in other moves' commands.
         *
         * With `#!lua` as the very first line Redis checks its memory limit before it copies the value for the script.
         * Without it a refused write leaves that copy behind, and Redis refuses the small writes of others too.
         * Redis knows this line since 7.0; an older one refuses the script.
         *
         * The end clears the copy of a stored value, which would count against the memory limit until some 50 later
         * scripts have run. The argument has to go first, else the copy is still in use. Both keys are set by then and
         * Redis takes nothing back, so an error here would be a false refusal: it stays inside `pcall`. The inner
         * function is needed, because a missing name fails before `pcall(name)` starts.
         */
        val SET_BOTH =
            """
            #!lua
            local answer
            if ARGV[3] == '' then
              answer = redis.call('MSET', KEYS[1], ARGV[1], KEYS[2], ARGV[2])
            else
              redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[3])
              answer = redis.call('SET', KEYS[2], ARGV[2], 'EX', ARGV[3])
            end
            pcall(function()
              ARGV[1] = nil
              collectgarbage()
            end)
            return answer
            """.trimIndent()
    }
}

/**
 * Redis-backed endpoint for the platform Redis (charon/architecture.md §2).
 *
 * **Atomicity strategy.** The value and its fingerprint, a sidecar key
 * `[key]:schema-fp` with the same TTL, are set by one script, which Redis runs
 * as one step (architecture §5 "no-partial-write" invariant). A write that
 * fails leaves the older value and its fingerprint.
 *
 * **Sidecar convention.** The schema fingerprint is stored at `[key]:schema-fp`
 * (Lettuce synchronous GET). A missing sidecar is drift: the pipe treats it
 * as `SourceNotFound` because the row is incomplete.
 *
 * **Drift detection.** [open] returns `null` if either the value or the
 * sidecar is missing — the move never starts. A DELETE of one without the
 * other is the failure mode the sidecar guards against.
 */
class RedisEndpoint(
    private val ops: RedisOps,
    /** The most bytes that the finished value may have: the cap of this move,
     *  at most `charon.redis.max-value-bytes` (contracts §8). A larger one is
     *  not sent ([org.tatrman.charon.core.ValueTooLargeException]). */
    val maxValueBytes: Long = 64L * 1024L * 1024L,
    /** The fallback TTL (in seconds) for a `RedisEntry` whose
     *  `ttl_seconds` is unset. Mirrored from `charon.redis.default-ttl-s`
     *  (contracts §8). A `null` default means "no expiry" (discouraged
     *  but supported; the contracts doc warns against it). */
    val defaultTtlSeconds: Long? = 86_400L,
    /** A parent allocator used by both [open] (the source's
     *  reader) and [begin] (the target's owned per-batch
     *  roots + the commit-time writer). Both source and
     *  target of a move must share a root allocator
     *  (Arrow's `TransferPair` requirement). The default
     *  is a fresh `RootAllocator` per endpoint instance —
     *  tests pass the same parent to the executor's source
     *  and target. */
    parentAllocator: org.apache.arrow.memory.BufferAllocator? = null,
    /** Asked for room for the finished value before it is built. */
    private val reserveFinished: (Long) -> Unit = {},
    /** Room outside the heap for the client's buffers; `null` counts nothing. */
    private val line: LineRoom? = null,
) : Source,
    Target {
    private val parentAllocator: org.apache.arrow.memory.BufferAllocator =
        parentAllocator ?: org.apache.arrow.memory
            .RootAllocator()

    /** Convenience constructor for the production wiring — wraps a
     *  Lettuce connection in [LettuceRedisOps]. */
    constructor(
        connection: StatefulRedisConnection<ByteArray, ByteArray>,
        maxValueBytes: Long = 64L * 1024L * 1024L,
        defaultTtlSeconds: Long? = 86_400L,
    ) : this(LettuceRedisOps(connection), maxValueBytes, defaultTtlSeconds)

    private var currentLocation: RedisEntry? = null

    // --- Source ---

    override fun open(): ArrowStreamReader? {
        val loc = currentLocation ?: error("open() called before setLocation")
        val key = keyOf(loc.key)
        val read = { ops.get(key) }
        val value = (if (line == null) read() else line.forRead(ops.strlen(key), read)) ?: return null
        // Drift guard: a value with no sidecar fingerprint is incomplete.
        // Treat as missing.
        val fp = ops.get(keyOf(fpKey(loc.key))) ?: return null
        log.debug(
            "open: redis key {} ({} bytes, fp {}...)",
            loc.key,
            value.size,
            String(fp).take(8),
        )
        // The reader allocates under the move's allocator and is closed by the pipe. No child of its own: it would
        // leak, for a source has no discard hook to close it.
        return ArrowStreamReader(StoredStream(ReadOnce(value), value.size.toLong()), parentAllocator)
    }

    override fun size(): Long? = currentLocation?.let { ops.strlen(keyOf(it.key)) }

    override fun kind(): LocationKind = LocationKind.REDIS

    override fun ref(): String = currentLocation?.key ?: "<unset>"

    // --- Target (three-phase write) ---

    override fun begin(schema: Schema): Any {
        val loc = currentLocation ?: error("begin() called before setLocation")
        val ttl =
            when {
                loc.hasTtlSeconds() && loc.ttlSeconds > 0 -> loc.ttlSeconds
                defaultTtlSeconds != null && defaultTtlSeconds > 0 -> defaultTtlSeconds
                else -> null
            }
        return RedisWriteReceipt(
            key = loc.key,
            ttlSeconds = ttl,
            schema = schema,
            // Per-move child allocator under the endpoint's
            // parent (so the source's reader and the target's
            // owned batch roots share a root — required by
            // Arrow's TransferPair).
            allocator =
                parentAllocator.newChildAllocator("redis-write-${loc.key}", 0, Long.MAX_VALUE),
        )
    }

    override fun writeBatch(
        receipt: Any,
        root: VectorSchemaRoot,
    ) {
        if (root.rowCount == 0) return
        val r = receipt as RedisWriteReceipt
        // R1.2: materialise the batch into an owned root. The
        // reader's reused root (the pipe's `src.vectorSchemaRoot`)
        // reloads on every `loadNextBatch()` call, so a stored
        // reference would have rowCount == 0 by `commit()` time.
        val owned = VectorSchemaRoot.create(r.schema, r.allocator)
        try {
            for (i in 0 until r.schema.fields.size) {
                val srcVec = root.getVector(i)
                val dstVec = owned.getVector(i)
                dstVec.reAlloc()
                srcVec.makeTransferPair(dstVec).transfer()
            }
            owned.rowCount = root.rowCount
            r.pendingBatches.add(owned)
        } catch (e: Throwable) {
            owned.close()
            throw e
        }
    }

    override fun commit(receipt: Any): Any {
        val r = receipt as RedisWriteReceipt
        val bytes: ByteArray
        val fp: String
        try {
            bytes = finishedValue(r.schema, r.pendingBatches, maxValueBytes, reserveFinished)
            fp = Integrity.fingerprint(r.schema)
        } finally {
            // Before the write: the client needs memory of its own to send the value.
            r.closeAll()
            r.allocator.close()
        }
        // Value and sidecar appear together, with the same TTL, or not at all.
        // Once the command is sent, only Redis's own refusal proves that nothing
        // was set: Lettuce sends a command that waits for a lost connection later.
        var sending = false
        try {
            val send = {
                sending = true
                ops.setBoth(keyOf(r.key), bytes, keyOf(fpKey(r.key)), fp.toByteArray(Charsets.UTF_8), r.ttlSeconds)
            }
            if (line == null) send() else line.forWrite(bytes.size.toLong(), send)
            log.debug("commit: redis key {} ({} bytes, ttl={}s)", r.key, bytes.size, r.ttlSeconds)
        } catch (e: RedisCommandExecutionException) {
            throw WriteRefusedException(r.key, e)
        } catch (e: Throwable) {
            // No room for the line: the command never went out.
            if (!sending || e is NotSentException || e is RedisSilentException) throw e
            throw CommitUnknownException(r.key, e)
        }
        return CommitReceipt(key = r.key)
    }

    override fun discard(receipt: Any) {
        val r = receipt as? RedisWriteReceipt ?: return
        // Nothing is deleted here: before [commit] this move has set nothing, and a value under the key is an older one.
        r.closeAll()
        r.allocator.close()
    }

    // --- Standalone ops ---

    fun describe(entry: RedisEntry): DescribeResult {
        val builder = DescribeResult.newBuilder()
        val present = ops.exists(keyOf(entry.key)) > 0
        if (!present) {
            return builder
                .setExists(false)
                .setRowCount(-1L)
                .setSizeBytes(-1L)
                .build()
        }
        val fp = ops.get(keyOf(fpKey(entry.key)))?.toString(Charsets.UTF_8).orEmpty()
        val size = ops.strlen(keyOf(entry.key))
        val pttl = ops.pttl(keyOf(entry.key))
        val result =
            builder
                .setExists(true)
                .setSchemaFingerprint(fp)
                .setRowCount(-1L)
                .setRowCountExact(false)
                .setSizeBytes(size)
        if (pttl > 0) {
            // pttl > 0: ms remaining. Render as ISO-8601 instant. The
            // contracts doc says "expires_at" is a string; we use the
            // canonical ISO instant format (e.g. "2026-06-14T12:00:00Z")
            // which the charon-mcp tool layer can re-parse.
            val expiresAt = Instant.now().plusMillis(pttl).toString()
            result.setExpiresAt(expiresAt)
        }
        return result.build()
    }

    fun evict(entry: RedisEntry): EvictResult {
        val existed = ops.exists(keyOf(entry.key)) > 0
        // Idempotent DEL — both keys regardless of prior existence. The
        // contract is that Evict is safe to retry.
        ops.del(keyOf(entry.key), keyOf(fpKey(entry.key)))
        return EvictResult.newBuilder().setExisted(existed).build()
    }

    fun setLocation(loc: RedisEntry) {
        currentLocation = loc
    }

    companion object {
        const val SCHEMA_FP_SIDECAR_SUFFIX = ":schema-fp"

        /** Build a Lettuce [RedisClient] from a `redis://` URL (charon/contracts.md §8). */
        fun clientFromUrl(url: String): RedisClient {
            val resources =
                ClientResources
                    .builder()
                    .nettyCustomizer(
                        object : NettyCustomizer {
                            override fun afterChannelInitialized(channel: Channel) = ReplyGuard.addTo(channel)
                        },
                    ).build()
            return RedisClient.create(resources, RedisURI.create(url)).apply {
                // By default the client drops what it has read only when that fills three quarters of its buffer. After many
                // small answers a large one would so make the buffer almost twice as large as LineRoom counts.
                options = ClientOptions.builder().decodeBufferPolicy(DecodeBufferPolicies.always()).build()
            }
        }

        /** The sidecar key for a value's schema fingerprint. */
        fun fpKey(valueKey: String): String = "$valueKey$SCHEMA_FP_SIDECAR_SUFFIX"

        /** Encode an ASCII [String] key to the `byte[]` shape [ByteArrayCodec] expects. */
        fun keyOf(s: String): ByteArray = s.toByteArray(Charsets.UTF_8)
    }
}

/** Internal write-state — the receipt returned by [RedisEndpoint.begin]
 *  and threaded through `writeBatch` / `commit` / `discard`. The
 *  [allocator] backs the [pendingBatches] materialised roots
 *  (R1.2). */
internal data class RedisWriteReceipt(
    val key: String,
    val ttlSeconds: Long?,
    val schema: Schema,
    val allocator: org.apache.arrow.memory.BufferAllocator,
    val pendingBatches: MutableList<VectorSchemaRoot> = mutableListOf(),
) {
    fun fingerprint(): String = Integrity.fingerprint(schema)

    fun closeAll() {
        pendingBatches.forEach { it.close() }
        pendingBatches.clear()
    }
}
