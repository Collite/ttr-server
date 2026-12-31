// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.snapshot

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.tatrman.meta.v1.AttributeDetail
import org.tatrman.meta.v1.DbTableDetail
import org.tatrman.meta.v1.DbViewDetail
import org.tatrman.meta.v1.EntityDetail
import org.tatrman.meta.v1.Er2DbAttributeMappingDetail
import org.tatrman.meta.v1.Er2DbEntityMappingDetail
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectDescriptor
import org.tatrman.meta.v1.ObjectEntry
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translator.framework.EntityMapping
import java.io.File

/** A binding may write the package and the kind of what it names; `shared/testdata/bindings/ways.tsv` has the ways. */
class BindingWaysSpec :
    StringSpec({
        class Way(
            val name: String,
            val entityPack: String,
            val tablePack: String,
            val entity: String,
            val target: String,
        )

        val ways =
            File(checkNotNull(System.getProperty("bindingWays")))
                .readLines()
                .filterNot { it.startsWith("#") || it.isBlank() }
                .map { it.split('\t') }
                .map { (name, entityPack, tablePack, entity, target) ->
                    Way(name, entityPack, tablePack, entity, target)
                }

        /** As metadata sends what a binding writes: the package apart, the kind left in the name. */
        fun named(written: String): QualifiedName {
            val (schema, code) =
                if ("er.entity." in written) "er.entity" to SchemaCode.ER else "db.dbo" to SchemaCode.DB
            return QualifiedName
                .newBuilder()
                .setSchemaCode(code)
                .setNamespace(schema.substringAfter('.'))
                .setName(written.substringAfter("$schema."))
                .setPackage(written.substringBefore("$schema.").trimEnd('.'))
                .build()
        }

        fun entry(
            name: QualifiedName,
            pack: String,
        ): ObjectEntry.Builder =
            ObjectEntry.newBuilder().setObjectDescriptor(
                ObjectDescriptor
                    .newBuilder()
                    .setQualifiedName(name)
                    .setLocalName(name.name)
                    .setPackageName(pack),
            )

        val sale = named("er.entity.sale")
        val table = named("db.dbo.t_sale")

        fun tableIn(
            pack: String,
            name: QualifiedName = table,
        ) = entry(name, pack).setTable(DbTableDetail.getDefaultInstance()).build()

        fun attribute(
            name: String,
            pack: String,
        ) = entry(named("er.entity.sale.$name"), pack)
            .setAttribute(AttributeDetail.newBuilder().setEntity(sale).setType("text"))
            .build()

        fun bound(
            entity: String,
            target: String,
            view: Boolean = false,
        ): ObjectEntry {
            val detail = Er2DbEntityMappingDetail.newBuilder().setEntity(named(entity))
            if (view) detail.setView(named(target)) else detail.setTable(named(target))
            return ObjectEntry.newBuilder().setEr2DbEntityMapping(detail).build()
        }

        fun model(
            pack: String,
            vararg entries: ObjectEntry,
        ): SnapshotModelHandle =
            SnapshotModelHandle.from(
                ModelSnapshot
                    .newBuilder()
                    .addObjects(entry(sale, pack).setEntity(EntityDetail.getDefaultInstance()))
                    .addAllObjects(entries.toList())
                    .build(),
            )

        for (way in ways) {
            "${way.name}: the entity leads to its table" {
                model(way.entityPack, tableIn(way.tablePack), bound(way.entity, way.target))
                    .entityMapping(sale) shouldBe EntityMapping.ToTable(table)
            }

            "${way.name}: an attribute leads to its column, and one over an expression is left out" {
                fun mapped(name: String) =
                    Er2DbAttributeMappingDetail.newBuilder().setAttribute(named("${way.entity}.$name"))
                val handle =
                    model(
                        way.entityPack,
                        tableIn(way.tablePack),
                        bound(way.entity, way.target),
                        attribute("note", way.entityPack),
                        attribute("label", way.entityPack),
                        ObjectEntry
                            .newBuilder()
                            .setEr2DbAttributeMapping(mapped("note").setColumn(named("${way.target}.o_note")))
                            .build(),
                        // metadata sends an expression with the target unset
                        ObjectEntry.newBuilder().setEr2DbAttributeMapping(mapped("label")).build(),
                    )
                handle.attributeColumnRenames(sale) shouldBe mapOf("note" to "o_note")
                handle.attributes(sale).map { it.name } shouldContainExactlyInAnyOrder listOf("note")
            }
        }

        fun column(
            attribute: String,
            target: String,
        ): ObjectEntry =
            ObjectEntry
                .newBuilder()
                .setEr2DbAttributeMapping(
                    Er2DbAttributeMappingDetail
                        .newBuilder()
                        .setAttribute(named(attribute))
                        .setColumn(named(target)),
                ).build()

        "an attribute bound to two columns is left out, and the others are not" {
            val handle =
                model(
                    "shop",
                    tableIn("shop"),
                    bound("er.entity.sale", "db.dbo.t_sale"),
                    attribute("id", "shop"),
                    attribute("note", "shop"),
                    column("er.entity.sale.id", "db.dbo.t_sale.o_id"),
                    column("er.entity.sale.note", "db.dbo.t_sale.o_note"),
                    column("er.entity.sale.note", "db.dbo.t_sale.remark"),
                )
            handle.attributes(sale).map { it.name } shouldBe listOf("id")
            handle.attributeColumnRenames(sale) shouldBe mapOf("id" to "o_id")
        }

        "two bindings of an attribute to one column are one, however they write it" {
            val handle =
                model(
                    "shop",
                    tableIn("shop"),
                    bound("er.entity.sale", "db.dbo.t_sale"),
                    attribute("note", "shop"),
                    column("er.entity.sale.note", "db.dbo.t_sale.o_note"),
                    column("shop.er.entity.sale.note", "shop.db.dbo.table.t_sale.o_note"),
                )
            handle.attributes(sale).map { it.name } shouldBe listOf("note")
            handle.attributeColumnRenames(sale) shouldBe mapOf("note" to "o_note")
        }

        "a view is found with its kind, and by the word for a table too" {
            val name = named("db.dbo.v_sale")
            val view = entry(name, "shop").setView(DbViewDetail.getDefaultInstance()).build()
            val written = listOf("db.dbo.v_sale", "shop.db.dbo.v_sale", "db.dbo.view.v_sale", "shop.db.dbo.view.v_sale")
            for (target in written) {
                for (asView in listOf(true, false)) {
                    withClue("$target, as a view: $asView") {
                        model("shop", view, bound("er.entity.sale", target, asView)).entityMapping(sale) shouldBe
                            EntityMapping.ToTable(name)
                    }
                }
            }
        }

        "a table whose own name begins with the kind stays what it is" {
            val own = named("db.dbo.table.t_sale")
            for (target in listOf("db.dbo.table.t_sale", "shop.db.dbo.table.t_sale")) {
                model("shop", tableIn("shop"), tableIn("shop", own), bound("er.entity.sale", target))
                    .entityMapping(sale) shouldBe EntityMapping.ToTable(own)
            }
        }

        "the table of another package is not taken, with the kind or without" {
            for (target in listOf("other.db.dbo.t_sale", "other.db.dbo.table.t_sale")) {
                withClue(target) {
                    model("shop", tableIn("shop"), bound("er.entity.sale", target)).entityMapping(sale) shouldBe null
                }
            }
        }

        "the binding of an entity of another package is none of this one" {
            for (target in listOf("db.dbo.t_sale", "shop.db.dbo.table.t_sale")) {
                withClue(target) {
                    model("shop", tableIn("shop"), bound("other.er.entity.sale", target)).entityMapping(sale) shouldBe
                        null
                }
            }
        }

        "a target that the model does not have keeps its name when it is bare, as before" {
            model("shop", bound("er.entity.sale", "db.dbo.missing")).entityMapping(sale) shouldBe
                EntityMapping.ToTable(named("db.dbo.missing"))
        }
    })
