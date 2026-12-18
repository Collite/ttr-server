// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.exposed

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.javatime.timestampWithTimeZone
import org.jetbrains.exposed.v1.json.jsonb

/**
 * Exposed table mappings for the `docwh-store` corpus (Flyway-managed schema,
 * `V1`…`V5`). JSONB columns are carried as raw JSON strings (the store treats
 * them opaquely; the model serialises). `units.content_tsv` is DB-maintained
 * (the V2 trigger) and not mapped — the full-text search rides raw SQL.
 *
 * The `id` columns default from the shared `corpus_node_id` sequence
 * (`PostgresIds.nextNodeId`); they are not Exposed-autoinc.
 */
internal object Notebooks : Table("notebooks") {
    val id = text("id")
    val displayName = text("display_name")
    val ownerUserId = text("owner_user_id")
    val visibilityRoles = array<String>("visibility_roles")
    val retrievalProfile = jsonb("retrieval_profile", { it }, { it })
    val createdAt = timestampWithTimeZone("created_at")
    override val primaryKey = PrimaryKey(id)
}

internal object Sources : Table("sources") {
    val id = long("id")
    val assetRef = text("asset_ref")
    val mimeType = text("mime_type")
    val title = text("title")
    val metadata = jsonb("metadata", { it }, { it })
    val embeddingStatus = text("embedding_status")
    val createdAt = timestampWithTimeZone("created_at")
    override val primaryKey = PrimaryKey(id)
}

/**
 * The unit tree (V5; was `parts`). `content_tsv` stays DB-maintained and unmapped; `kind` is the
 * lowercase [org.tatrman.docwh.store.corpus.UnitKind].
 */
internal object Units : Table("units") {
    val id = long("id")
    val sourceId = long("source_id").references(Sources.id)
    val parentId = long("parent_id").nullable()
    val idx = integer("idx")
    val kind = text("kind")
    val contentText = text("content_text")
    val contentLemmas = text("content_lemmas")
    val wordLemmaAlignment = jsonb("word_lemma_alignment", { it }, { it }).nullable()
    val contentHash = text("content_hash")
    val metadata = jsonb("metadata", { it }, { it })
    override val primaryKey = PrimaryKey(id)
}

// The annotation plane (V5). `spans` and `payload` ride as raw JSON text, as the metadata does.
internal object AnnotationTypes : Table("annotation_types") {
    val key = text("key")
    val tier = text("tier")
    val schema = jsonb("schema", { it }, { it })
    val unitLevel = text("unit_level")
    val feedsRecords = bool("feeds_records")
    val version = text("version")
    override val primaryKey = PrimaryKey(key)
}

internal object Annotations : Table("annotations") {
    val id = long("id")
    val unitId = long("unit_id").references(Units.id)
    val spans = jsonb("spans", { it }, { it })
    val type = text("type")
    val payload = jsonb("payload", { it }, { it })
    val producer = text("producer")
    val producerVersion = text("producer_version")
    val runId = text("run_id")
    val derivedFrom = array<Long>("derived_from")
    val confidence = double("confidence").nullable()
    val createdAt = timestampWithTimeZone("created_at")
    val supersededBy = long("superseded_by").nullable()
    val reusedFrom = long("reused_from").nullable()
    override val primaryKey = PrimaryKey(id)
}

internal object RunsVisibility : Table("runs_visibility") {
    val runId = text("run_id")
    val visibility = text("visibility")
    val generation = text("generation").nullable()
    val updatedAt = timestampWithTimeZone("updated_at")
    override val primaryKey = PrimaryKey(runId)
}

// The concept mirror (V6) — `Concept`, keyed by qname.
internal object Concepts : Table("concepts") {
    val qname = text("qname")
    val kind = text("kind")
    val labels = jsonb("labels", { it }, { it })
    val status = text("status")
    val snapshotId = text("snapshot_id")
    val updatedAt = timestampWithTimeZone("updated_at")
    override val primaryKey = PrimaryKey(qname)
}

internal object Pages : Table("pages") {
    val id = long("id")
    val kind = text("kind")
    val title = text("title")
    val contentMd = text("content_md")
    val conceptRef = jsonb("concept_ref", { it }, { it }).nullable()
    val updatedAt = timestampWithTimeZone("updated_at")
    override val primaryKey = PrimaryKey(id)
}

internal object PageLoads : Table("page_loads") {
    val loadKey = text("load_key")
    val ordinal = integer("ordinal")
    val pageId = long("page_id")
    override val primaryKey = PrimaryKey(loadKey, ordinal)
}

internal object NotebookMembers : Table("notebook_members") {
    val notebookId = text("notebook_id").references(Notebooks.id)
    val nodeKind = text("node_kind")
    val nodeId = long("node_id")
    override val primaryKey = PrimaryKey(notebookId, nodeKind, nodeId)
}

// GRAPH plane (V4, V6) — the adjacency arm behind GraphPort: a concept is keyed by qname (kind 'concept', id 0),
// an edge by its endpoints, kind and edge_key (the annotation_id; '' when keyless).
internal object GraphNodes : Table("graph_nodes") {
    val kind = text("kind")
    val id = long("id")
    val qname = text("qname")
    override val primaryKey = PrimaryKey(kind, id, qname)
}

internal object GraphEdges : Table("graph_edges") {
    val fromKind = text("from_kind")
    val fromId = long("from_id")
    val fromQname = text("from_qname")
    val toKind = text("to_kind")
    val toId = long("to_id")
    val toQname = text("to_qname")
    val kind = text("kind")
    val weight = double("weight")
    val edgeKey = text("edge_key")
    val properties = jsonb("properties", { it }, { it })
    override val primaryKey = PrimaryKey(fromKind, fromId, fromQname, toKind, toId, toQname, kind, edgeKey)
}
