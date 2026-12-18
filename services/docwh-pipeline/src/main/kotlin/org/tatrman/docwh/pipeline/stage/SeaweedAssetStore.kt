// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.stage

import org.tatrman.docwh.pipeline.catalog.AssetStage
import org.tatrman.docwh.pipeline.catalog.RegisterAssetService
import org.tatrman.docwh.pipeline.kinds.AssetBytes
import software.amazon.awssdk.core.ResponseBytes
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.GetObjectResponse
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.PutObjectRequest

/**
 * Raw-asset landing on SeaweedFS via the S3 SDK (`data-seaweedfs:8333`,
 * reusing the Seaweed infra Charon uses, not the Charon service).
 * The stage is immutable raw truth (Karpathy's "raw sources").
 *
 * Key scheme is content-addressed: `{sourceFeed}/{assetId}-{sha256[0:12]}-{originalName}` — feed
 * partitions the bucket, the assetId names the document version, the content hash keeps two registrations of one
 * version with different bytes on different keys (the bytes are staged before the catalogue decides which of them
 * wins, so with one key the loser's put could land last and the winner's row would read the loser's bytes);
 * the original name aids eyeballing. The loser's object is an orphan no catalogue row names: the
 * The artefact sweep collects it. The bucket (`docwh-stage`) is created on first use.
 *
 * `RegisterAsset` v2 stages through it ([AssetStage]; a `content_ref` must be a key here) and `split`
 * reads the bytes back ([AssetBytes]).
 */
class SeaweedAssetStore(
    private val s3: S3Client,
    private val bucket: String,
) : StageStore {
    fun keyFor(
        sourceFeed: String,
        assetId: String,
        content: ByteArray,
        originalName: String,
    ): String = "${sourceFeed.trim('/')}/$assetId-${RegisterAssetService.sha256Hex(content).take(12)}-$originalName"

    /** Stage raw bytes; returns the `asset_ref` (the S3 key). */
    override fun put(
        sourceFeed: String,
        assetId: String,
        originalName: String,
        mimeType: String,
        content: ByteArray,
    ): String {
        val key = keyFor(sourceFeed, assetId, content, originalName)
        s3.putObject(
            PutObjectRequest
                .builder()
                .bucket(bucket)
                .key(key)
                .contentType(mimeType)
                .build(),
            RequestBody.fromBytes(content),
        )
        return key
    }

    override fun find(assetRef: String): ByteArray? =
        try {
            get(assetRef)
        } catch (e: NoSuchKeyException) {
            null
        }

    override fun get(assetRef: String): ByteArray {
        val resp: ResponseBytes<GetObjectResponse> =
            s3.getObjectAsBytes(
                GetObjectRequest
                    .builder()
                    .bucket(bucket)
                    .key(assetRef)
                    .build(),
            )
        return resp.asByteArray()
    }

    /**
     * SC K-1: the object as a stream — its length and the stage's ETag come with the response headers, so nothing is
     * buffered here; null when there is no such key. A stream dropped unread is aborted, not drained.
     */
    override fun open(assetRef: String): StageObject? {
        val resp =
            try {
                s3.getObject(
                    GetObjectRequest
                        .builder()
                        .bucket(bucket)
                        .key(assetRef)
                        .build(),
                )
            } catch (e: NoSuchKeyException) {
                return null
            }
        val head = resp.response()
        return StageObject(resp, head.contentLength(), strongTag(head.eTag(), assetRef)) { resp.abort() }
    }

    companion object {
        /**
         * The stage's own tag, quoted, when it gave one (S3's single-part ETag is the content MD5: strong); otherwise one
         * made from the key — the key is content-addressed (`…-{sha256[0:12]}-…`), so it is as immutable as the bytes.
         */
        internal fun strongTag(
            etag: String?,
            assetRef: String,
        ): String {
            val t = etag?.trim().orEmpty().removePrefix("W/")
            if (t.isNotEmpty()) return if (t.startsWith('"') && t.endsWith('"') && t.length >= 2) t else "\"$t\""
            return "\"${RegisterAssetService.sha256Hex(assetRef.toByteArray()).take(32)}\""
        }
    }
}
