// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import org.tatrman.docwh.store.retrieval.ProfileOverrides
import org.tatrman.docwh.store.retrieval.RetrievalProfile
import org.tatrman.docwh.store.retrieval.RetrievalRefusedException
import org.tatrman.docwh.store.adapters.notebook.NewNotebook
import org.tatrman.docwh.store.adapters.notebook.NotebookExistsException
import org.tatrman.docwh.store.adapters.notebook.NotebookPort
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.corpus.NotebookRecord
import org.tatrman.docwh.store.tx.Transactor
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Marts (notebooks) — create / list / get + m:n membership.
 * Owner comes from a fixture principal at v1; the real OBO bearer + the
 * `visibility_roles ∩ caller_roles` predicate are not enforced here yet. `visibility_roles` is
 * stored now (not yet enforced).
 */
class NotebookService(
    private val notebooks: NotebookPort,
    private val transactor: Transactor,
    /** The reranker families retrieval has (`ContextService`'s); none is registered. */
    private val rerankers: Set<String> = emptySet(),
    /** The units a mart's sources hold, for [reading]'s node count; null = the reading carries none. */
    private val relational: RelationalPort? = null,
    /** `docwh.store.retrieval.*`, which a mart's stored profile overrides, for [reading]'s hops and page fence. */
    private val retrievalDefaults: RetrievalProfile? = null,
    /** `docwh.store.retrieval.concept-floor` — the one `ContextService` weighs by — for [reading]. */
    private val conceptFloor: Double? = null,
) {
    fun create(
        displayName: String,
        ownerUserId: String,
        visibilityRoles: List<String> = emptyList(),
        id: String = UUID.randomUUID().toString(),
        retrievalProfile: ProfileOverrides = ProfileOverrides.EMPTY,
    ): NotebookRecord {
        val profile = checked(retrievalProfile).toJson().toString()
        return transactor.inTransaction {
            // a create never replaces a mart (the memory adapter overwrote it, ACL included; Postgres
            // answered its unique violation as a 500). The read is the fast path; the adapter refuses a create that
            // raced another of the same id past it
            if (notebooks.get(id) != null) exists(id)
            try {
                notebooks.create(
                    NewNotebook(
                        id = id,
                        displayName = displayName,
                        ownerUserId = ownerUserId,
                        visibilityRoles = visibilityRoles,
                        retrievalProfile = profile,
                    ),
                )
            } catch (e: NotebookExistsException) {
                exists(e.id)
            }
        }
    }

    private fun exists(id: String): Nothing = throw RetrievalRefusedException(409, "notebook/exists", "mart $id exists")

    /**
     * Replace the mart's retrieval profile (what the pipeline writes from the pack's `marts.yaml`): validated
     * ([ProfileOverrides.validated], an [IllegalArgumentException] otherwise), stored whole; the profile stored, null
     * when no such mart.
     */
    fun setRetrievalProfile(
        id: String,
        profile: ProfileOverrides,
    ): ProfileOverrides? {
        val stored = checked(profile)
        val json = stored.toJson().toString()
        return stored.takeIf { transactor.inTransaction { notebooks.setRetrievalProfile(id, json) } }
    }

    /**
     * [ProfileOverrides.validated], and a `rerank` no reranker is registered for is refused when it is written — 422
     * `retrieval/rerank-unavailable` — not on every `getContext` after it.
     */
    private fun checked(profile: ProfileOverrides): ProfileOverrides {
        val p = profile.validated()
        val rerank = p.rerank?.trim().orEmpty()
        if (rerank.isNotEmpty() && rerank != RetrievalProfile.OFF && rerank !in rerankers) {
            throw RetrievalRefusedException(422, "retrieval/rerank-unavailable", "no reranker '$rerank' is registered")
        }
        return p
    }

    /**
     * Marts visible to the caller. At v1 this is unfiltered (every mart); the
     * `owner == caller OR visibility_roles ∩ roles` predicate lands later — the
     * signature already takes the principal so callers don't change then.
     */
    fun list(
        @Suppress("UNUSED_PARAMETER") callerUserId: String,
        @Suppress("UNUSED_PARAMETER") callerRoles: Set<String> = emptySet(),
    ): List<NotebookRecord> = transactor.read { notebooks.list() }

    fun get(id: String): NotebookRecord? = transactor.read { notebooks.get(id) }

    /**
     * The mart's reading, null when no such mart: its record and, with [walk], the walk fields an
     * outside concept walker needs to compute the signal as the store does ([MartReading]). Without [walk] it is the
     * record alone, as before the walk fields were added — what docwh-mcp's ACL check reads before every mart call.
     */
    fun reading(
        id: String,
        walk: Boolean,
    ): MartReading? =
        transactor.read {
            notebooks.get(id)?.let { nb -> if (walk) readingOf(nb) else MartReading(nb) }
        }

    /** Every mart with its walk fields — what `GET /notebooks` (docwh-mcp's `library.listNotebooks`) answers. */
    fun readings(
        @Suppress("UNUSED_PARAMETER") callerUserId: String,
        @Suppress("UNUSED_PARAMETER") callerRoles: Set<String> = emptySet(),
    ): List<MartReading> = transactor.read { notebooks.list().map(::readingOf) }

    /**
     * The walk fields of [nb]: its profile resolved over [retrievalDefaults] gives `graphHops` and `includePages`; its
     * node count is the N the store weighs a concept by under that profile — the units of its sources (one count query)
     * and its pages when it includes pages; [conceptFloor] is the service-wide floor. A reading that cannot be computed
     * (a stored profile `resolve` refuses) never fails the route: the fields are absent and one WARN names the mart.
     */
    private fun readingOf(nb: NotebookRecord): MartReading {
        val defaults = retrievalDefaults ?: return MartReading(nb, conceptFloor = conceptFloor)
        return runCatching {
            val profile = RetrievalProfile.resolve(defaults, ProfileOverrides.parse(nb.retrievalProfile))
            MartReading(
                nb,
                relational?.let {
                    it.countUnitsOfSources(notebooks.memberSourceIds(nb.id)) +
                        (if (profile.includePages) notebooks.memberPageIds(nb.id).size else 0)
                },
                profile.graphHops,
                profile.includePages,
                conceptFloor,
            )
        }.getOrElse { e ->
            log.warn("mart {}: its walk reading cannot be computed, left out ({})", nb.id, e.message)
            MartReading(nb)
        }
    }

    private val log = LoggerFactory.getLogger(NotebookService::class.java)
}

/**
 * A mart and, when read with its walk fields, what an outside concept walker weighs it by: [nodeCount] (the
 * specificity's N under the mart's profile), [graphHops] (the bound of a given signal; 0 = no concept plane),
 * [includePages] and [conceptFloor]. Null = not read, or not computable.
 */
data class MartReading(
    val record: NotebookRecord,
    val nodeCount: Long? = null,
    val graphHops: Int? = null,
    val includePages: Boolean? = null,
    val conceptFloor: Double? = null,
)
