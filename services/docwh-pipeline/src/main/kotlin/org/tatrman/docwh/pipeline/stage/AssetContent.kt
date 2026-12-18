// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.stage

import java.io.Closeable
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One staged object opened for reading: its bytes as a [stream], their [length] and the stage's
 * strong [etag] (quoted; assets are immutable, so the tag never changes under a key). [close] after reading it whole;
 * [abort] when it is dropped unread — a 304, a client gone mid-copy — so the stage connection is not drained for bytes
 * nobody wants.
 */
class StageObject(
    val stream: InputStream,
    val length: Long,
    val etag: String,
    private val onAbort: () -> Unit = {},
) : Closeable {
    private val released = AtomicBoolean()

    /** Idempotent, and a no-op after [close]: whichever release comes first is the one that runs. */
    fun abort() {
        if (!released.compareAndSet(false, true)) return
        try {
            onAbort()
        } finally {
            stream.close()
        }
    }

    /** Idempotent, and a no-op after [abort]. */
    override fun close() {
        if (released.compareAndSet(false, true)) stream.close()
    }
}

/** The stage as the asset-content door reads it: the object under an `asset_ref`, or null when there is none. */
fun interface AssetContent {
    fun open(assetRef: String): StageObject?
}
