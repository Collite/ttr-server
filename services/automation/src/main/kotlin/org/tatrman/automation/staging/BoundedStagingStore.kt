// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.staging

import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.RedisLoadingException
import software.amazon.awssdk.services.s3.model.S3Exception
import java.io.IOException

/** An output that cannot be staged, now or the next time: its step fails. [tooLarge]: by this service's own bound. */
class StagingRefused(
    message: String,
    cause: Throwable? = null,
    val tooLarge: Boolean = false,
) : Exception(message, cause)

/**
 * No output larger than [maxOutputBytes] is written. A write that the store answers with a refusal, as when it is full,
 * is a [StagingRefused] too; a store that does not answer is not, and its step may be entered again.
 */
class BoundedStagingStore(
    private val store: StagingStore,
    private val maxOutputBytes: Long,
) : StagingStore by store {
    override fun putIfAbsent(
        path: String,
        bytes: ByteArray,
    ): Boolean {
        if (bytes.size > maxOutputBytes) {
            throw StagingRefused(
                "it has ${bytes.size} bytes, and at most $maxOutputBytes are allowed",
                tooLarge = true,
            )
        }
        return try {
            store.putIfAbsent(path, bytes)
        } catch (e: Exception) {
            if (!refusal(e)) throw e
            throw StagingRefused("the store refuses its ${bytes.size} bytes: ${e.message}", e)
        }
    }

    /** Local storage has no connection to lose: whatever its disk answers is final. */
    private fun refusal(e: Exception) =
        e is S3Exception || e is IOException || (e is RedisCommandExecutionException && e !is RedisLoadingException)
}
