// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import org.tatrman.charon.core.ValueTooLargeException
import org.tatrman.charon.core.Integrity
import org.tatrman.charon.core.WorkerDfNotFoundException
import org.tatrman.charon.core.WorkerGateway
import org.tatrman.charon.core.isOutOfMemory
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.apache.arrow.memory.BufferAllocator
import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.ipc.ArrowReader
import org.apache.arrow.vector.types.pojo.Schema
import org.tatrman.metis.v1.ArrowChunk
import org.tatrman.metis.v1.DropRequest
import org.tatrman.metis.v1.ExportRequest
import org.tatrman.metis.v1.ImportHeader
import org.tatrman.metis.v1.MetisServiceGrpcKt
import org.tatrman.transfer.v1.DescribeResult
import org.tatrman.transfer.v1.EvictResult
import org.tatrman.transfer.v1.WorkerKind
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The METIS worker gateway (charon/plan.md §5 Stage 3.1 T7) over
 * `org.tatrman.metis.v1.MetisService`. METIS has the **full** workspace surface,
 * so every worker-DF op is real here:
 *
 *   - **stageIn** → `ImportDataFrame` (client-stream `ArrowChunk`; first chunk
 *     carries the `ImportHeader{session, df, expected_fingerprint?}`).
 *   - **scanOut** → `ExportDataFrame` (server-stream `ArrowChunk`).
 *   - **describe** → an `ExportDataFrame` schema probe (first chunk → fingerprint).
 *   - **evict** → `DropWorkspaceEntry`.
 *
 * This delivers the Charon side of **Pythia 4.2** ("Charon stages a handle →
 * Metis session DF"). The coroutine stub is bridged to Charon's synchronous
 * Source/Target contract with `runBlocking`.
 */
class MetisWorkerGateway(
    private val stub: MetisServiceGrpcKt.MetisServiceCoroutineStub,
) : WorkerGateway {
    override fun kind(): WorkerKind = WorkerKind.METIS

    override fun stageIn(
        sessionId: String,
        dfName: String,
        schema: Schema,
        batches: List<VectorSchemaRoot>,
        expectedFingerprint: String?,
        maxBytes: Long,
        reserve: (Long) -> Unit,
    ): Long {
        val handedOver = AtomicBoolean()
        // gRPC reports a stream that breaks off as cancelled; this is why it did.
        val brokeOff = AtomicReference<Throwable>()
        return try {
            val chunks: Flow<ArrowChunk> =
                flow {
                    val header =
                        ImportHeader
                            .newBuilder()
                            .setSessionId(sessionId)
                            .setDfName(dfName)
                            .apply { if (expectedFingerprint != null) expectedSchemaFingerprint = expectedFingerprint }
                            .build()
                    try {
                        WorkerArrowCodec.chunks(schema, batches, maxBytes, reserve).forEachIndexed { i, payload ->
                            val b = ArrowChunk.newBuilder().setIpcPayload(payload)
                            if (i == 0) b.header = header
                            emit(b.build())
                        }
                    } catch (e: Throwable) {
                        if (e is ValueTooLargeException || isOutOfMemory(e)) brokeOff.set(e)
                        throw e
                    }
                    handedOver.set(true)
                }
            runBlocking { stub.importDataFrame(chunks) }.rows
        } catch (e: Throwable) {
            throw brokeOff.get() ?: stageInFailure(e, kind(), "${kind()}:$sessionId/$dfName", handedOver.get())
        }
    }

    override fun scanOut(
        sessionId: String,
        dfName: String,
        alloc: BufferAllocator,
        maxBytes: Long,
        reserve: (Long) -> Unit,
    ): ArrowReader {
        val collected = WorkerArrowCodec.Collected(maxBytes, reserve)
        try {
            runBlocking {
                stub
                    .exportDataFrame(
                        ExportRequest
                            .newBuilder()
                            .setSessionId(sessionId)
                            .setDfName(dfName)
                            .build(),
                    ).collect { collected.add(it.ipcPayload) }
            }
        } catch (e: StatusException) {
            throw notFoundOrRethrow(e.status, "$sessionId/$dfName", e)
        } catch (e: StatusRuntimeException) {
            throw notFoundOrRethrow(e.status, "$sessionId/$dfName", e)
        }
        return WorkerArrowCodec.payloadsToReader(collected.chunks, alloc)
            ?: throw WorkerDfNotFoundException("$sessionId/$dfName")
    }

    override fun describe(
        sessionId: String,
        dfName: String,
        alloc: BufferAllocator,
    ): DescribeResult =
        try {
            val firstPayload =
                runBlocking {
                    stub
                        .exportDataFrame(
                            ExportRequest
                                .newBuilder()
                                .setSessionId(sessionId)
                                .setDfName(dfName)
                                .setChunkRows(1)
                                .build(),
                        ).first()
                        .ipcPayload
                        .toByteArray()
                }
            val schema = WorkerArrowCodec.schemaOf(firstPayload, alloc)
            DescribeResult
                .newBuilder()
                .setExists(true)
                .setSchemaFingerprint(Integrity.fingerprint(schema))
                .setSchemaJson(schema.toString())
                .setRowCount(-1L)
                .setRowCountExact(false)
                .setSizeBytes(-1L)
                .build()
        } catch (e: StatusException) {
            if (e.status.code == Status.Code.NOT_FOUND) {
                DescribeResult.newBuilder().setExists(false).build()
            } else {
                throw e
            }
        } catch (e: StatusRuntimeException) {
            if (e.status.code == Status.Code.NOT_FOUND) {
                DescribeResult.newBuilder().setExists(false).build()
            } else {
                throw e
            }
        } catch (e: NoSuchElementException) {
            // Empty export stream → treat as an existing-but-empty DF.
            DescribeResult.newBuilder().setExists(true).build()
        }

    override fun evict(
        sessionId: String,
        dfName: String,
    ): EvictResult {
        val result =
            runBlocking {
                stub.dropWorkspaceEntry(
                    DropRequest
                        .newBuilder()
                        .setSessionId(sessionId)
                        .setName(dfName)
                        .build(),
                )
            }
        return EvictResult.newBuilder().setExisted(result.existed).build()
    }

    private fun notFoundOrRethrow(
        status: Status,
        ref: String,
        cause: Throwable,
    ): Throwable = if (status.code == Status.Code.NOT_FOUND) WorkerDfNotFoundException(ref) else cause
}
