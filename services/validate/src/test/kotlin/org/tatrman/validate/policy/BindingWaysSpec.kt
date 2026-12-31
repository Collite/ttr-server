// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.policy

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.meta.v1.DbTableDetail
import org.tatrman.meta.v1.EntityDetail
import org.tatrman.meta.v1.Er2DbEntityMappingDetail
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectDescriptor
import org.tatrman.meta.v1.ObjectEntry
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import java.io.File

/**
 * An entity is bound for `validate` in each way in which it is bound for `translate`: only an entity without a binding
 * owns a table of its own name. The ways are in `shared/testdata/bindings/ways.tsv`.
 */
class BindingWaysSpec :
    StringSpec({
        fun name(
            code: SchemaCode,
            namespace: String,
            name: String,
            pack: String = "",
        ): QualifiedName =
            QualifiedName
                .newBuilder()
                .setSchemaCode(code)
                .setNamespace(namespace)
                .setName(name)
                .setPackage(pack)
                .build()

        val sale = name(SchemaCode.ER, "entity", "sale")
        val table = name(SchemaCode.DB, "dbo", "t_sale")
        val placed = name(SchemaCode.DB, "", "sale")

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

        fun names(
            pack: String,
            tablePack: String,
            vararg bindings: Er2DbEntityMappingDetail,
        ): ModelNames {
            val model =
                ModelSnapshot
                    .newBuilder()
                    .addObjects(entry(sale, pack).setEntity(EntityDetail.getDefaultInstance()))
                    .addObjects(entry(table, tablePack).setTable(DbTableDetail.getDefaultInstance()))
            for (binding in bindings) model.addObjects(ObjectEntry.newBuilder().setEr2DbEntityMapping(binding))
            return ModelNames.of(model.build())
        }

        "without a binding the entity owns a table of its name" {
            names("shop", "shop").place(placed) shouldBe placed
        }

        val ways =
            File(checkNotNull(System.getProperty("bindingWays")))
                .readLines()
                .filterNot { it.startsWith("#") || it.isBlank() }
                .map { it.split('\t') }
        for ((way, entityPack, tablePack, entity, target) in ways) {
            "$way: the entity is bound and owns none" {
                val front = entity.substringBefore("er.entity.").trimEnd('.')
                val binding =
                    Er2DbEntityMappingDetail
                        .newBuilder()
                        .setEntity(name(SchemaCode.ER, "entity", "sale", front))
                        .setTable(
                            name(
                                SchemaCode.DB,
                                "dbo",
                                target.substringAfter("db.dbo."),
                                target.substringBefore("db.dbo.").trimEnd('.'),
                            ),
                        ).build()
                val names = names(entityPack, tablePack, binding)
                names.place(placed) shouldBe null
                names.place(table) shouldBe table
            }
        }

        "an entity that is bound to two tables is bound, and owns none" {
            val to =
                listOf("t_sale", "table.t_other").map { target ->
                    Er2DbEntityMappingDetail
                        .newBuilder()
                        .setEntity(sale)
                        .setTable(name(SchemaCode.DB, "dbo", target))
                        .build()
                }
            names("shop", "shop", *to.toTypedArray()).place(placed) shouldBe null
        }

        "the binding of an entity of another package binds none here" {
            val other =
                Er2DbEntityMappingDetail
                    .newBuilder()
                    .setEntity(name(SchemaCode.ER, "entity", "sale", "other"))
                    .setTable(table)
                    .build()
            names("shop", "shop", other).place(placed) shouldBe placed
        }
    })
