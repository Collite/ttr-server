// SPDX-License-Identifier: Apache-2.0
package org.tatrman.metadata.cn

import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.time.Instant

/**
 * What the candidate store itself said last, for `/status`. It comes from the store's own calls and from nothing else: a
 * refresh reports success although the store did not answer ([VocabularySource] keeps its last list), and an empty store
 * gives the same model as one that was never reached. Reading it asks the store nothing.
 */
data class StoreHealth(
    val state: State = State.NOT_ASKED,
    val lastAnswerAt: Instant? = null,
    /** The first failure since the last answer. */
    val failingSince: Instant? = null,
    val lastError: String = "",
    /** The registrations in the store at its last reading; null when they were never read, 0 for an empty store. */
    val vocabularyVersions: Int? = null,
) {
    enum class State(
        val word: String,
    ) {
        NOT_ASKED("not_asked"),
        READY("ready"),
        UNAVAILABLE("unavailable"),
    }

    /** Opens `/ready`, and never closes it again. An empty store has answered; a failed read has not. */
    val answeredOnce: Boolean get() = lastAnswerAt != null

    fun answered(at: Instant): StoreHealth =
        copy(state = State.READY, lastAnswerAt = at, failingSince = null, lastError = "")

    fun failed(
        at: Instant,
        error: String,
    ): StoreHealth = copy(state = State.UNAVAILABLE, failingSince = failingSince ?: at, lastError = error)
}

/** Why the candidate store holds `/ready` back; null when it does not. A store that is switched off never does. */
internal fun CnSetup.notReadyReason(): String? {
    val health = store?.health?.takeIf { surface is CnSurface.On } ?: return null
    if (health.answeredOnce) return null
    return "the candidate store has not answered since the start: " + health.lastError.ifEmpty { "not asked yet" }
}

/**
 * Asks the store again until its first answer, so that the service becomes ready without a restart: no scheduled refresh
 * may be on, and an unready pod gets no calls. The store itself spaces its attempts at the database. Then [publish] puts
 * the registrations into the model.
 */
internal suspend fun askUntilAnswered(
    store: CandidateStore,
    pauseMillis: Long = 5_000,
    publish: suspend () -> Unit,
) {
    if (store.health.answeredOnce) return
    log.warn(
        "cn candidates: the store has not answered; not ready until it does, asking again: {}",
        store.health.lastError,
    )
    while (!store.health.answeredOnce) {
        delay(pauseMillis)
        runCatching { store.vocabularyVersions() } // its failure is in health
    }
    log.info("cn candidates: the store has answered")
    publish()
}

private val log = LoggerFactory.getLogger(StoreHealth::class.java)

/**
 * `/status` `candidate_store`. [served] is the number of registrations in the served model: below `vocabulary_versions`
 * when a model with the newest ones was refused or is not published yet.
 */
internal fun CnSetup.statusJson(served: Int): JsonObject =
    buildJsonObject {
        val off = surface as? CnSurface.Off
        if (off != null) {
            put("state", "off")
            put("reason", off.reason)
            return@buildJsonObject
        }
        val health = store?.health ?: StoreHealth()
        put("state", health.state.word)
        put("last_answer_at", health.lastAnswerAt?.toString() ?: "")
        put("failing_since", health.failingSince?.toString() ?: "")
        put("last_error", health.lastError)
        put("vocabulary_versions", health.vocabularyVersions?.let { JsonPrimitive(it) } ?: JsonNull)
        put("vocabulary_versions_served", served)
    }
