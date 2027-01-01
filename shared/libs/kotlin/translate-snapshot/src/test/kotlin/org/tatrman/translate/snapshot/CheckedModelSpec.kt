// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.snapshot

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.tatrman.meta.v1.DbTableDetail
import org.tatrman.meta.v1.DbViewDetail
import org.tatrman.meta.v1.EntityDetail
import org.tatrman.meta.v1.ModelDescriptor
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectDescriptor
import org.tatrman.meta.v1.ObjectEntry
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWrites
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.StoreNode
import org.tatrman.plan.v1.TableScanNode

/** The name of the model that a plan was checked with, which two services make each by itself. */
class CheckedModelSpec :
    StringSpec({
        fun db(
            namespace: String,
            name: String,
        ): QualifiedName =
            QualifiedName
                .newBuilder()
                .setSchemaCode(SchemaCode.DB)
                .setNamespace(namespace)
                .setName(name)
                .build()

        fun entry(
            name: QualifiedName,
            pack: String,
        ) = ObjectEntry
            .newBuilder()
            .setObjectDescriptor(ObjectDescriptor.newBuilder().setQualifiedName(name).setPackageName(pack))

        fun table(
            name: QualifiedName,
            dbSchema: String,
            database: String = "",
            pack: String = "",
        ): ObjectEntry =
            entry(name, pack)
                .setTable(DbTableDetail.newBuilder().setDbSchema(dbSchema).setDatabase(database))
                .build()

        fun QualifiedName.of(pack: String): QualifiedName = toBuilder().setPackage(pack).build()

        fun model(
            version: String,
            entries: List<ObjectEntry>,
        ): ModelSnapshot =
            ModelSnapshot
                .newBuilder()
                .setModel(ModelDescriptor.newBuilder().setVersion(version))
                .addAllObjects(entries)
                .build()

        val fixed =
            listOf(
                table(db("dbo", "note"), "archive", pack = "shop"),
                table(db("sales", "order").of("shop"), "Sales", "erp"),
                table(db("dbo", "poznámka"), ""),
                table(db("dbo", "note"), "", pack = "stock"),
                entry(db("dbo", "open_note"), "shop").setView(DbViewDetail.getDefaultInstance()).build(),
                entry(
                    QualifiedName
                        .newBuilder()
                        .setSchemaCode(SchemaCode.ER)
                        .setName("e")
                        .build(),
                    "shop",
                ).setEntity(EntityDetail.getDefaultInstance())
                    .build(),
            )

        // The sum was made by another program from the same five tables, and not by this code. When this case is red,
        // what the name says has changed: raise CHECKED_FORM, and put the new form and the new sum here.
        "a fixed model has a fixed name" {
            ModelName.checked(model("v7", fixed)) shouldBe "1;v7;e648c55568d9b1c2"
            ModelName.checked(model("v7", fixed.reversed())) shouldBe "1;v7;e648c55568d9b1c2"
        }

        "it is the same whether it is made from the snapshot or from the model's own name" {
            val snapshot = model("a;b", fixed)
            val name = ModelName("a;b", ModelName.tablesOf(snapshot), "whatever translate adds")
            name.checked shouldBe ModelName.checked(snapshot)
        }

        "another version and another binding each give another name; what is no table does not count" {
            val name = ModelName.checked(model("v7", fixed))
            ModelName.checked(model("v8", fixed)) shouldNotBe name
            ModelName.checked(model("v7", fixed.drop(1) + table(db("dbo", "note"), "other", pack = "shop"))) shouldNotBe
                name
            ModelName.checked(model("v7", fixed.dropLast(1))) shouldBe name
        }

        "the form of a name: this one is none to speak of, and another is told" {
            ModelName.otherForm(ModelName.checked("a;b", "c")) shouldBe null
            ModelName.otherForm("2;v7;e648c55568d9b1c2") shouldBe "2"
            // What translate names its own model, and what no service of ours writes.
            ModelName.otherForm("v7;0011223344556677;0011223344556677") shouldBe "v7"
            ModelName.otherForm("nothing") shouldBe "nothing"
        }

        "a write leads to the declaration without a package, wherever it stands; without one it has no own lead" {
            val note = db("dbo", "note")

            fun handle(vararg entries: ObjectEntry) = SnapshotModelHandle.from(model("v1", entries.toList()))
            val a = table(note.of("a"), "s1")
            val b = table(note.of("b"), "s2")
            for (entries in listOf(listOf(table(note, "s3"), a, b), listOf(a, b, table(note, "s3")))) {
                handle(*entries.toTypedArray()).writeLeadOf(note)?.boundTo shouldBe "s3"
            }
            handle(a, b).writeLeadOf(note) shouldBe null
            // Exactly its name: letter case counts here.
            handle(table(db("dbo", "Note"), "s3")).writeLeadOf(note) shouldBe null
        }

        "the tables that a plan writes to" {
            val scan =
                PlanNode
                    .newBuilder()
                    .setTableScan(TableScanNode.newBuilder().setTable(db("dbo", "note")))
                    .build()
            writtenNamesIn(scan).shouldBeEmpty()
            writtenNamesIn(
                PlanNode
                    .newBuilder()
                    .setStore(StoreNode.newBuilder().setTarget(db("dbo", "copy")).setInput(scan))
                    .build(),
            ) shouldBe setOf(db("dbo", "copy"))
            val rows = listOf("note", "task", "note").map { RowWrite.newBuilder().setTarget(db("dbo", it)).build() }
            writtenNamesIn(
                PlanNode.newBuilder().setRowWrites(RowWrites.newBuilder().addAllRows(rows)).build(),
            ) shouldBe setOf(db("dbo", "note"), db("dbo", "task"))
        }
    })
