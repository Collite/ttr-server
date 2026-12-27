// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.core

import org.tatrman.charon.endpoints.JdbcAdbcReader
import org.tatrman.charon.endpoints.JdbcAdbcWriter
import org.tatrman.charon.endpoints.LettuceRedisOps
import org.tatrman.charon.endpoints.RedisEndpoint
import org.tatrman.charon.endpoints.RedisOps
import org.tatrman.charon.endpoints.SeaweedEndpoint
import org.tatrman.charon.endpoints.WorkerEndpoint
import org.apache.arrow.memory.OutOfMemoryException
import org.apache.arrow.vector.VectorSchemaRoot
import io.lettuce.core.api.StatefulRedisConnection
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.slf4j.LoggerFactory
import org.tatrman.transfer.v1.DbTable
import org.tatrman.transfer.v1.DescribeResult
import org.tatrman.transfer.v1.EvictResult
import org.tatrman.transfer.v1.Location
import org.tatrman.transfer.v1.MoveResult
import software.amazon.awssdk.services.s3.S3Client
import java.sql.SQLException

private val log = LoggerFactory.getLogger(CharonMoveExecutor::class.java)

/** What a worker's frame takes on the heap before it is read. */
private const val FRAME_START_BYTES = 8L * 1024L * 1024L

/** What a move may take outside the heap before it has to ask for room there. */
private const val SMALL_MOVE_BYTES = 16L * 1024L * 1024L

/** A value of this size takes few and small buffers, so the extra below is not counted for it. */
private const val TINY_VALUE_BYTES = 1024L * 1024L

/** Beside the value itself: the last step of a buffer that grows, and small buffers. */
private const val OUTSIDE_EXTRA_BYTES = 5L * 1024L * 1024L

/** Takes the batches of a table. When they outgrow the small share, the move needs [room], or has to start again. */
private class GrowingTable(
    private val target: Target,
    private val share: MoveMemory.Share,
    private val room: Long,
) : Target by target {
    override fun writeBatch(
        receipt: Any,
        root: VectorSchemaRoot,
    ) {
        target.writeBatch(receipt, root)
        if (share.allocator.allocatedMemory > SMALL_MOVE_BYTES && !share.tryOutside(room)) throw OutgrownException()
    }
}

/**
 * The Stage 1.3 real executor — Seaweed (Stage 1.2) + Redis (Stage 1.3)
 * wired into the planner's `Either.Left/Right` shape.
 *
 * **Atomicity.** `ArrowPipe` is the move core and enforces no-partial-write
 * via the Source/Target contract (charon/architecture.md §5). For S3
 * targets [SeaweedEndpoint] does temp-key + copy + delete; for Redis targets
 * [RedisEndpoint] does a single SET with EX (TTL) — atomic at the server.
 * The schema fingerprint rides alongside the Redis value as a sidecar key
 * `[key]:schema-fp` with the same TTL.
 *
 * **What's still stubbed.** DB-target / DB-source (Phase 2 / Stage 2.1 +
 * Stage 2.2), Worker-endpoint (Stage 3.1). These return
 * [CharonError.NotYetImplemented] and surface as `UNIMPLEMENTED` on the
 * gRPC wire — same contract as the Stage 1.1 skeleton.
 *
 * **Metric labels** are service-scoped per `AGENTS.md` §7
 * (`charon_moves_total`, `charon_move_duration_ms`).
 */
