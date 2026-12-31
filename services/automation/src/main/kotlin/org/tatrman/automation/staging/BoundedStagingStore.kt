// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.staging

import org.tatrman.automation.EndOfMemory
import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.RedisLoadingException
import org.slf4j.LoggerFactory
import software.amazon.awssdk.services.s3.model.S3Exception
import java.io.IOException

/** An output that cannot be staged, now or the next time: its step fails. [tooLarge]: by this service's own bound. */
class StagingRefused(
    message: String,
    cause: Throwable? = null,
    val tooLarge: Boolean = false,
) : Exception(message, cause) {
    /** With the store's own text: for the operator, never for a caller. */
    val whole: String get() = listOfNotNull(message, cause?.message).joinToString(": ")
}

/**
 * No output larger than [maxOutputBytes] is written. A write that the store answers with a refusal, as when it is full,
 * is a [StagingRefused] too, whose cause has the store's own text: that is not for a caller. A store that does not answer
 * is not one, and its step may be entered again.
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
            EndOfMemory.tell(e)
            log.warn("the store refuses {} bytes at {}", bytes.size, path, e)
            throw StagingRefused("the store refuses its ${bytes.size} bytes", e)
        }
    }

    /** Local storage has no connection to lose: whatever its disk answers is final. */
    private fun refusal(e: Exception) =
        e is S3Exception || e is IOException || (e is RedisCommandExecutionException && e !is RedisLoadingException)

    private companion object {
        val log = LoggerFactory.getLogger(BoundedStagingStore::class.java)
    }
}
