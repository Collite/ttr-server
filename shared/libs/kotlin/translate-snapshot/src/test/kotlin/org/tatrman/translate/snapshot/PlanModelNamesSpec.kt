// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.snapshot

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translator.framework.ModelEntity
import org.tatrman.translator.framework.ModelTable

class PlanModelNamesSpec :
    StringSpec({
        fun name(
            schemaCode: SchemaCode,
            namespace: String,
            name: String,
            pack: String = "",
        ): QualifiedName =
            QualifiedName
                .newBuilder()
                .setSchemaCode(schemaCode)
                .setNamespace(namespace)
                .setName(name)
                .setPackage(pack)
                .build()

        val orders = name(SchemaCode.DB, "sales", "orders")
        val order = name(SchemaCode.ER, "entity", "order")
        val mixed = listOf("Twin", "TWIN").map { name(SchemaCode.DB, "sales", it) }
        val handle =
            SnapshotModelHandle(
                tablesByQname = (mixed + orders).associateWith { ModelTable(it, emptyList(), emptyList()) },
                foreignKeys = emptyList(),
                version = "v",
                entitiesByQname = mapOf(order to ModelEntity(order, emptyList())),
            )

        fun scan(table: QualifiedName): PlanNode =
            PlanNode.newBuilder().apply { tableScanBuilder.table = table }.build()

        fun read(table: QualifiedName): QualifiedName = withModelNames(handle, scan(table)).tableScan.table

        "a table gets the model's own name" {
            read(orders) shouldBe orders
            read(name(SchemaCode.DB, "SALES", "Orders")) shouldBe orders
            read(name(SchemaCode.DB, "sales", "orders", pack = "other")) shouldBe orders
            read(name(SchemaCode.SCHEMA_CODE_UNSPECIFIED, "Sales", "orders")) shouldBe orders
        }

        "an entity gets the model's own name" {
            val given = name(SchemaCode.ER, "Entity", "ORDER", "other")
            val plan = PlanNode.newBuilder().apply { scanBuilder.setObject(given) }.build()
            withModelNames(handle, plan).scan.`object` shouldBe order
        }

        "a name the model does not have, or has twice, stays" {
            for ((schema, table) in listOf("sales" to "none", "" to "orders", "sales" to "twin")) {
                val other = name(SchemaCode.DB, schema, table)
                read(other) shouldBe other
            }
            for (twin in mixed) read(twin) shouldBe twin
        }

        "every place of a plan is read: a join, a union, a subquery in an expression, a write" {
            val given = name(SchemaCode.DB, "SALES", "orders")

            fun plan(table: QualifiedName): PlanNode {
                val exists =
                    PlanNode.newBuilder().apply {
                        filterBuilder.input = scan(table)
                        filterBuilder.conditionBuilder.functionBuilder
                            .addOperandsBuilder()
                            .subqueryBuilder.subquery = scan(table)
                    }
                val union = PlanNode.newBuilder().apply { unionBuilder.addInputs(scan(table)).addInputs(exists) }
                return PlanNode
                    .newBuilder()
                    .apply {
                        joinBuilder.setLeft(union).setRight(scan(table))
                    }.build()
            }
            withModelNames(handle, plan(given)) shouldBe plan(orders)

            fun write(table: QualifiedName) =
                PlanNode.newBuilder().apply { rowWritesBuilder.addRowsBuilder().target = table }.build()
            withModelNames(handle, write(given)) shouldBe write(orders)
        }

        "a plan that is right already comes back as it is" {
            val plan = scan(orders)
            (withModelNames(handle, plan) === plan) shouldBe true
        }
    })