class CharonMoveExecutor(
    private val s3Client: S3Client,
    private val redisOps: RedisOps,
    private val redisMaxValueBytes: Long = 64L * 1024L * 1024L,
    private val registry: MeterRegistry = io.micrometer.core.instrument.Metrics.globalRegistry,
    private val redisDefaultTtlSeconds: Long? = 86_400L,
    /** The named-connection registry (Phase 2). `null` ⇒ no DB edges (blob-only
     *  pod); any `db_table` request then resolves to `UnknownConnectionId`. */
    private val connectionRegistry: ConnectionRegistry? = null,
    /** The JDBC connection provider (Phase 2). `null` ⇒ DB edges unavailable. */
    private val dbProvider: DbConnectionProvider? = null,
    /** The worker-gateway factory (Phase 3). `null` ⇒ no worker edges; any
     *  `worker_df` request resolves to `WorkerEngineUnavailable`. */
    private val workerGatewayFactory: WorkerGatewayFactory? = null,
    /** The server's cap for every target but Redis (`charon.move.max-bytes-default`). */
    private val maxMoveBytes: Long = 128L * 1024L * 1024L,
    /** Shared by all moves; every move takes a share of it. */
    private val memory: MoveMemory = MoveMemory.ofThisJvm(),
    /** The smallest batch that is read from a table (`charon.move.min-chunk-rows`). */
    private val minChunkRows: Int = 1_000,
) : MoveExecutor {
    /** Test wiring — takes a [RedisOps] mock directly. */
    constructor(
        s3Client: S3Client,
        redisOps: RedisOps,
    ) : this(s3Client, redisOps, 64L * 1024L * 1024L)

    /** Production wiring — wraps a Lettuce connection in [LettuceRedisOps]. */
    constructor(
        s3Client: S3Client,
        redisConnection: StatefulRedisConnection<ByteArray, ByteArray>,
        redisMaxValueBytes: Long = 64L * 1024L * 1024L,
        registry: MeterRegistry = io.micrometer.core.instrument.Metrics.globalRegistry,
        redisDefaultTtlSeconds: Long? = 86_400L,
        connectionRegistry: ConnectionRegistry? = null,
        dbProvider: DbConnectionProvider? = null,
        workerGatewayFactory: WorkerGatewayFactory? = null,
        maxMoveBytes: Long = 128L * 1024L * 1024L,
        memory: MoveMemory = MoveMemory.ofThisJvm(),
        minChunkRows: Int = 1_000,
    ) : this(
        s3Client,
        LettuceRedisOps(redisConnection),
        redisMaxValueBytes,
        registry,
        redisDefaultTtlSeconds,
        connectionRegistry,
        dbProvider,
        workerGatewayFactory,
        maxMoveBytes,
        memory,
        minChunkRows,
    )

    private val redis = RedisEndpoint(redisOps, redisMaxValueBytes, redisDefaultTtlSeconds, memory.allocator)

    init {
        (redisOps as? LettuceRedisOps)?.onLineLost = memory.line::lineLost
    }

    private val dbReader: JdbcAdbcReader? = dbProvider?.let { JdbcAdbcReader(it, memory.allocator) }
    private val dbWriter: JdbcAdbcWriter? = dbProvider?.let { JdbcAdbcWriter(it) }

    override fun materialize(plan: Plan): Either<CharonError, MoveResult> = copyOrMaterialize(plan)

    override fun copy(plan: Plan): Either<CharonError, MoveResult> = copyOrMaterialize(plan)

    override fun stage(plan: Plan): Either<CharonError, MoveResult> {
        // Stage moves any source INTO a worker session DF (target = worker_df,
        // enforced by the planner). Same generic path as a worker-target Copy.
        val tgt = plan.target ?: return Either.Left(CharonError.IllegalTargetForRpc(plan.rpc, plan.source.kind()))
        val started = System.nanoTime()
        val result = genericMove(plan, plan.source, tgt)
        recordMetrics(plan.rpc, plan.source.kind(), tgt.kind(), resultLabel(result), started)
        return result
    }

    override fun evict(plan: Plan): Either<CharonError, EvictResult> {
        val loc = plan.source
        return when {
            loc.hasSeaweed() -> SeaweedEndpoint(s3Client, memory.allocator).evict(loc.seaweed)
            loc.hasRedis() -> Either.Right(redis.evict(loc.redis))
            loc.hasWorkerDf() ->
                when (val g = workerGatewayFor(loc)) {
                    is Either.Left -> g
                    is Either.Right ->
                        try {
                            Either.Right(g.value.evict(loc.workerDf.sessionId, loc.workerDf.dfName))
                        } catch (e: WorkerOpUnsupportedException) {
                            Either.Left(CharonError.WorkerOpUnsupported(e.engine.name, e.op, e.detail))
                        }
                }
            else -> Either.Left(CharonError.NotYetImplemented(plan.rpc))
        }
    }

    override fun describe(plan: Plan): Either<CharonError, DescribeResult> {
        val loc = plan.source
        return when {
            loc.hasSeaweed() -> SeaweedEndpoint(s3Client, memory.allocator).describe(loc.seaweed)
            loc.hasRedis() -> Either.Right(redis.describe(loc.redis))
            loc.hasDbTable() -> describeDbTable(loc.dbTable)
            loc.hasWorkerDf() ->
                when (val g = workerGatewayFor(loc)) {
                    is Either.Left -> g
                    is Either.Right ->
                        Either.Right(g.value.describe(loc.workerDf.sessionId, loc.workerDf.dfName, memory.allocator))
                }
            else -> Either.Left(CharonError.NotYetImplemented(plan.rpc))
        }
    }

    private fun describeDbTable(db: DbTable): Either<CharonError, DescribeResult> {
        val reg = connectionRegistry ?: return Either.Left(CharonError.UnknownConnectionId(db.connectionId))
        val reader = dbReader ?: return Either.Left(CharonError.EndpointUnavailable("db provider not configured"))
        return when (val auth = reg.authorize(db.connectionId, DbOp.READ, db.schema)) {
            is Either.Left -> auth
            is Either.Right ->
                try {
                    Either.Right(reader.describe(auth.value, db.schema, db.table))
                } catch (e: InvalidIdentifierException) {
                    Either.Left(CharonError.InvalidIdentifier(e.detail))
                } catch (e: SQLException) {
                    Either.Left(CharonError.EndpointUnavailable("${db.connectionId}: ${e.message}"))
                }
        }
    }

    /**
     * The shared body for Materialize and Copy — both verbs pump bytes
     * through `ArrowPipe`; the only difference is the metric label
     * (`rpc=materialize` vs `rpc=copy`) for [architecture §8] observability.
     */
    private fun copyOrMaterialize(plan: Plan): Either<CharonError, MoveResult> {
        val src = plan.source
        val tgt =
            plan.target
                ?: return Either.Left(
                    CharonError.IllegalTargetForRpc(plan.rpc, src.kind()),
                )
        val started = System.nanoTime()
        return when {
            src.hasSeaweed() && tgt.hasSeaweed() -> {
                val srcBlob = src.seaweed
                val tgtBlob = tgt.seaweed
                // Same-location no-op: identical bucket + key.
                if (srcBlob.bucket == tgtBlob.bucket && srcBlob.key == tgtBlob.key) {
                    val result = sameBlob(tgt)
                    val label = if (result is Either.Right) "same_location" else resultLabel(result)
                    recordMetrics(plan.rpc, src.kind(), tgt.kind(), label, started)
                    result
                } else {
                    val result = genericMove(plan, src, tgt)
                    recordMetrics(plan.rpc, src.kind(), tgt.kind(), resultLabel(result), started)
                    result
                }
            }
            src.hasRedis() && tgt.hasRedis() -> {
                val srcEntry = src.redis
                val tgtEntry = tgt.redis
                if (srcEntry.key == tgtEntry.key) {
                    // Same-location no-op: PTTL + sidecar fingerprint
                    // readback (no I/O write). The pipe would do the
                    // same dance (PTTL + STRLEN) via Describe; for the
                    // move path we return a MoveResult with the sidecar
                    // fingerprint. The size is the current STRLEN.
                    val fp =
                        redisOps
                            .get(RedisEndpoint.keyOf(RedisEndpoint.fpKey(srcEntry.key)))
                            ?.toString(Charsets.UTF_8)
                            .orEmpty()
                    val size = redisOps.strlen(RedisEndpoint.keyOf(srcEntry.key))
                    Either.Right(
                        MoveResult
                            .newBuilder()
                            .setTarget(tgt)
                            .setSchemaFingerprint(fp)
                            .setSchemaJson("")
                            .setRowCount(-1L)
                            .setSizeBytes(size)
                            .setDurationMs(0)
                            .build()
                            .also { recordMetrics(plan.rpc, src.kind(), tgt.kind(), "same_location", started) },
                    )
                } else {
                    val result = genericMove(plan, src, tgt)
                    recordMetrics(plan.rpc, src.kind(), tgt.kind(), resultLabel(result), started)
                    result
                }
            }
            // Every other pair of places that a move knows.
            isMovable(src) && isMovable(tgt) -> {
                val result = genericMove(plan, src, tgt)
                recordMetrics(plan.rpc, src.kind(), tgt.kind(), resultLabel(result), started)
                result
            }
            else -> {
                recordMetrics(plan.rpc, src.kind(), tgt.kind(), "unimplemented", started)
                Either.Left(CharonError.NotYetImplemented(plan.rpc))
            }
        }
    }

    /** The answer to a move of an object onto itself: nothing is written, but the object must be there. */
    private fun sameBlob(place: Location): Either<CharonError, MoveResult> {
        val blob = place.seaweed
        val there =
            when (val described = SeaweedEndpoint(s3Client, memory.allocator).describe(blob)) {
                is Either.Left -> return described
                is Either.Right -> described.value
            }
        if (!there.exists) {
            return Either.Left(CharonError.SourceNotFound(LocationKind.SEAWEED, "${blob.bucket}/${blob.key}"))
        }
        return Either.Right(
            MoveResult
                .newBuilder()
                .setTarget(place)
                .setSchemaFingerprint(there.schemaFingerprint)
                .setSchemaJson("")
                .setRowCount(-1L)
                .setSizeBytes(there.sizeBytes)
                .setDurationMs(0)
                .build(),
        )
    }

    private fun isMovable(loc: Location): Boolean =
        loc.hasSeaweed() || loc.hasRedis() || loc.hasDbTable() || loc.hasWorkerDf()

    /**
     * The move path of all pairs. Builds the
     * source + target endpoints (allow-list enforced *before* any I/O), pumps
     * through [ArrowPipe], and maps the typed DB exceptions
     * ([UnmappableTypeException] → `FAILED_PRECONDITION`,
     * [DbWritePreconditionException] → `FAILED_PRECONDITION`, `SQLException` →
     * `UNAVAILABLE`). No partial write: the writer runs one transaction and
     * [ArrowPipe] calls `discard` (ROLLBACK) on any fault.
     */
    private fun genericMove(
        plan: Plan,
        src: Location,
        tgt: Location,
    ): Either<CharonError, MoveResult> {
        var answer: Either<CharonError, MoveResult>? = null

        fun once(prepare: (MoveMemory.Share) -> Unit = {}) =
            memory.open().use { share ->
                try {
                    prepare(share)
                    moveWith(share, plan, src, tgt).also { answer = it }
                } finally {
                    if (log.isDebugEnabled) {
                        log.debug(
                            "{} from {} to {}: {}",
                            plan.rpc,
                            src.kind(),
                            tgt.kind(),
                            share.times(),
                        )
                    }
                }
            }
        return try {
            try {
                once()
            } catch (e: Exception) {
                if (answer != null || !startsAgain(e, src, tgt)) throw e
                // Its rows and its connection are given back, and nothing was written. Once only: this time it has
                // all its room before it reads. The table is read anew, so the move is this second read alone.
                log.info("a large table is read again from the start, when there is room for it")
                once { it.reserveOutside(outsideFor(capOf(plan, tgt))) }
            }
        } catch (e: Throwable) {
            // Failed while the memory was given back: what became of the data is known already.
            answer?.let { return it }
            if (!isOutOfMemory(e)) throw e
            log.warn("no memory for a ${plan.rpc} from ${src.kind()} to ${tgt.kind()}: $e")
            // Rows that are too wide for the driver are so again the next time, whoever holds what.
            val othersHoldIt =
                e !is RowsTooWideException &&
                    (e is NoRoomException || memory.reservedBytes() > 0 || memory.heldBytes() > 0)
            Either.Left(CharonError.MemoryExhausted(othersHoldIt, e.message.orEmpty()))
        }
    }

    private fun capOf(
        plan: Plan,
        tgt: Location,
    ): Long = capFor(plan.options, if (tgt.hasRedis()) redisMaxValueBytes else maxMoveBytes)

    /** Only a table grows without telling its size before. Into another table the rows pass through in small parts. */
    private fun growsUnseen(
        src: Location,
        tgt: Location,
    ): Boolean = src.hasDbTable() && !tgt.hasDbTable()

    private fun startsAgain(
        e: Exception,
        src: Location,
        tgt: Location,
    ): Boolean =
        growsUnseen(src, tgt) &&
            generateSequence<Throwable>(e) { it.cause }
                .take(10)
                .any { it is OutgrownException || it is OutOfMemoryException }

    /** The batches of a value of [size] bytes as the pool stores them, or the value while it goes to Redis. */
    private fun outsideFor(size: Long): Long = size + size / 8 + OUTSIDE_EXTRA_BYTES

    /** Takes the room that the move will need, as far as the source can tell, before anything is read. */
    private fun reserve(
        share: MoveMemory.Share,
        source: Source,
        src: Location,
        tgt: Location,
        cap: Long,
    ) {
        if (src.hasWorkerDf()) {
            // Its size is not known, and its messages lie on the heap. Enough for a small frame, before it is read;
            // a larger one asks for more as it comes in.
            share.reserve(minOf(FRAME_START_BYTES, 2 * cap))
            return
        }
        val size = source.size() ?: return
        // Nothing there: that is the answer, however full the memory is.
        if (size == 0L) return
        // Outside the heap first, always: who waits for room on the heap then has all it needs beside it. Small values
        // have room of their own there, or each would wait behind every large move that waits.
        val value = minOf(size, cap)
        val outside = outsideFor(value)
        if (outside > SMALL_MOVE_BYTES) {
            share.reserveOutside(outside)
        } else {
            share.reserveSmall(if (value > TINY_VALUE_BYTES) outside else value + value / 8)
        }
        // A table gets its rows in small parts. For the others the value is built once more, about as large.
        val finished = if (tgt.hasDbTable()) 0 else minOf(size + size / 64 + 4096, cap)
        // The value read from Redis is let go before the finished one is built.
        share.reserve(maxOf(if (src.hasRedis()) size else 0, finished))
    }

    private fun moveWith(
        share: MoveMemory.Share,
        plan: Plan,
        src: Location,
        tgt: Location,
    ): Either<CharonError, MoveResult> {
        val cap = capOf(plan, tgt)
        val source =
            when (val s = buildSource(src, plan.options.chunkRows, cap, share)) {
                is Either.Left -> return s
                is Either.Right -> s.value
            }
        val target =
            when (val t = buildTarget(tgt, plan.options, share)) {
                is Either.Left -> return t
                is Either.Right ->
                    if (growsUnseen(src, tgt)) GrowingTable(t.value, share, outsideFor(cap)) else t.value
            }
        try {
            // Before any room is taken: a move that waits for a silent Redis would keep it from the others.
            if (src.hasRedis() || tgt.hasRedis()) redisOps.checkAnswers()
            reserve(share, source, src, tgt, cap)
        } catch (e: Exception) {
            if (isOutOfMemory(e)) throw e
            return Either.Left(CharonError.EndpointUnavailable(source.ref() + ": " + e.message))
        }
        return try {
            pipeWithOptions(plan, src, tgt, source, target)
        } catch (e: InvalidIdentifierException) {
            Either.Left(CharonError.InvalidIdentifier(e.detail))
        } catch (e: UnmappableTypeException) {
            Either.Left(CharonError.UnmappableType(e.column, e.detail))
        } catch (e: DbWritePreconditionException) {
            Either.Left(CharonError.DbWritePrecondition(e.schemaName, e.table, e.detail))
        } catch (e: WorkerOpUnsupportedException) {
            Either.Left(CharonError.WorkerOpUnsupported(e.engine.name, e.op, e.detail))
        } catch (e: WorkerDfNotFoundException) {
            Either.Left(CharonError.SourceNotFound(LocationKind.WORKER_DF, e.ref))
        } catch (e: SQLException) {
            // A driver can wrap an error of its own thread.
            if (isOutOfMemory(e)) throw e
            Either.Left(CharonError.EndpointUnavailable("db: ${e.message}"))
        } catch (e: io.grpc.StatusException) {
            Either.Left(mapGrpcStatus(e.status))
        } catch (e: io.grpc.StatusRuntimeException) {
            Either.Left(mapGrpcStatus(e.status))
        }
    }

    /** Map a worker gRPC status to a typed [CharonError]: a worker
     *  `RESOURCE_EXHAUSTED` (e.g. `workspace_cap_exceeded`) → [CharonError.WorkerResourceExhausted];
     *  `NOT_FOUND` → [CharonError.SourceNotFound]; else [CharonError.EndpointUnavailable]. */
    private fun mapGrpcStatus(status: io.grpc.Status): CharonError =
        when (status.code) {
            io.grpc.Status.Code.RESOURCE_EXHAUSTED ->
                CharonError.WorkerResourceExhausted(status.description ?: "worker resource limit reached")
            io.grpc.Status.Code.NOT_FOUND ->
                CharonError.SourceNotFound(
                    LocationKind.WORKER_DF,
                    status.description ?: "",
                )
            else -> CharonError.EndpointUnavailable("worker: ${status.code} ${status.description ?: ""}")
        }

    /** Resolve the worker gateway for a `worker_df` location's engine. */
    private fun workerGatewayFor(loc: Location): Either<CharonError, WorkerGateway> {
        val factory =
            workerGatewayFactory
                ?: return Either.Left(CharonError.WorkerEngineUnavailable(loc.workerDf.workerKind.name))
        return factory.forKind(loc.workerDf.workerKind)?.let { Either.Right(it) }
            ?: Either.Left(CharonError.WorkerEngineUnavailable(loc.workerDf.workerKind.name))
    }

    /** Build a [Source] for a location (DB source enforces READ allow-list). */
    private fun buildSource(
        loc: Location,
        chunkRows: Int,
        cap: Long,
        share: MoveMemory.Share,
    ): Either<CharonError, Source> =
        when {
            loc.hasSeaweed() ->
                Either.Right(SeaweedEndpoint(s3Client, share.allocator).apply { setLocation(loc.seaweed) })
            loc.hasRedis() ->
                Either.Right(
                    RedisEndpoint(
                        redisOps,
                        redisMaxValueBytes,
                        redisDefaultTtlSeconds,
                        share.allocator,
                        line = memory.line,
                    ).apply { setLocation(loc.redis) },
                )
            loc.hasDbTable() -> {
                val db = loc.dbTable
                val reg = connectionRegistry ?: return Either.Left(CharonError.UnknownConnectionId(db.connectionId))
                val reader =
                    dbReader ?: return Either.Left(CharonError.EndpointUnavailable("db provider not configured"))
                when (val auth = reg.authorize(db.connectionId, DbOp.READ, db.schema)) {
                    is Either.Left -> auth
                    is Either.Right -> {
                        val rows = batchRows(chunkRows)
                        Either.Right(reader.source(auth.value, db.schema, db.table, rows, share.allocator))
                    }
                }
            }
            loc.hasWorkerDf() ->
                when (val g = workerGatewayFor(loc)) {
                    is Either.Left -> g
                    is Either.Right ->
                        Either.Right(
                            WorkerEndpoint(
                                g.value,
                                loc.workerDf.sessionId,
                                loc.workerDf.dfName,
                                parentAllocator = share.allocator,
                                maxBytes = cap,
                                // The messages, and the one stream that is made of them.
                                reserveSource = { share.reserve(2 * it) },
                            ),
                        )
                }
            else -> Either.Left(CharonError.NotYetImplemented(MoveRpc.COPY))
        }

    /**
     * The rows of one batch read from a table. Every batch takes at least 32 kB for each column, so very small batches
     * need far more memory than their rows.
     */
    private fun batchRows(asked: Int): Int {
        if (asked <= 0) return 65536
        if (asked < minChunkRows) {
            log.info("chunk_rows {} was asked for, {} is used: the smallest batch of this charon", asked, minChunkRows)
        }
        return maxOf(asked, minChunkRows)
    }

    /** Build a [Target] for a location (DB target enforces WRITE allow-list +
     *  carries the `db_write_mode` from the request). */
    private fun buildTarget(
        loc: Location,
        options: org.tatrman.transfer.v1.MoveOptions,
        share: MoveMemory.Share,
    ): Either<CharonError, Target> =
        when {
            loc.hasSeaweed() ->
                Either.Right(seaweedTarget(loc.seaweed, options, share))
            loc.hasRedis() ->
                Either.Right(redisTarget(loc.redis, options, share))
            loc.hasDbTable() -> {
                val db = loc.dbTable
                val reg = connectionRegistry ?: return Either.Left(CharonError.UnknownConnectionId(db.connectionId))
                val writer =
                    dbWriter ?: return Either.Left(CharonError.EndpointUnavailable("db provider not configured"))
                when (val auth = reg.authorize(db.connectionId, DbOp.WRITE, db.schema)) {
                    is Either.Left -> auth
                    is Either.Right ->
                        Either.Right(writer.target(auth.value, db.schema, db.table, options.dbWriteMode))
                }
            }
            loc.hasWorkerDf() ->
                when (val g = workerGatewayFor(loc)) {
                    is Either.Left -> g
                    is Either.Right ->
                        Either.Right(
                            WorkerEndpoint(
                                g.value,
                                loc.workerDf.sessionId,
                                loc.workerDf.dfName,
                                expectedFingerprint = options.expectedSchemaFingerprint.takeIf { it.isNotEmpty() },
                                parentAllocator = share.allocator,
                                maxBytes = capFor(options, maxMoveBytes),
                                reserveFinished = share::reserve,
                            ),
                        )
                }
            else -> Either.Left(CharonError.NotYetImplemented(MoveRpc.COPY))
        }

    /** The cap of a move: a request can only lower the server's (`MoveOptions.max_bytes`). */
    private fun capFor(
        options: org.tatrman.transfer.v1.MoveOptions,
        serverCap: Long,
    ): Long = if (options.maxBytes > 0) minOf(options.maxBytes, serverCap) else serverCap

    private fun redisTarget(
        loc: org.tatrman.transfer.v1.RedisEntry,
        options: org.tatrman.transfer.v1.MoveOptions,
        share: MoveMemory.Share,
    ): RedisEndpoint =
        RedisEndpoint(
            redisOps,
            capFor(options, redisMaxValueBytes),
            redisDefaultTtlSeconds,
            share.allocator,
            share::reserve,
            memory.line,
        ).apply { setLocation(loc) }

    private fun seaweedTarget(
        loc: org.tatrman.transfer.v1.SeaweedBlob,
        options: org.tatrman.transfer.v1.MoveOptions,
        share: MoveMemory.Share,
    ): SeaweedEndpoint =
        SeaweedEndpoint(s3Client, share.allocator, capFor(options, maxMoveBytes), share::reserve)
            .apply { setLocation(loc) }

    private fun pipeWithOptions(
        plan: Plan,
        src: org.tatrman.transfer.v1.Location,
        tgt: org.tatrman.transfer.v1.Location,
        source: org.tatrman.charon.core.Source,
        target: org.tatrman.charon.core.Target,
    ): Either<CharonError, MoveResult> {
        val serverCap = if (tgt.hasRedis()) redisMaxValueBytes else maxMoveBytes
        val options =
            PipeOptions(
                chunkRows = plan.options.chunkRows.takeIf { it > 0 } ?: 65536,
                maxBytes = capFor(plan.options, serverCap),
                serverCap = capFor(plan.options, serverCap) == serverCap,
                expectedSchemaFingerprint =
                    plan.options.expectedSchemaFingerprint.takeIf { it.isNotEmpty() },
            )
        val result = ArrowPipe.pipe(plan.rpc, source, target, src, tgt, options)
        // Dedicated fingerprint-drift counter (architecture §8 / Stage 3.2 T5) —
        // the signal Pythia's PD-5 drift detection is the consumer of. The move
        // counter labels result=error generally; this isolates the drift case.
        if (result is Either.Left && result.value is CharonError.FingerprintMismatch) {
            Counter
                .builder("charon_fingerprint_mismatch_total")
                .tags("source", src.kind().name.lowercase(), "target", tgt.kind().name.lowercase())
                .register(registry)
                .increment()
        }
        return result
    }

    private fun resultLabel(result: Either<CharonError, MoveResult>): String =
        when (result) {
            is Either.Right -> "ok"
            is Either.Left -> "error"
        }

    /** The move has its answer by now, and the rows may be committed: a metric that fails must not replace it. */
    private fun recordMetrics(
        rpc: MoveRpc,
        source: LocationKind,
        target: LocationKind,
        outcome: String,
        startedAt: Long,
    ) {
        try {
            val tags =
                arrayOf(
                    "rpc",
                    rpc.name.lowercase(),
                    "source",
                    source.name.lowercase(),
                    "target",
                    target.name.lowercase(),
                    "result",
                    outcome,
                )
            Counter
                .builder("charon_moves_total")
                .tags(*tags)
                .register(registry)
                .increment()
            Timer
                .builder("charon_move_duration_ms")
                .tags("rpc", rpc.name.lowercase(), "source", source.name.lowercase(), "target", target.name.lowercase())
                .publishPercentileHistogram()
                .register(registry)
                .record(java.time.Duration.ofNanos(System.nanoTime() - startedAt))
        } catch (e: Throwable) {
            log.warn("the metrics of a {} could not be recorded: {}", rpc, e.toString())
        }
    }
}
