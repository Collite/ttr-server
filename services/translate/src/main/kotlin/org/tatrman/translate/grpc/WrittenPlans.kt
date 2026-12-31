// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.grpc

import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Message
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProjectNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.ScanNode
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.plan.v1.WorkspaceRef
import org.tatrman.translate.v1.Language

/** The languages whose plan the translator library gives back as it is written. */
internal val WRITTEN_AS_PLANS = setOf(Language.TRANSFORMATION_DSL, Language.DATAFRAME_DSL)

// Every field of every message is read below, not a list of node kinds: a new kind needs nothing here.

/** This plan without `expanded_from`: the translator sets that where it puts in the plan of a stored query. */
internal fun PlanNode.withoutMarks(): PlanNode = unmarked(this) as PlanNode

internal fun PlanNode.readsWorkspace(): Boolean = messagesIn(this).any { it is WorkspaceRef }

/**
 * What this plan reads that is no table, by whichever kind of scan. A name without its schema word is one of tables: the
 * translator looks it up there alone. Only the plan of a stored query can have one here.
 */
internal fun PlanNode.readsBesideTables(): Set<QualifiedName> =
    messagesIn(this)
        .mapNotNull {
            when (it) {
                is ScanNode -> it.`object`
                is TableScanNode -> it.table
                else -> null
            }
        }.filter { it.schemaCode != SchemaCode.DB && it.schemaCode != SchemaCode.SCHEMA_CODE_UNSPECIFIED }
        .toSet()

private fun messagesIn(message: Message): Sequence<Message> =
    sequenceOf(message) +
        message.allFields.entries
            .asSequence()
            .filter { (field) -> field.holdsMessages() }
            .flatMap { (_, value) -> if (value is List<*>) value.asSequence() else sequenceOf(value) }
            .flatMap { messagesIn(it as Message) }

private fun unmarked(message: Message): Message {
    var changed: Message.Builder? = null

    fun change(): Message.Builder = changed ?: message.toBuilder().also { changed = it }
    for ((field, value) in message.allFields) {
        if (!field.holdsMessages()) continue
        if (field.isRepeated) {
            (value as List<*>).forEachIndexed { index, item ->
                val now = unmarked(item as Message)
                if (now !== item) change().setRepeatedField(field, index, now)
            }
        } else {
            val now = unmarked(value as Message)
            if (now !== value) change().setField(field, now)
        }
    }
    if (message is ProjectNode && message.hasExpandedFrom()) change().clearField(MARK)
    return changed?.build() ?: message
}

private val MARK = ProjectNode.getDescriptor().findFieldByNumber(ProjectNode.EXPANDED_FROM_FIELD_NUMBER)

private fun FieldDescriptor.holdsMessages() = javaType == FieldDescriptor.JavaType.MESSAGE && !isMapField
