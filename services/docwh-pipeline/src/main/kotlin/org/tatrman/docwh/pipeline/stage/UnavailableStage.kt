// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.stage

import io.grpc.Status
import org.tatrman.docwh.pipeline.catalog.AssetRefusedException
import org.tatrman.docwh.pipeline.catalog.AssetStage
import org.tatrman.docwh.pipeline.kinds.AssetBytes

/**
 * The stage as `RegisterAsset` ([AssetStage]), `split` ([AssetBytes]) and the asset-content door ([AssetContent])
 * use it: [SeaweedAssetStore], or none.
 */
interface StageStore :
    AssetStage,
    AssetBytes,
    AssetContent

/**
 * The stage when its S3 client cannot be built — one Seaweed key without the other: every read and
 * write refuses `asset/stage-unavailable` (UNAVAILABLE) with [reason], and `/ready` is 503 with it. The pod stays up
 * rather than crash-looping with the reason in the previous container's log only; processing
 * does not start on it, so only RegisterAsset reaches it.
 */
class UnavailableStage(
    val reason: String,
) : StageStore {
    override fun put(
        sourceFeed: String,
        assetId: String,
        originalName: String,
        mimeType: String,
        content: ByteArray,
    ): String = refuse()

    override fun find(assetRef: String): ByteArray? = refuse()

    override fun get(assetRef: String): ByteArray = refuse()

    override fun open(assetRef: String): StageObject? = refuse()

    private fun refuse(): Nothing = throw AssetRefusedException(SLUG, Status.Code.UNAVAILABLE, reason)

    companion object {
        const val SLUG = "asset/stage-unavailable"
    }
}
