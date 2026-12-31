// SPDX-License-Identifier: Apache-2.0
package org.tatrman.metadata.scope

import org.tatrman.metadata.grpc.toDomain
import org.tatrman.metadata.grpc.toProto
import org.tatrman.ttr.metadata.model.Attribute
import org.tatrman.ttr.metadata.model.AttributeMappingTarget
import org.tatrman.ttr.metadata.model.DbTable
import org.tatrman.ttr.metadata.model.DbView
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.Er2DbAttributeMapping
import org.tatrman.ttr.metadata.model.Er2DbEntityMapping
import org.tatrman.ttr.metadata.model.MappingTarget
import org.tatrman.ttr.metadata.model.ModelObject
import org.tatrman.ttr.metadata.model.QualifiedName
import org.tatrman.ttr.metadata.model.Query

/**
 * What the bindings among [objects] mean, by the lookup that `translate` has, and of the same bindings: [objects] are
 * those of the snapshot, `Model.objectByQname`.
 */
internal class ModelBindings(
    objects: Collection<ModelObject>,
    packageOf: (String) -> String,
) {
    private val entities = objects.filterIsInstance<Entity>().bindingNames(packageOf)
    private val attributes = objects.filterIsInstance<Attribute>().bindingNames(packageOf)
    private val ofTables = objects.filterIsInstance<DbTable>().bindingNames(packageOf)
    private val ofViews = objects.filterIsInstance<DbView>().bindingNames(packageOf)
    private val tables = ofTables.or(ofViews)
    private val views = ofViews.or(ofTables)
    private val queries = objects.filterIsInstance<Query>().bindingNames(packageOf)

    private val byEntity: Map<QualifiedName, List<Er2DbEntityMapping>> =
        objects
            .filterIsInstance<Er2DbEntityMapping>()
            .mapNotNull { mapping -> entities.resolve(mapping.entity.toProto())?.toDomain()?.let { it to mapping } }
            .groupBy({ it.first }, { it.second })

    private val byAttribute: Map<QualifiedName, List<Er2DbAttributeMapping>> =
        objects.filterIsInstance<Er2DbAttributeMapping>().groupBy { it.attribute.copy(`package` = "") }

    fun ofEntity(entity: QualifiedName): List<Er2DbEntityMapping> = byEntity[entity].orEmpty()

    /** The package tells two attributes of one name apart; where it fits none, the name alone counts. */
    fun ofAttribute(attribute: QualifiedName): List<Er2DbAttributeMapping> {
        val named = byAttribute[attribute.copy(`package` = "")].orEmpty()
        return named.filter { attributes.resolve(it.attribute.toProto()) != null }.ifEmpty { named }
    }

    /** [ofEntity], one for each thing that they lead to. With more than one the entity is not read. */
    fun leadsOfEntity(entity: QualifiedName): List<Er2DbEntityMapping> =
        ofEntity(entity).distinctBy {
            (it.target is MappingTarget.SqlQuery) to (target(it.target) ?: it.target.written)
        }

    /** [ofAttribute], one for each column and expression that they lead to. With more than one it is not read. */
    fun leadsOfAttribute(attribute: QualifiedName): List<Er2DbAttributeMapping> =
        ofAttribute(attribute).distinctBy { led(it.target) }

    /** The object that [target] names, or null when the model has none. */
    fun target(target: MappingTarget): QualifiedName? = resolve(target, target.written)

    /** The object that the model has under the name of [target], whatever its package. */
    fun anyPackage(target: MappingTarget): QualifiedName? = resolve(target, target.written.copy(`package` = ""))

    private fun resolve(
        target: MappingTarget,
        name: QualifiedName,
    ): QualifiedName? =
        when (target) {
            is MappingTarget.Table -> tables.resolve(name.toProto())
            is MappingTarget.View -> views.resolve(name.toProto())
            is MappingTarget.SqlQuery -> queries.resolve(name.toProto())
        }?.toDomain()

    /** [target] by the column's own name in the model; as it is written if the model has no table for it. */
    fun led(target: AttributeMappingTarget): AttributeMappingTarget =
        when (target) {
            is AttributeMappingTarget.Column ->
                AttributeMappingTarget.Column(tables.column(target.qname.toProto()).toDomain())
            is AttributeMappingTarget.Expression -> target
        }
}

/** The name that a binding's target writes. */
internal val MappingTarget.written: QualifiedName
    get() =
        when (this) {
            is MappingTarget.Table -> qname
            is MappingTarget.View -> qname
            is MappingTarget.SqlQuery -> qname
        }

/** `er.entity.sale`, with the package in front if the name has one. */
internal fun QualifiedName.scoped(): String = if (`package`.isEmpty()) dotted() else "${`package`}.${dotted()}"
