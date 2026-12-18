// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.resolve

/**
 * An in-memory concept index, the resolver specs' double. The deploy path's index is the compile family's per-run index
 * seeded from the concept mirror (`kinds/compile/CompileKind.kt`); this was v1's process-wide one.
 */
class InMemoryConceptIndex : ConceptIndex {
    private val byKey = linkedMapOf<String, ExistingEntity>()

    private fun key(
        entityType: String,
        displayLabel: String,
    ) = "${entityType.lowercase()}|${LabelNormalizer.normalize(displayLabel)}"

    override fun findEntity(
        entityType: String,
        displayLabel: String,
    ): ExistingEntity? = byKey[key(entityType, displayLabel)]

    override fun register(
        entityType: String,
        displayLabel: String,
        entityId: String,
        pageId: Long?,
    ) {
        byKey[key(entityType, displayLabel)] = ExistingEntity(entityId, displayLabel, pageId)
    }
}
