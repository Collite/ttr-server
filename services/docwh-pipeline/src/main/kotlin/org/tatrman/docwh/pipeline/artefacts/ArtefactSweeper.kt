// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.artefacts

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.state.ProcessingState
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import java.time.Clock
import java.time.Duration

/** Where run artefacts go cold: SeaweedFS (S3) `docwh-artefacts/<run id>.json`. */
interface ColdArtefacts {
    val bucket: String

    fun put(
        key: String,
        json: String,
    )

    fun get(key: String): String?
}

class S3ColdArtefacts(
    private val s3: S3Client,
    override val bucket: String,
) : ColdArtefacts {
    override fun put(
        key: String,
        json: String,
    ) {
        s3.putObject(
            PutObjectRequest
                .builder()
                .bucket(bucket)
                .key(key)
                .contentType("application/json")
                .build(),
            RequestBody.fromString(json),
        )
    }

    override fun get(key: String): String? =
        try {
            s3
                .getObjectAsBytes(
                    GetObjectRequest
                        .builder()
                        .bucket(bucket)
                        .key(key)
                        .build(),
                ).asUtf8String()
        } catch (e: NoSuchKeyException) {
            null
        }
}

/**
 * The artefacts' hot/cold life (`docwh.pipeline.artefacts.{hot-days, cold-bucket}`):
 * a row of `run_artefacts` older than [hotDays] is copied to [cold] as `<run id>.json`, the run's `artefact_ref`
 * rewritten to `s3://<bucket>/<run id>.json`, and the hot row deleted — the copy first, so a crash leaves the hot row to
 * be swept again (the put overwrites). [read] answers a run's artefact from either. Daily ([start]).
 */
class ArtefactSweeper(
    private val state: ProcessingState,
    private val cold: ColdArtefacts,
    private val hotDays: Long = DEFAULT_HOT_DAYS,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(ArtefactSweeper::class.java)

    /** One pass of up to [limit] artefacts; answers how many went cold. */
    fun sweepOnce(limit: Int = BATCH): Int {
        val before = clock.instant().minus(Duration.ofDays(hotDays))
        val ids = state.tx { artefactsBefore(before, limit) }
        var moved = 0
        for (id in ids) {
            val json = state.tx { artefact(id) } ?: continue
            cold.put(key(id), json)
            state.tx {
                run(id)?.let { putRun(it.copy(artefactRef = coldRef(id))) }
                deleteArtefact(id)
            }
            moved++
        }
        if (moved > 0) log.info("{} run artefacts older than {} days moved to s3://{}", moved, hotDays, cold.bucket)
        return moved
    }

    /** The artefact of [runId], hot or cold; null when neither holds it. */
    fun read(runId: String): String? = state.tx { artefact(runId) } ?: cold.get(key(runId))

    fun start(scope: CoroutineScope): Job =
        scope.launch {
            while (isActive) {
                try {
                    while (sweepOnce() == BATCH) Unit
                } catch (e: Exception) {
                    log.error("artefact sweep failed: {}", e.message, e)
                }
                delay(Duration.ofDays(1).toMillis())
            }
        }

    private fun key(runId: String) = "$runId.json"

    private fun coldRef(runId: String) = "s3://${cold.bucket}/${key(runId)}"

    companion object {
        const val DEFAULT_HOT_DAYS = 14L
        const val DEFAULT_BUCKET = "docwh-artefacts"
        private const val BATCH = 500
    }
}
