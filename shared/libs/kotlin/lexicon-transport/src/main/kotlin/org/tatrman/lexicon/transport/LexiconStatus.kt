// SPDX-License-Identifier: Apache-2.0
package org.tatrman.lexicon.transport

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.time.Instant

/** What the configured lexicon archives gave so far: `/status` `lexicon` of every reader. The first is the primary. */
data class LexiconStatus(
    val configured: List<String> = emptyList(),
    /** When the primary first loaded. A later failed read keeps the last good copy and does not take this back. */
    val loadedAt: Instant? = null,
    val served: List<String> = emptyList(),
    /** Further archives whose words are not served. */
    val skipped: List<Problem> = emptyList(),
    /** Archives the latest pass could not read: the primary, or a further one served from its last good copy. */
    val failing: List<Problem> = emptyList(),
) {
    data class Problem(
        val archive: String,
        val reason: String,
        val since: Instant,
    )

    val loaded: Boolean get() = loadedAt != null

    val state: String
        get() =
            when {
                configured.isEmpty() -> "not_configured"
                !loaded -> "not_loaded"
                skipped.isNotEmpty() -> "partial"
                else -> "loaded"
            }

    fun toJson(extra: JsonObjectBuilder.() -> Unit = {}): JsonObject =
        buildJsonObject {
            put("state", state)
            put("loaded_at", loadedAt?.toString() ?: "")
            put("archives_configured", configured.size)
            put("archives_served", served.size)
            extra()
            putJsonArray("served") { served.forEach { add(it) } }
            putProblems("skipped", skipped)
            putProblems("failing", failing)
        }

    private fun JsonObjectBuilder.putProblems(
        key: String,
        problems: List<Problem>,
    ) {
        putJsonArray(key) {
            problems.forEach {
                addJsonObject {
                    put("archive", it.archive)
                    put("reason", it.reason)
                    put("since", it.since.toString())
                }
            }
        }
    }
}

/** Keeps [LexiconStatus] from the reader's own passes; [status] reads memory only: no file, no URL. */
class LexiconStatusBoard(
    configured: List<String>,
    private val now: () -> Instant = Instant::now,
) {
    @Volatile
    var status = LexiconStatus(configured)
        private set

    /** The primary could not be read. Before its first load no further archive is served either. */
    @Synchronized
    fun primaryFailed(
        archive: String,
        reason: String,
    ) {
        val at = now()
        val failing = problems(listOf(archive to reason), at)
        status =
            if (status.loaded) {
                status.copy(failing = failing)
            } else {
                val others =
                    status.configured.filter { it != archive }.map {
                        it to
                            "not served without the first archive"
                    }
                status.copy(failing = failing, skipped = problems(others, at))
            }
    }

    @Synchronized
    fun read(
        served: List<String>,
        skipped: List<Pair<String, String>>,
        failing: List<Pair<String, String>>,
    ) {
        val at = now()
        status =
            status.copy(
                loadedAt = status.loadedAt ?: at,
                served = served,
                skipped = problems(skipped, at),
                failing = problems(failing, at),
            )
    }

    /** An archive that already had a problem keeps the time it began, whatever the reason is now. */
    private fun problems(
        now: List<Pair<String, String>>,
        at: Instant,
    ): List<LexiconStatus.Problem> {
        val began = (status.skipped + status.failing).associate { it.archive to it.since }
        return now.map { (archive, reason) -> LexiconStatus.Problem(archive, reason, began[archive] ?: at) }
    }
}
