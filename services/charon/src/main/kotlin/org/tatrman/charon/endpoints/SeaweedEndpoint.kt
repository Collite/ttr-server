// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import org.tatrman.charon.core.CharonError
import org.tatrman.charon.core.CommitUnknownException
import org.tatrman.charon.core.Either
import org.tatrman.charon.core.Integrity
import org.tatrman.charon.core.LocationKind
import org.tatrman.charon.core.Source
import org.tatrman.charon.core.Target
import org.tatrman.charon.core.ValueTooLargeException
import org.tatrman.charon.core.WriteRefusedException
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.ipc.ArrowStreamReader
import org.apache.arrow.vector.types.pojo.Schema
import org.slf4j.LoggerFactory
import org.tatrman.transfer.v1.DescribeResult
import org.tatrman.transfer.v1.EvictResult
import org.tatrman.transfer.v1.SeaweedBlob
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.CopyObjectRequest
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.HeadObjectRequest
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.S3Exception
import software.amazon.awssdk.services.s3.model.Tag
import software.amazon.awssdk.services.s3.model.Tagging
import software.amazon.awssdk.services.s3.model.TaggingDirective
import java.util.UUID

private val log = LoggerFactory.getLogger(SeaweedEndpoint::class.java)

/**
 * S3 endpoint for the SeaweedFS S3 gateway (charon/architecture.md §2).
 *
 * Atomic write strategy: **temp-key + copy + delete** (contracts §5
 * "no-partial-write" invariant; architecture §5 last paragraph). From the
 * consumer's perspective the move is atomic — until [commit] is called, the
 * real key never exists; on a mid-stream failure the temp key is the only
 * thing to clean up via [discard].
 *
 * Object metadata carries the `charon-schema-fp` (hex fingerprint) so
 * [describe] can return the schema fingerprint without re-parsing the bytes.
 */
