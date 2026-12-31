// SPDX-License-Identifier: Apache-2.0
package org.tatrman.metadata.scope

import org.tatrman.ttr.metadata.model.Attribute
import org.tatrman.ttr.metadata.model.AttributeMappingTarget
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.Mapping
import org.tatrman.ttr.metadata.model.MappingTarget
import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.model.ModelObject
import org.tatrman.ttr.metadata.model.QualifiedName
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LoadWarning
import org.tatrman.ttr.metadata.source.LoadedFile
import org.tatrman.ttr.parser.model.TableDef
import org.tatrman.ttr.parser.model.ViewDef

internal const val BINDING_AMBIGUOUS = "meta/binding-ambiguous"

/**
 * What a load says of its bindings: an entity or an attribute that is bound to two things, and a target whose table two
 * packages declare, unless the binding names the package whose table the load has kept.
 */
internal fun bindingWarnings(
    model: Model,
    files: List<LoadedFile>,
): List<LoadWarning> {
    val packageOf = bindingPackages(files)
    val objects = model.objectByQname()
    val bindings = ModelBindings(objects.values, packageOf)
    val declaring = declaringPackages(files)

    fun warning(
        file: String,
        message: String,
    ) = LoadWarning("bindings", file, 0, 0, "$BINDING_AMBIGUOUS: $message")

    fun twice(
        name: QualifiedName,
        leads: List<Pair<Mapping, String>>,
    ): LoadWarning? {
        if (leads.size < 2) return null
        val ways = leads.joinToString { (mapping, to) -> "'${mapping.qname.name}' leads to $to" }
        return warning(
            leads.last().first.sourceFile,
            "${name.dotted()} is bound more than once: $ways; it cannot be queried until one binding is left",
        )
    }

    val entities =
        objects.values.filterIsInstance<Entity>().mapNotNull { entity ->
            twice(entity.qname, bindings.leadsOfEntity(entity.qname).map { it to it.target.written.scoped() })
        }
    val attributes =
        objects.values.filterIsInstance<Attribute>().mapNotNull { attribute ->
            twice(attribute.qname, bindings.leadsOfAttribute(attribute.qname).map { it to it.target.said() })
        }
    val shared =
        objects.values.filterIsInstance<Entity>().flatMap { bindings.ofEntity(it.qname) }.mapNotNull { mapping ->
            if (mapping.target is MappingTarget.SqlQuery) return@mapNotNull null
            val written = mapping.target.written
            val kept = bindings.anyPackage(mapping.target)?.let(objects::get) ?: return@mapNotNull null
            val said = sharedBy(written, kept, declaring, packageOf) ?: return@mapNotNull null
            warning(mapping.sourceFile, "er2db_entity ${mapping.qname.name}: $said")
        }
    return entities + attributes + shared
}

/**
 * What to say of a target [written], when [kept] is what the model has under its name and several packages declare it;
 * null when nothing is to be said.
 */
internal fun sharedBy(
    written: QualifiedName,
    kept: ModelObject,
    declaring: Map<QualifiedName, Set<String>>,
    packageOf: (String) -> String,
): String? {
    val packages = declaring[kept.qname].orEmpty()
    val own = packageOf(kept.sourceFile)
    if (packages.size < 2 || written.`package` == own) return null
    val names = packages.joinToString(" and ") { "'$it'" }
    val end = if (written.`package`.isEmpty()) "the binding does not say which one it means" else "it is not this one"
    return "${kept.qname.dotted()} is declared by the packages $names; the model keeps that of '$own', and $end"
}

/** The packages that declare each table and each view of [files]; the model keeps one of a name. */
internal fun declaringPackages(files: List<LoadedFile>): Map<QualifiedName, Set<String>> {
    val packages = mutableMapOf<QualifiedName, MutableSet<String>>()
    for (file in files) {
        val schema = file.schemaCode.ifEmpty { "db" }
        val namespace = file.namespace.ifEmpty { "dbo" }
        for (def in file.definitions) {
            if (def !is TableDef && def !is ViewDef) continue
            packages.getOrPut(FileBasedSource.qname(schema, namespace, def.name)) { sortedSetOf() } +=
                file.declaredPackage ?: file.computedPackage
        }
    }
    return packages
}

private fun AttributeMappingTarget.said(): String =
    when (this) {
        is AttributeMappingTarget.Column -> qname.scoped()
        is AttributeMappingTarget.Expression -> "the expression `$raw`"
    }
