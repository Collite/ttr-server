// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.apply

import kotlinx.serialization.json.*
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.ttr.metadata.model.Attribute
import org.tatrman.ttr.metadata.model.AutomationColumn
import org.tatrman.ttr.metadata.model.AutomationAction
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttrp.resolve.ColumnType
import java.math.BigDecimal
import org.tatrman.automation.writer.ApplyRow

/** Resolved action-column → ER attribute insert mapping. Defaults resolve upstream; no model reads. */
internal class PreviewWriter private constructor(
    val entity: Entity,
    private val attributes: Map<String, Attribute>,
    private val required: Set<String>,
) {
    private val bounds = attributes.mapValues { (_, attribute) -> Bounds.of(attribute) }

    val expectedTypes: Map<String, String> =
        attributes.mapValues { (_, attribute) ->
            when (ColumnType.parse(attribute.type)?.kind) {
                ColumnType.Kind.INT, ColumnType.Kind.BIGINT, ColumnType.Kind.SMALLINT, ColumnType.Kind.TINYINT -> "int"
                ColumnType.Kind.DECIMAL -> "decimal"
                ColumnType.Kind.FLOAT, ColumnType.Kind.REAL -> "float"
                ColumnType.Kind.TEXT -> "text"
                ColumnType.Kind.BOOL -> "bool"
                ColumnType.Kind.DATE -> "date"
                ColumnType.Kind.TIMESTAMP -> "timestamp"
                ColumnType.Kind.DATETIME -> "datetime"
                else -> unsupported()
            }
        }

    fun validateArguments(names: Set<String>) {
        if (!attributes.keys.containsAll(names) || !names.containsAll(required)) unsupported()
    }

    fun validateGenerated(names: Set<String>) {
        for (name in names) {
            val attribute = attributes[name] ?: unsupported()
            if (!attribute.isKey || ColumnType.parse(attribute.type)?.kind != ColumnType.Kind.BIGINT) unsupported()
        }
    }

    fun insert(
        seq: Int,
        arguments: Map<String, JsonElement>,
    ): ApplyRow {
        val row = values(arguments)
        return ApplyRow(seq, entity.qname.dotted(), "insert", keyFromRow(row), row = JsonObject(row))
    }

    /** Validate a business key with the same compiler types and attribute bounds as writer inserts. */
    private fun key(arguments: Map<String, JsonElement>): JsonObject = keyFromRow(values(arguments))

    private fun values(arguments: Map<String, JsonElement>): Map<String, JsonElement> {
        validateArguments(arguments.keys)
        val row = linkedMapOf<String, JsonElement>()
        for ((argument, attribute) in attributes) {
            val value = arguments[argument]
            if (value == null) {
                if (attribute.isKey || !attribute.nullable) unsupported()
                continue // An omitted optional field is not an explicit NULL assignment.
            }
            if (value == JsonNull) {
                if (attribute.isKey || !attribute.nullable) unsupported()
            } else {
                if (value !is JsonPrimitive) unsupported()
                if (attribute.states.isNotEmpty() &&
                    (!value.isString || value.content !in attribute.states)
                ) {
                    unsupported()
                }
                // Logical assignment was checked before projection. Enforce only declared bounds;
                // ColumnType's defaults for bare decimals are not authored ER constraints.
                bounds.getValue(argument).validate(value)
            }
            row[attribute.qname.name.substringAfterLast('.')] = value
        }
        return row
    }

    private fun keyFromRow(row: Map<String, JsonElement>): JsonObject =
        JsonObject(
            entity.attributes.filter { it.isKey }.associate { attribute ->
                val name = attribute.qname.name.substringAfterLast('.')
                name to (row[name]?.takeUnless { it == JsonNull } ?: unsupported())
            },
        )

    /** Key-only mappings expose no partial insert operation. */
    class KeyMapping internal constructor(
        private val mapping: PreviewWriter,
    ) {
        val entity: Entity get() = mapping.entity
        val expectedTypes: Map<String, String> get() = mapping.expectedTypes

        fun key(arguments: Map<String, JsonElement>): JsonObject = mapping.key(arguments)
    }

    private data class Bounds(
        val kind: ColumnType.Kind,
        val length: Int?,
        val scale: Int?,
    ) {
        fun validate(value: JsonPrimitive) {
            when (kind) {
                ColumnType.Kind.TEXT ->
                    length?.let { if (value.content.codePointCount(0, value.content.length) > it) unsupported() }
                ColumnType.Kind.DECIMAL -> {
                    if (length == null && scale == null) return
                    val number = BigDecimal(value.content).stripTrailingZeros()
                    val fractionalDigits = number.scale().toLong().coerceAtLeast(0)
                    val integerDigits =
                        if (number.signum() == 0) {
                            0L
                        } else {
                            (number.precision().toLong() - number.scale()).coerceAtLeast(0)
                        }
                    if (scale != null && fractionalDigits > scale) unsupported()
                    length?.let { total ->
                        // With both bounds, reserve the declared scale. With length alone, check
                        // total occupied digit positions without inventing a scale of zero.
                        if (integerDigits + (scale?.toLong() ?: fractionalDigits) > total) unsupported()
                    }
                }
                else -> Unit
            }
        }

        companion object {
            fun of(attribute: Attribute): Bounds {
                val type = ColumnType.parse(attribute.type) ?: unsupported()
                val legacy =
                    attribute.length == null &&
                        attribute.precision == null &&
                        ('(' in attribute.type || '{' in attribute.type)
                val length = attribute.length ?: if (legacy) type.length ?: type.precision else null
                val scale = attribute.precision ?: if (legacy) type.scale else null
                when (type.kind) {
                    ColumnType.Kind.DECIMAL ->
                        if (length != null &&
                            length < 1 ||
                            scale != null &&
                            scale < 0 ||
                            length != null &&
                            scale != null &&
                            scale > length
                        ) {
                            unsupported()
                        }
                    ColumnType.Kind.TEXT -> if (length != null && length < 0) unsupported()
                    else -> Unit
                }
                return Bounds(type.kind, length, scale)
            }
        }
    }

    companion object {
        fun resolve(
            action: AutomationAction,
            entities: List<Entity>,
            pinnedTargets: Map<String, org.tatrman.ttrp.resolve.TargetResolution.Resolved>?,
        ): PreviewWriter {
            if (action.columns.isEmpty() || action.set != null || action.transition != null) unsupported()
            val targets = targets(action.columns, entities, pinnedTargets)
            val entity = targets.first().second
            val mapped = targets.map { it.third }
            if (mapped.distinct().size != mapped.size) unsupported()
            if (entity.attributes.none { it.isKey } ||
                entity.attributes.any { (it.isKey || !it.nullable) && it !in mapped }
            ) {
                unsupported()
            }
            val required =
                action.columns
                    .filterNot { it.optional }
                    .map { it.name }
                    .toSet() +
                    targets.filter { it.third.isKey || !it.third.nullable }.map { it.first }
            return PreviewWriter(entity, targets.associate { it.first to it.third }, required)
        }

        /** A complete key mapping; never requires non-key fields or proposes a partial entity insert. */
        fun resolveKey(
            columns: List<AutomationColumn>,
            entities: List<Entity>,
            pinnedTargets: Map<String, org.tatrman.ttrp.resolve.TargetResolution.Resolved>?,
        ): KeyMapping {
            val targets = targets(columns, entities, pinnedTargets)
            val entity = targets.first().second
            val attributes = targets.map { it.third }
            if (attributes.distinct().size != attributes.size ||
                attributes.any { !it.isKey } ||
                entity.attributes.filter { it.isKey }.toSet() != attributes.toSet()
            ) {
                unsupported()
            }
            return KeyMapping(
                PreviewWriter(entity, targets.associate { it.first to it.third }, columns.map { it.name }.toSet()),
            )
        }

        /** Reuse the legacy preview's target mapping when the old manifest has no pinned dependency scope. */
        internal fun targetEntities(
            action: AutomationAction,
            entities: List<Entity>,
        ): List<Entity> {
            val keyed = action.columns.filter { '.' in it.type }
            // ⚑AU-D3-2 (S3.1): a transition writes its `transition:` entity only. A context column keyed by another
            // entity (`decide_way`'s `request`, D-171) is context for the engine's perform, not a second target.
            // review-273 F9: owner and columns resolve to entities by one rule ([entityOf]), however each is spelled;
            // a resolved owner with no key column of its own is refused where it is, never widened to every column.
            val owner =
                action.transition
                    ?.attribute
                    ?.substringBeforeLast('.', "")
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { entityOf(it, entities) ?: unsupported("transition owner $it is not a model entity") }
            val columns =
                if (owner == null) {
                    keyed
                } else {
                    keyed
                        .filter { entityOf(it.type.substringBeforeLast('.', ""), entities) == owner }
                        .ifEmpty { unsupported("transition owner ${owner.qname.dotted()} has no key column") }
                }
            return targets(columns, entities, null).map { it.second }.distinctBy { it.qname }
        }

        private fun targets(
            columns: List<AutomationColumn>,
            entities: List<Entity>,
            pinnedTargets: Map<String, org.tatrman.ttrp.resolve.TargetResolution.Resolved>?,
        ): List<Triple<String, Entity, Attribute>> {
            if (columns.isEmpty()) unsupported()
            if (columns
                    .map { it.name }
                    .distinct()
                    .size != columns.size
            ) {
                unsupported()
            }
            val targets =
                columns.map { column ->
                    val pinned = pinnedTargets?.get(column.type)
                    val (entity, attribute) =
                        if (pinnedTargets != null) {
                            val target = pinned ?: unsupported()
                            target.entity to target.attribute
                        } else {
                            // Legacy recipes have no recorded scope: retain their existing name matching.
                            val entityName = column.type.substringBeforeLast('.', "")
                            val attributeName = column.type.substringAfterLast('.')
                            val entity = entityOf(entityName, entities) ?: unsupported()
                            entity to
                                (
                                    entity.attributes.singleOrNull {
                                        it.qname.name.substringAfterLast(
                                            '.',
                                        ) == attributeName
                                    }
                                        ?: unsupported()
                                )
                        }
                    if (attribute.aggregated) unsupported()
                    Triple(column.name, entity, attribute)
                }
            val entity = targets.map { it.second }.distinct().singleOrNull() ?: unsupported()
            // ApplyRow's canonical entity name has no package arm. Refuse two packaged targets
            // that would become the same write identity even when a column names one package.
            if (entities.count { it.qname.dotted() == entity.qname.dotted() } != 1) unsupported()
            return targets
        }

        private fun unsupported(): Nothing =
            throw AutomationException(ErrorCode.PREVIEW_UNSUPPORTED, "unsupported native writer mapping or value")

        private fun unsupported(detail: String): Nothing =
            throw AutomationException(ErrorCode.PREVIEW_UNSUPPORTED, "unsupported native writer mapping: $detail")

        /** The one name rule of the legacy target mapping: an entity's name, its dotted qname, or `package.name`. */
        private fun entityOf(
            name: String,
            entities: List<Entity>,
        ): Entity? =
            entities.singleOrNull {
                name in setOf(it.qname.name, it.qname.dotted(), "${it.qname.`package`}.${it.qname.name}")
            }
    }
}
