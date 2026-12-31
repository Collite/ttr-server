// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.snapshot

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldMatch
import org.tatrman.meta.v1.DbTableDetail
import org.tatrman.meta.v1.DbViewDetail
import org.tatrman.meta.v1.EntityDetail
import org.tatrman.meta.v1.ModelDescriptor
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectDescriptor
import org.tatrman.meta.v1.ObjectEntry
import org.tatrman.plan.v1.ColumnRef
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWrites
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.translate.snapshot.SnapshotModelHandle.Lead

/** The name of a model, and where a model sends a table. */
class ModelNameSpec :
    StringSpec({
        fun name(
            schema: SchemaCode,
            namespace: String,
            name: String,
        ): QualifiedName =
            QualifiedName
                .newBuilder()
                .setSchemaCode(schema)
                .setNamespace(namespace)
                .setName(name)
                .build()

        fun db(
            namespace: String,
            table: String,
        ) = name(SchemaCode.DB, namespace, table)

        fun entry(
            name: QualifiedName,
            pack: String = "shop",
        ) = ObjectEntry
            .newBuilder()
            .setObjectDescriptor(
                ObjectDescriptor
                    .newBuilder()
                    .setQualifiedName(name)
                    .setLocalName(name.name)
                    .setPackageName(pack),
            )

        fun table(
            namespace: String,
            table: String,
            dbSchema: String = "",
            database: String = "",
            pack: String = "shop",
        ): ObjectEntry =
            entry(db(namespace, table).toBuilder().setPackage(pack).build(), pack)
                .setTable(DbTableDetail.newBuilder().setDbSchema(dbSchema).setDatabase(database))
                .build()

        fun view(
            namespace: String,
            view: String,
        ): ObjectEntry = entry(db(namespace, view)).setView(DbViewDetail.getDefaultInstance()).build()

        fun entity(name: String): ObjectEntry =
            entry(name(SchemaCode.ER, "entity", name)).setEntity(EntityDetail.getDefaultInstance()).build()

        fun model(vararg entries: ObjectEntry): ModelSnapshot =
            ModelSnapshot
                .newBuilder()
                .setModel(ModelDescriptor.newBuilder().setVersion("v1"))
                .addAllObjects(entries.toList())
                .build()

        fun tables(vararg entries: ObjectEntry) = ModelName.tablesOf(model(*entries))

        "one model in two orders has one name" {
            val entries = arrayOf(table("dbo", "a", "x"), table("dbo", "b"), view("dbo", "c"), entity("e"))
            tables(*entries) shouldBe tables(*entries.reversedArray())
            ModelName.settingsOf(linkedSetOf("p", "q"), linkedSetOf("e", "f"), linkedSetOf("e", "f")) shouldBe
                ModelName.settingsOf(linkedSetOf("q", "p"), linkedSetOf("f", "e"), linkedSetOf("f", "e"))
        }

        "another schema, another database, another table and another kind each give another name" {
            val sums =
                listOf(
                    tables(table("dbo", "a", "x", "base")),
                    tables(table("dbo", "a", "y", "base")),
                    tables(table("dbo", "a", "x", "other")),
                    tables(table("dbo", "a", "", "base")),
                    tables(table("sales", "a", "x", "base")),
                    tables(table("dbo", "b", "x", "base")),
                    tables(table("dbo", "a", "x", "base"), table("dbo", "b")),
                    tables(table("dbo", "a")),
                    tables(view("dbo", "a")),
                    tables(),
                )
            sums.toSet().size shouldBe sums.size
        }

        "what is no table does not count: a new entity or a finished query is no other place for a table" {
            tables(table("dbo", "a"), entity("e")) shouldBe tables(table("dbo", "a"))
        }

        "names that would run together stay apart" {
            tables(table("ab", "c")) shouldNotBe tables(table("a", "bc"))
            tables(table("dbo", "a", "1:x")) shouldNotBe tables(table("dbo", "a", "", "1:x"))
            ModelName.settingsOf(setOf("a"), emptySet(), emptySet()) shouldNotBe
                ModelName.settingsOf(emptySet(), setOf("a"), emptySet())
        }

        "another placement gives another name, by its setting and by what it leads to" {
            fun settings(
                model: ModelSnapshot,
                vararg entities: String,
            ): String {
                val placed = entities.toSet()
                val handle = SnapshotModelHandle.from(model, placedEntities = placed)
                return ModelName.settingsOf(emptySet(), placed, handle.placedNames)
            }
            val both = model(entity("note"), entity("task"))
            settings(both, "note") shouldNotBe settings(both, "note", "task")
            settings(both, "note") shouldNotBe settings(model(entity("task")), "note")
            settings(both, "note") shouldBe settings(model(entity("note")), "note")
        }

        "the name has the version and two sums" {
            ModelName("a;b", tables(), ModelName.settingsOf(emptySet(), emptySet(), emptySet())).toString() shouldMatch
                "a;b;[0-9a-f]{16};[0-9a-f]{16}"
        }

        "a table leads to the schema it is bound to; letter case does not count" {
            val handle = SnapshotModelHandle.from(model(table("dbo", "Note", "archive"), table("sales", "note")))
            handle.leadsOf(db("DBO", "note")) shouldBe listOf(Lead(db("dbo", "Note"), "archive", placed = false))
            handle.leadsOf(db("sales", "note")) shouldBe listOf(Lead(db("sales", "note"), null, placed = false))
            handle.leadsOf(db("", "note")) shouldContainExactlyInAnyOrder
                listOf(Lead(db("dbo", "Note"), "archive", false), Lead(db("sales", "note"), null, false))
            handle.leadsOf(db("other", "note")).shouldBeEmpty()
            handle.leadsOf(db("dbo", "nothing")).shouldBeEmpty()
        }

        "a placed entity leads to its own table in every schema, but not where a real table has its name" {
            val handle =
                SnapshotModelHandle.from(
                    model(entity("note"), table("dbo", "note", "archive")),
                    placedEntities = setOf("note"),
                )
            val placed = Lead(db("", "note"), null, placed = true)
            handle.leadsOf(db("anywhere", "note")) shouldBe listOf(placed)
            handle.leadsOf(db("dbo", "note")) shouldBe listOf(Lead(db("dbo", "note"), "archive", placed = false))
        }

        "two packages declare one table: the last one in the model leads, and the order is in the answer" {
            val old = table("dbo", "note", "old", pack = "a")
            val new = table("dbo", "note", "new", pack = "b")

            fun leads(vararg entries: ObjectEntry) =
                SnapshotModelHandle.from(model(*entries)).leadsOf(db("dbo", "note")).map { it.boundTo }
            leads(old, new) shouldBe listOf("new", "old")
            leads(new, old) shouldBe listOf("old", "new")
            leads(old, table("dbo", "note", "old", pack = "b")) shouldBe listOf("old")
        }

        "the tables of a plan: read, written, and without a schema code" {
            fun scan(table: QualifiedName) =
                PlanNode
                    .newBuilder()
                    .setTableScan(
                        TableScanNode
                            .newBuilder()
                            .setTable(table)
                            .addOutputColumns(ColumnRef.newBuilder().setName("id")),
                    ).build()
            val note = setOf(db("dbo", "note"))
            tableNamesIn(scan(db("dbo", "note"))) shouldBe note
            tableNamesIn(scan(name(SchemaCode.SCHEMA_CODE_UNSPECIFIED, "dbo", "note"))) shouldBe note
            tableNamesIn(
                PlanNode
                    .newBuilder()
                    .setRowWrites(
                        RowWrites
                            .newBuilder()
                            .addRows(RowWrite.newBuilder().setTarget(db("dbo", "note")))
                            .addRows(RowWrite.newBuilder().setTarget(db("dbo", "task"))),
                    ).build(),
            ) shouldBe setOf(db("dbo", "note"), db("dbo", "task"))
        }
    })
