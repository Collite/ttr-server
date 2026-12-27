// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import org.tatrman.charon.core.CommitUnknownException
import org.tatrman.charon.core.LocationKind
import org.tatrman.charon.core.Source
import org.tatrman.charon.core.Target
import org.tatrman.charon.core.WorkerGateway
import org.tatrman.charon.core.WorkerOpUnsupportedException
import org.tatrman.charon.core.WriteRefusedException
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import org.apache.arrow.memory.BufferAllocator
import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.ipc.ArrowReader
import org.apache.arrow.vector.types.pojo.Schema
import org.tatrman.transfer.v1.WorkerKind
import java.util.UUID

/**
 * The worker-DF endpoint (charon/plan.md §5 Stage 3.1). A thin Source/Target
 * adapter over a [WorkerGateway] — the engine-specific gRPC lives in the
 * gateway; this class does the Arrow plumbing the pipe needs.
 *
 * As a **Target** (the `Stage` RPC): buffers each batch into an owned
 * `VectorSchemaRoot` (review-006 R1.2 — the reader reuses its root, so a stored
 * reference would lose data), then on [commit] stages the lot into the session
 * DataFrame via [WorkerGateway.stageIn].
 *
 * As a **Source** (worker → X moves): [open] returns the gateway's streaming
 * scan-out reader.
 */
class WorkerEndpoint(
    private val gateway: WorkerGateway,
    private val sessionId: String,
    private val dfName: String,
    private val expectedFingerprint: String? = null,
    parentAllocator: BufferAllocator? = null,
    /** The most that may be sent to the worker, or read from it. */
    private val maxBytes: Long = Long.MAX_VALUE,
    private val reserveSource: (Long) -> Unit = {},
    private val reserveFinished: (Long) -> Unit = {},
) : Source,
    Target {
    private val parentAllocator: BufferAllocator =
        parentAllocator ?: org.apache.arrow.memory
            .RootAllocator()

    // --- Source (scan-out) ---

    override fun open(): ArrowReader? = gateway.scanOut(sessionId, dfName, parentAllocator, maxBytes, reserveSource)

    override fun kind(): LocationKind = LocationKind.WORKER_DF

    override fun ref(): String = "${gateway.kind()}:$sessionId/$dfName"

    // --- Target (stage-in, three-phase) ---

    override fun begin(schema: Schema): Any =
        WorkerWriteReceipt(
            schema = schema,
            allocator = parentAllocator.newChildAllocator("worker-stage-${UUID.randomUUID()}", 0, Long.MAX_VALUE),
        )

    override fun writeBatch(
        receipt: Any,
        root: VectorSchemaRoot,
    ) {
        if (root.rowCount == 0) return
        val r = receipt as WorkerWriteReceipt
        val owned = VectorSchemaRoot.create(r.schema, r.allocator)
        try {
            for (i in 0 until r.schema.fields.size) {
                val dst = owned.getVector(i)
                dst.reAlloc()
                root.getVector(i).makeTransferPair(dst).transfer()
            }
            owned.rowCount = root.rowCount
            r.pendingBatches.add(owned)
        } catch (e: Throwable) {
            owned.close()
            throw e
        }
    }

    override fun commit(receipt: Any): Any {
        val r = receipt as WorkerWriteReceipt
        try {
            val rows =
                gateway.stageIn(
                    sessionId,
                    dfName,
                    r.schema,
                    r.pendingBatches,
                    expectedFingerprint,
                    maxBytes,
                    reserveFinished,
                )
            return WorkerCommitReceipt(ref = "${gateway.kind()}:$sessionId/$dfName", rows = rows)
        } finally {
            r.closeAll()
            r.allocator.close()
        }
    }

    override fun discard(receipt: Any) {
        val r = receipt as? WorkerWriteReceipt ?: return
        r.closeAll()
        r.allocator.close()
    }
}

internal data class WorkerWriteReceipt(
    val schema: Schema,
    val allocator: org.apache.arrow.memory.BufferAllocator,
    val pendingBatches: MutableList<VectorSchemaRoot> = mutableListOf(),
) {
    fun closeAll() {
        pendingBatches.forEach { it.close() }
        pendingBatches.clear()
    }
}

internal data class WorkerCommitReceipt(
    val ref: String,
    val rows: Long,
)

/** Statuses with which a worker, or what stands before it, refuses a frame. */
private val STAGE_IN_REFUSALS =
    setOf(
        Status.Code.INVALID_ARGUMENT,
        Status.Code.FAILED_PRECONDITION,
        Status.Code.NOT_FOUND,
        Status.Code.PERMISSION_DENIED,
        Status.Code.UNAUTHENTICATED,
    )

/**
 * What a failed stage-in of [target] means. A worker stores a frame only after it has read the whole stream, so before
 * [handedOver] nothing can be stored, and [e] stays what it is. After that only a refusal by name proves it.
 */
internal fun stageInFailure(
    e: Throwable,
    engine: WorkerKind,
    target: String,
    handedOver: Boolean,
): Throwable {
    val status = (e as? StatusException)?.status ?: (e as? StatusRuntimeException)?.status
    return when (status?.code) {
        in STAGE_IN_REFUSALS -> WriteRefusedException(target, e)
        Status.Code.UNIMPLEMENTED -> WorkerOpUnsupportedException(engine, "stage-in", status.description.orEmpty())
        // The worker's workspace is full; the executor has a code of its own for it.
        Status.Code.RESOURCE_EXHAUSTED -> e
        else -> if (handedOver) CommitUnknownException(target, e) else e
    }
}
