// SPDX-License-Identifier: Apache-2.0
package org.tatrman.metadata.health

import org.slf4j.LoggerFactory
import org.tatrman.metadata.parse.QueryParseState
import org.tatrman.ttr.metadata.model.ParseStatus
import org.tatrman.ttr.metadata.registry.RegistrySnapshot

/**
 * Holds `/ready` back until the stored queries of the first model are parsed.
 *
 * The model is swapped in before its queries are parsed, so for a moment a reader of GetSnapshot gets queries without
 * their plans. At start the pod can stay out of service for that moment. It opens once and stays open: a later swap
 * must not take the only pod out of service, and a reader that needs a finished model has `parse_status` for that.
 *
 * After [limitMs] it opens anyway, since a parse that never ends must not keep the model from everyone. `/status`
 * then says why the service is ready ([note]).
 */
class FirstParseGate(
    private val parseState: QueryParseState,
    private val limitMs: Long = 120_000,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val log = LoggerFactory.getLogger(FirstParseGate::class.java)
    private var waitingSince: Long? = null
    private var opened = false
    private var openedUnparsed = false

    /**
     * Whether the gate is open for [snapshot]. Both `/ready` and `/status` ask, and only when nothing else holds the
     * service back: a yes is remembered, so that `/ready` never takes it back, and the first no starts the limit.
     *
     * So a probe changes state here, on purpose. A loop of its own could open the gate instead, but between two of its
     * looks a new model could close `/ready` again after a 200. Remembering the answer given is the smaller evil.
     */
    @Synchronized
    fun isOpen(snapshot: RegistrySnapshot): Boolean {
        if (opened) return true
        val unparsed = unparsed(snapshot)
        if (unparsed.isEmpty()) {
            opened = true
            return true
        }
        val now = nowMs()
        val since = waitingSince ?: now.also { waitingSince = it }
        if (now - since < limitMs) return false
        opened = true
        openedUnparsed = true
        log.warn(
            "Ready with {} stored queries still unparsed after {} ms; entities over them cannot be queried yet: {}",
            unparsed.size,
            limitMs,
            unparsed.joinToString(),
        )
        return true
    }

    /** Why the service is ready although queries are unparsed; empty when the gate opened on a finished model. */
    @Synchronized
    fun note(snapshot: RegistrySnapshot): String {
        val unparsed = if (openedUnparsed) unparsed(snapshot) else emptyList()
        if (unparsed.isEmpty()) return ""
        return "ready after ${limitMs / 1_000} s with ${unparsed.size} stored queries unparsed: " +
            unparsed.joinToString()
    }

    /** The queries of [snapshot] still to parse; before the parse state follows the swap, all of them. */
    fun unparsed(snapshot: RegistrySnapshot): List<String> {
        val version = snapshot.model.version.value
        return snapshot.model.queries.keys
            .filter { name -> parseState.get(version, name).let { it == null || it is ParseStatus.ParsePending } }
            .map { "${it.schemaCode.name.lowercase()}.${it.namespace}.${it.name}" }
            .sorted()
    }
}
