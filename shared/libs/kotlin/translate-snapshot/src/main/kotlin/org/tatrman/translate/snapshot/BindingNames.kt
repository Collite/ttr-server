// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.snapshot

import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode

/**
 * What of a model a binding names. The model holds a declaration without its package, and beside it says in which one
 * it stands; a binding may write that package, and the kind of its target, `shop.db.dbo.table.t_sale`. This is the one
 * lookup of `translate`, `validate` and `metadata`: a name that one of them finds is found by the others.
 */
class BindingNames private constructor(
    private val declared: List<Map<QualifiedName, List<String>>>,
) {
    constructor(declarations: Iterable<Pair<QualifiedName, String>>) :
        this(listOf(declarations.groupBy({ it.first }, { it.second })))

    /** These names and, where none of them is meant, [others]: a view may be written with the word for a table. */
    fun or(others: BindingNames): BindingNames = BindingNames(declared + others.declared)

    /**
     * The declared name that [reference] means: as it is written, without its package if the declaration stands in that
     * one, and then the same two without the kind. So a table whose own name begins with `table.` stays what it is.
     * Null when it means none, or one that is declared twice; [keepMissingBare] keeps a name without a package.
     */
    fun resolve(
        reference: QualifiedName,
        keepMissingBare: Boolean = false,
    ): QualifiedName? {
        for (packages in declared) {
            for (name in listOfNotNull(reference, reference.withoutKind())) {
                packages[name]?.let { matches -> return name.takeIf { matches.size == 1 } }
                if (name.`package`.isEmpty()) continue
                val bare = name.withoutPackage()
                if (packages[bare]?.singleOrNull() == name.`package`) return bare
            }
        }
        return reference.takeIf { keepMissingBare && it.`package`.isEmpty() }
    }

    /** The column [reference] under the table that it means here; as it is written if it means none. */
    fun column(reference: QualifiedName): QualifiedName {
        val table = reference.toBuilder().setName(reference.name.substringBeforeLast('.', "")).build()
        val found = resolve(table) ?: return reference
        return found.toBuilder().setName("${found.name}.${reference.name.substringAfterLast('.')}").build()
    }

    private fun QualifiedName.withoutKind(): QualifiedName? =
        KINDS
            .firstOrNull { schemaCode == SchemaCode.DB && name.startsWith(it) }
            ?.let { toBuilder().setName(name.removePrefix(it)).build() }

    private companion object {
        val KINDS = listOf("table.", "view.")
    }
}

fun QualifiedName.withoutPackage(): QualifiedName =
    if (`package`.isEmpty()) this else toBuilder().clearPackage().build()
