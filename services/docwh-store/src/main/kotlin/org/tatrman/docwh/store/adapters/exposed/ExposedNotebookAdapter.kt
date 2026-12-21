// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.exposed

import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.tatrman.docwh.store.adapters.notebook.NewNotebook
import org.tatrman.docwh.store.adapters.notebook.NotebookExistsException
import org.tatrman.docwh.store.adapters.notebook.NotebookPort
import org.tatrman.docwh.store.corpus.NodeKind
import org.tatrman.docwh.store.corpus.NotebookRecord
import java.time.OffsetDateTime

/**
 * The live notebooks (marts) plane on Postgres. Membership writes are idempotent
 * (`insertIgnore` — re-adding a node is a no-op). Integration-verified.
 */
class ExposedNotebookAdapter : NotebookPort {
    override fun create(notebook: NewNotebook): NotebookRecord {
        // ON CONFLICT DO NOTHING — a create racing another of the same id waits for its commit and
        // inserts nothing, where a plain insert's unique violation would be a 500
        val inserted =
            Notebooks
                .insertIgnore {
                    it[id] = notebook.id
                    it[displayName] = notebook.displayName
                    it[ownerUserId] = notebook.ownerUserId
                    it[visibilityRoles] = notebook.visibilityRoles
                    it[retrievalProfile] = notebook.retrievalProfile
                    it[createdAt] = OffsetDateTime.now()
                }.insertedCount
        if (inserted == 0) throw NotebookExistsException(notebook.id)
        return NotebookRecord(
            id = notebook.id,
            displayName = notebook.displayName,
            ownerUserId = notebook.ownerUserId,
            visibilityRoles = notebook.visibilityRoles,
            memberCount = 0,
            retrievalProfile = notebook.retrievalProfile,
        )
    }

    override fun get(id: String): NotebookRecord? =
        Notebooks.selectAll().where { Notebooks.id eq id }.singleOrNull()?.let { row ->
            NotebookRecord(
                id = row[Notebooks.id],
                displayName = row[Notebooks.displayName],
                ownerUserId = row[Notebooks.ownerUserId],
                visibilityRoles = row[Notebooks.visibilityRoles],
                memberCount = memberCount(id),
                retrievalProfile = row[Notebooks.retrievalProfile],
            )
        }

    override fun list(): List<NotebookRecord> =
        Notebooks.selectAll().map { row ->
            NotebookRecord(
                id = row[Notebooks.id],
                displayName = row[Notebooks.displayName],
                ownerUserId = row[Notebooks.ownerUserId],
                visibilityRoles = row[Notebooks.visibilityRoles],
                memberCount = memberCount(row[Notebooks.id]),
                retrievalProfile = row[Notebooks.retrievalProfile],
            )
        }

    /** `notebook_members.node_id` has no FK (V1). */
    override fun removeMembers(
        kind: NodeKind,
        nodeIds: Collection<Long>,
    ): Int =
        updateByIds(
            "DELETE FROM notebook_members WHERE node_kind = ? AND node_id = ANY(?)",
            nodeIds,
            kind.name.lowercase(),
        )

    override fun addMember(
        notebookId: String,
        nodeKind: NodeKind,
        nodeId: Long,
    ) {
        NotebookMembers.insertIgnore {
            it[NotebookMembers.notebookId] = notebookId
            it[NotebookMembers.nodeKind] = nodeKind.name.lowercase()
            it[NotebookMembers.nodeId] = nodeId
        }
    }

    override fun memberSourceIds(notebookId: String): Set<Long> =
        NotebookMembers
            .selectAll()
            .where {
                (NotebookMembers.notebookId eq notebookId) and
                    (NotebookMembers.nodeKind eq NodeKind.SOURCE.name.lowercase())
            }.map { it[NotebookMembers.nodeId] }
            .toSet()

    override fun martsOfSources(sourceIds: Set<Long>): Map<Long, Set<String>> =
        if (sourceIds.isEmpty()) {
            emptyMap()
        } else {
            NotebookMembers
                .selectAll()
                .where {
                    (NotebookMembers.nodeKind eq NodeKind.SOURCE.name.lowercase()) and
                        (NotebookMembers.nodeId inList sourceIds)
                }.groupBy({ it[NotebookMembers.nodeId] }, { it[NotebookMembers.notebookId] })
                .mapValues { it.value.toSet() }
        }

    override fun memberPageIds(notebookId: String): Set<Long> =
        NotebookMembers
            .selectAll()
            .where {
                (NotebookMembers.notebookId eq notebookId) and
                    (NotebookMembers.nodeKind eq NodeKind.PAGE.name.lowercase())
            }.map { it[NotebookMembers.nodeId] }
            .toSet()

    override fun memberCount(notebookId: String): Long =
        NotebookMembers.selectAll().where { NotebookMembers.notebookId eq notebookId }.count()

    override fun setRetrievalProfile(
        notebookId: String,
        profileJson: String,
    ): Boolean = Notebooks.update({ Notebooks.id eq notebookId }) { it[retrievalProfile] = profileJson } > 0
}