class SeaweedEndpoint(
    private val client: S3Client,
    /** A parent allocator used by both [open] (the source's reader)
     *  and [begin] (the target's owned per-batch roots + the
     *  commit-time writer's destination). Both source and target
     *  of a move must share a root allocator (Arrow's
     *  `TransferPair` requirement). The default is a fresh
     *  `RootAllocator` per endpoint instance — production code
     *  wires the same parent to both endpoints in a move, and
     *  tests pass the same parent to the executor's source and
     *  target. */
    parentAllocator: org.apache.arrow.memory.BufferAllocator? = null,
    /** The most bytes that the finished object may have. A larger one is
     *  not sent ([ValueTooLargeException]). */
    private val maxObjectBytes: Long = Long.MAX_VALUE,
    /** Asked for room for the finished object before it is built. */
    private val reserveFinished: (Long) -> Unit = {},
) : Source,
    Target {
    private val parentAllocator: org.apache.arrow.memory.BufferAllocator =
        parentAllocator ?: org.apache.arrow.memory
            .RootAllocator()
    private var currentLocation: SeaweedBlob? = null

    // --- Source ---

    override fun open(): ArrowStreamReader? {
        val loc = currentLocation ?: error("open() called before setLocation")
        val req =
            GetObjectRequest
                .builder()
                .bucket(loc.bucket)
                .key(loc.key)
                .build()
        val resp =
            try {
                client.getObject(req)
            } catch (e: NoSuchKeyException) {
                return null
            }
        // The reader allocates under the shared parent allocator and
        // is closed by the pipe's `use {}`, which frees its buffers
        // back to the parent. We deliberately do NOT create a per-move
        // child here: a child object would have to be closed after the
        // reader, but the source has no discard hook, so it would leak
        // one allocator per move (review-006 R8.6). The parent is the
        // root the target's owned roots also live under, so
        // `TransferPair` still works.
        return try {
            ArrowStreamReader(StoredStream(resp, resp.response().contentLength()), parentAllocator)
        } catch (e: Throwable) {
            // If reader construction fails (OOM, etc.) the open S3 response
            // stream would otherwise leak — the pipe never gets a reader to
            // close via `use {}`.
            resp.close()
            throw e
        }
    }

    override fun size(): Long? =
        currentLocation?.let { loc ->
            try {
                client.headObject(headOf(loc)).contentLength()
            } catch (e: Exception) {
                // Whether the object is there, and why not, is the answer of [open].
                log.debug("the size of {} is not known: {}", ref(), e.message)
                null
            }
        }

    private fun headOf(loc: SeaweedBlob): HeadObjectRequest =
        HeadObjectRequest
            .builder()
            .bucket(loc.bucket)
            .key(loc.key)
            .build()

    override fun kind(): LocationKind = LocationKind.SEAWEED

    override fun ref(): String = currentLocation?.let { "${it.bucket}/${it.key}" } ?: "<unset>"

    // --- Target (three-phase write) ---

    override fun begin(schema: Schema): Any {
        val loc = currentLocation ?: error("begin() called before setLocation")
        // Atomic write strategy: **temp-key + copy + delete** (no
        // partial write — the real key only appears after a successful
        // `copyObject`; a mid-move failure deletes the temp key via
        // [discard]). review-006 R2: the earlier per-batch *multipart*
        // attempt produced a malformed Arrow stream (each part was a
        // self-contained schema+batch+EOS stream, so the concatenation
        // read back as zero batches). Per architecture §10, the P1 path
        // is a single-shot PUT of one coherent IPC stream; true
        // bounded-memory streaming is the Stage 1.4 hardening.
        return S3WriteReceipt(
            realBucket = loc.bucket,
            realKey = loc.key,
            tempKey = "${loc.key}.tmp.${UUID.randomUUID()}",
            schema = schema,
            retentionTag = loc.retentionTag,
            // Per-move child allocator (under the same parent
            // as the source's reader — so TransferPair
            // works). Closed by closeAll() at commit/discard.
            allocator =
                parentAllocator
                    .newChildAllocator("seaweed-write-${UUID.randomUUID()}", 0, Long.MAX_VALUE),
        )
    }

    override fun writeBatch(
        receipt: Any,
        root: VectorSchemaRoot,
    ) {
        // Materialise the batch into an owned `VectorSchemaRoot` so
        // the endpoint's buffered batches don't all point to the
        // reader's reused root (review-006 B1). The reader's
        // `loadNextBatch()` reloads the same root in place, so a
        // stored reference would have rowCount == 0 by the time
        // `commit()` runs. The fix is to deep-copy via
        // `TransferPair` into a fresh root per call. Memory is
        // O(total bytes) — review-006 R2 (multipart upload) replaces
        // this with a streaming path for >~100 MiB moves.
        if (root.rowCount == 0) return
        val r = receipt as S3WriteReceipt
        val owned =
            org.apache.arrow.vector.VectorSchemaRoot
                .create(r.schema, r.allocator)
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
        val r = receipt as S3WriteReceipt
        try {
            // One coherent Arrow IPC stream (schema + N record-batch
            // messages + a single EOS) — the only correct shape for a
            // reader. Memory is O(total bytes) at P1; Stage 1.4 replaces
            // this with a bounded-memory streamed upload.
            val bytes = finishedValue(r.schema, r.pendingBatches, maxObjectBytes, reserveFinished)
            r.closeAll()
            // Upload to the temp key with the schema fingerprint in
            // user-metadata; copy to the real key; delete the temp.
            try {
                client.putValue(
                    PutObjectRequest
                        .builder()
                        .bucket(r.realBucket)
                        .key(r.tempKey)
                        .contentType("application/vnd.apache.arrow.stream")
                        .metadata(mapOf(SCHEMA_FP_METADATA_KEY to r.fingerprint()))
                        .build(),
                    bytes,
                )
            } catch (e: S3Exception) {
                throw if (refuses(e)) WriteRefusedException(r.target(), e) else e
            }
            copyToRealKey(r)
            removeTemp(r)
        } finally {
            r.closeAll()
            r.allocator.close()
        }
        return CommitReceipt(key = "${r.realBucket}/${r.realKey}")
    }

    /**
     * The object appears with this copy, together with its retention tag (lifecycle rules in the GitOps repo act on it).
     * Once the copy is sent, only the store's refusal of the one and only try proves that nothing appears.
     */
    private fun copyToRealKey(r: S3WriteReceipt) {
        val copy =
            CopyObjectRequest
                .builder()
                .sourceBucket(r.realBucket)
                .sourceKey(r.tempKey)
                .destinationBucket(r.realBucket)
                .destinationKey(r.realKey)
        if (!r.retentionTag.isNullOrBlank()) {
            val retention =
                Tag
                    .builder()
                    .key("retention")
                    .value(r.retentionTag)
                    .build()
            copy.taggingDirective(TaggingDirective.REPLACE).tagging(Tagging.builder().tagSet(retention).build())
        }
        try {
            client.copyObject(copy.build())
        } catch (e: Throwable) {
            removeTemp(r)
            // The client repeats a copy without an answer. A refusal of the repeat says nothing about the first try.
            val onlyTry = e is S3Exception && e.numAttempts() == 1
            throw if (onlyTry && refuses(e)) {
                WriteRefusedException(r.target(), e)
            } else {
                CommitUnknownException(r.target(), e)
            }
        }
    }

    /** A clear no from the store. A timeout (408) and a throttled request (429) are none. */
    private fun refuses(e: Throwable): Boolean =
        e is S3Exception && e.statusCode() in 400..499 && e.statusCode() !in setOf(408, 429)

    /** Whatever happens to the temporary object, it does not change what became of the real one. */
    private fun removeTemp(r: S3WriteReceipt) {
        try {
            client.deleteObject(
                DeleteObjectRequest
                    .builder()
                    .bucket(r.realBucket)
                    .key(r.tempKey)
                    .build(),
            )
        } catch (e: Throwable) {
            log.warn("temporary object {} could not be removed: {}", r.tempKey, e.toString())
        }
    }

    override fun discard(receipt: Any) {
        val r = receipt as? S3WriteReceipt ?: return
        // First the memory: the call to the store can fail too.
        r.closeAll()
        r.allocator.close()
        // The real key only appears with the `copyObject` in [commit]. If the
        // temp was never written (failure before PUT), the delete is a
        // harmless no-op.
        removeTemp(r)
    }

    // --- Standalone ops ---

    /** `exists=false` only when the store has said so. A missing bucket looks the same to it as a missing object. */
    fun describe(blob: SeaweedBlob): Either<CharonError, DescribeResult> {
        currentLocation = blob
        val head =
            try {
                unlessGone { client.headObject(headOf(blob)) }
            } catch (e: SdkException) {
                return Either.Left(failure(e, "it is not known whether it exists"))
            }
        if (head == null) return Either.Right(DescribeResult.newBuilder().setExists(false).build())
        return Either.Right(
            DescribeResult
                .newBuilder()
                .setExists(true)
                .setSchemaFingerprint(head.metadata()?.get(SCHEMA_FP_METADATA_KEY).orEmpty())
                .setRowCount(-1L)
                .setRowCountExact(false)
                .setSizeBytes(head.contentLength())
                .build(),
        )
    }

    /** Idempotent: an object that is already gone is no error. One that the store did not delete is. */
    fun evict(blob: SeaweedBlob): Either<CharonError, EvictResult> {
        currentLocation = blob
        // A key ending in '/' is a run-scoped staging PREFIX (FQ-6) — evict every object under it. S3 has
        // no directories, so an exact-key delete of a '<prefix>/' would be a silent no-op; the run-scoped
        // reclaim MUST enumerate the prefix and delete each object. A plain key evicts the single object.
        return if (blob.key.endsWith("/")) evictPrefix(blob.bucket, blob.key) else evictObject(blob)
    }

    private fun evictObject(blob: SeaweedBlob): Either<CharonError, EvictResult> {
        val existed =
            try {
                unlessGone { client.headObject(headOf(blob)) } != null
            } catch (e: SdkException) {
                return Either.Left(failure(e, "it was not deleted"))
            }
        try {
            delete(blob.bucket, blob.key)
        } catch (e: SdkException) {
            return Either.Left(failure(e, if (refuses(e)) "it was not deleted" else "it may still be there"))
        }
        return evicted(existed)
    }

    /**
     * Evict every object under a run-scoped staging prefix (FQ-6). Lists the prefix (paginated) and deletes
     * each object; `existed` is true iff at least one object was found. Idempotent — re-evicting an
     * already-reclaimed prefix lists nothing and reports `existed=false`, and an object that is gone before its
     * turn counts as deleted. When the store refuses one object, the others are still deleted; when it fails, the
     * rest is left. Both are errors, and they say how many objects were deleted.
     */
    private fun evictPrefix(
        bucket: String,
        prefix: String,
    ): Either<CharonError, EvictResult> {
        var found = 0
        var deleted = 0
        var refusal: SdkException? = null
        var continuationToken: String? = null

        fun failed(
            e: SdkException,
            more: String = "",
        ) = Either.Left(failure(e, "$deleted of $found objects were deleted$more"))

        do {
            val builder = ListObjectsV2Request.builder().bucket(bucket).prefix(prefix)
            if (continuationToken != null) builder.continuationToken(continuationToken)
            val page =
                try {
                    unlessGone { client.listObjectsV2(builder.build()) } ?: break
                } catch (e: SdkException) {
                    if (found == 0) return Either.Left(failure(e, "nothing could be listed, nothing was deleted"))
                    return failed(e, ", and there may be more that could not be listed")
                }
            continuationToken = if (page.isTruncated == true) page.nextContinuationToken() else null
            found += page.contents().size
            for (obj in page.contents()) {
                try {
                    delete(bucket, obj.key())
                    deleted++
                } catch (e: SdkException) {
                    if (!refuses(e)) {
                        return failed(e, if (continuationToken == null) "" else ", and there are more")
                    }
                    refusal = e
                }
            }
        } while (continuationToken != null)
        return refusal?.let { failed(it) } ?: evicted(found > 0)
    }

    private fun evicted(existed: Boolean) = Either.Right(EvictResult.newBuilder().setExisted(existed).build())

    private fun delete(
        bucket: String,
        key: String,
    ) {
        unlessGone {
            client.deleteObject(
                DeleteObjectRequest
                    .builder()
                    .bucket(bucket)
                    .key(key)
                    .build(),
            )
        }
    }

    /** Null when the store says that there is no such thing. Any other failure is thrown. */
    private fun <T> unlessGone(call: () -> T): T? =
        try {
            call()
        } catch (e: S3Exception) {
            if (e is NoSuchKeyException || e.statusCode() == 404) null else throw e
        }

    private fun failure(
        e: SdkException,
        outcome: String,
    ): CharonError =
        if (refuses(e)) {
            CharonError.StoreRefused(ref(), outcome, e.message.orEmpty())
        } else {
            CharonError.EndpointUnavailable("${ref()}: ${e.message}", outcome)
        }

    fun setLocation(loc: SeaweedBlob) {
        currentLocation = loc
    }

    companion object {
        const val SCHEMA_FP_METADATA_KEY = "charon-schema-fp"
    }
}

