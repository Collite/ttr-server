// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.notebook

import org.tatrman.docwh.store.corpus.NodeKind
import org.tatrman.docwh.store.corpus.NotebookRecord

/**
 * The notebooks (marts) plane (`notebooks` + `notebook_members`).
 * A notebook is an m:n curated subset of the corpus; membership is what mart-
 * scoped retrieval filters against ([memberSourceIds]). Owner and `visibility_roles`
 * are the facts used by notebook discovery and the named-read ACL check.
 */
interface NotebookPort {
    /** A new mart; never a replaced one — an existing id throws [NotebookExistsException], a concurrent create's too. */
    fun create(notebook: NewNotebook): NotebookRecord

    fun get(id: String): NotebookRecord?

    fun list(): List<NotebookRecord>

    fun addMember(
        notebookId: String,
        nodeKind: NodeKind,
        nodeId: Long,
    )

    /** Source ids that are members of the mart — the keyword `query` scope. */
    fun memberSourceIds(notebookId: String): Set<Long>

    /** A withdrawal: remove [nodeIds] of [kind] from every mart; answers how many memberships went. */
    fun removeMembers(
        kind: NodeKind,
        nodeIds: Collection<Long>,
    ): Int

    /** Each source's marts (its SOURCE memberships); a source in no mart is absent. */
    fun martsOfSources(sourceIds: Set<Long>): Map<Long, Set<String>>

    /** Page ids that are members of the mart — a mart-scoped graph walk's pages. */
    fun memberPageIds(notebookId: String): Set<Long>

    fun memberCount(notebookId: String): Long

    /** Replace the mart's retrieval profile ([NotebookRecord.retrievalProfile]); false when no such notebook. */
    fun setRetrievalProfile(
        notebookId: String,
        profileJson: String,
    ): Boolean
}

/** [NotebookPort.create] of an id that exists: the mart is left as it is. */
class NotebookExistsException(
    val id: String,
) : RuntimeException("mart $id exists")

data class NewNotebook(
    val id: String,
    val displayName: String,
    val ownerUserId: String,
    val visibilityRoles: List<String> = emptyList(),
    /** The retrieval profile it starts with (a partial JSON object). */
    val retrievalProfile: String = "{}",
)
