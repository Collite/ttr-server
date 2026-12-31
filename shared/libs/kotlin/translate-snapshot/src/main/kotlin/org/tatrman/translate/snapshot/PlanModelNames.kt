// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.snapshot

import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Message
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.translator.framework.ModelHandle

/**
 * [plan] with every table, entity and stored query named as the model names it: its schema code, its namespace and
 * its name in the model's own letters, and no package. A name the model does not have stays as it is.
 *
 * Every field of every message is read, not a list of node kinds: a kind that this build gets needs nothing here.
 */
fun withModelNames(
    handle: ModelHandle,
    plan: PlanNode,
): PlanNode {
    val names = HashMap<QualifiedName, QualifiedName>()
    return renamed(plan) { name -> names.getOrPut(name) { modelName(handle, name) } } as PlanNode
}

/** Every name in [plan] that can be a table of the database, wherever it stands: read or written to. */
fun tableNamesIn(plan: PlanNode): Set<QualifiedName> {
    val names = LinkedHashSet<QualifiedName>()
    renamed(plan) { name ->
        if (name.schemaCode in DATABASE) names += name.withoutPackage()
        name
    }
    return names
}

/** The tables that [plan] writes to. A write stands at the root of a plan. */
fun writtenNamesIn(plan: PlanNode): Set<QualifiedName> =
    when (plan.nodeCase) {
        PlanNode.NodeCase.ROW_WRITES -> plan.rowWrites.rowsList.mapTo(LinkedHashSet()) { it.target }
        PlanNode.NodeCase.STORE -> setOf(plan.store.target)
        else -> emptySet()
    }

private val DATABASE = setOf(SchemaCode.DB, SchemaCode.SCHEMA_CODE_UNSPECIFIED)

private fun modelName(
    handle: ModelHandle,
    name: QualifiedName,
): QualifiedName {
    val candidates =
        when (name.schemaCode) {
            SchemaCode.DB -> handle.tables(SchemaCode.DB, name.namespace).keys
            SchemaCode.ER -> handle.entities(SchemaCode.ER, name.namespace).keys
            SchemaCode.OBJ -> handle.savedQueries(SchemaCode.OBJ, name.namespace).keys
            else -> emptySet()
        }.map { it.toBuilder().clearPackage().build() }.distinct()
    val plain = name.toBuilder().clearPackage().build()
    return when {
        plain in candidates -> plain
        else -> candidates.filter { it.name.equals(name.name, ignoreCase = true) }.singleOrNull() ?: name
    }
}

private fun renamed(
    message: Message,
    rename: (QualifiedName) -> QualifiedName,
): Message {
    if (message is QualifiedName) return rename(message)
    var changed: Message.Builder? = null
    for ((field, value) in message.allFields) {
        if (field.javaType != FieldDescriptor.JavaType.MESSAGE || field.isMapField) continue
        if (field.isRepeated) {
            (value as List<*>).forEachIndexed { index, item ->
                val now = renamed(item as Message, rename)
                if (now !== item) {
                    (changed ?: message.toBuilder().also { changed = it }).setRepeatedField(field, index, now)
                }
            }
        } else {
            var name = value as Message
            // A table scan reads the database, also where the sender left the schema code out.
            if (message is TableScanNode &&
                name is QualifiedName &&
                name.schemaCode == SchemaCode.SCHEMA_CODE_UNSPECIFIED
            ) {
                name = name.toBuilder().setSchemaCode(SchemaCode.DB).build()
            }
            val now = renamed(name, rename)
            if (now != value) (changed ?: message.toBuilder().also { changed = it }).setField(field, now)
        }
    }
    return changed?.build() ?: message
}