/** Internal write-state — the receipt returned by [SeaweedEndpoint.begin]
 *  and threaded through `writeBatch` / `commit` / `discard`.
 *
 *  Atomic-write shape (temp-key + copy + delete): [begin] generates
 *  [tempKey]; [commit] serialises one coherent IPC stream, PUTs it to
 *  [tempKey], copies it to [realKey], deletes [tempKey]; [discard]
 *  deletes [tempKey] (the real key is never written until the copy).
 *
 *  The [allocator] is a per-move child of the endpoint's allocator;
 *  it backs the [pendingBatches] roots that [writeBatch] materialises
 *  from the reader's reused root (review-006 B1 / R1.2). [discard] and
 *  [commit]'s `finally` close every owned root + the allocator. */
internal data class S3WriteReceipt(
    val realBucket: String,
    val realKey: String,
    val tempKey: String,
    val schema: Schema,
    val retentionTag: String?,
    val allocator: org.apache.arrow.memory.BufferAllocator,
    val pendingBatches: MutableList<VectorSchemaRoot> = mutableListOf(),
) {
    fun fingerprint(): String = Integrity.fingerprint(schema)

    fun target(): String = "$realBucket/$realKey"

    fun closeAll() {
        pendingBatches.forEach { it.close() }
        pendingBatches.clear()
    }
}

internal data class CommitReceipt(
    val key: String,
)
