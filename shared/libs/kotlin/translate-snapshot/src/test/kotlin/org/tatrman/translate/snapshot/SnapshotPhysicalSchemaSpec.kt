// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.snapshot

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.meta.v1.DbColumnSummary
import org.tatrman.meta.v1.DbTableDetail
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectDescriptor
import org.tatrman.meta.v1.ObjectEntry
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode

/**
 * SB-ttr-server-P2 · S2.1 T1 (4) (SB-C4, C6): a snapshot table's `db_schema` becomes the translator's
 * `ModelTable.physicalSchema`; proto3's empty string — an unbound table, or a metadata without the field — is null.
 */
class SnapshotPhysicalSchemaSpec :
    StringSpec({
        val studium =
            QualifiedName
                .newBuilder()
                .setSchemaCode(SchemaCode.DB)
                .setNamespace("dbo")
                .setName("Studium")
                .build()

        fun handle(detail: DbTableDetail.Builder) =
            SnapshotModelHandle.from(
                ModelSnapshot
                    .newBuilder()
                    .addObjects(
                        ObjectEntry
                            .newBuilder()
                            .setObjectDescriptor(
                                ObjectDescriptor
                                    .newBuilder()
                                    .setQualifiedName(studium)
                                    .setSchemaCode(SchemaCode.DB)
                                    .setKind("table")
                                    .setLocalName(studium.name),
                            ).setTable(
                                detail.addColumns(
                                    DbColumnSummary
                                        .newBuilder()
                                        .setName("id")
                                        .setDataType("int")
                                        .setNullable(false),
                                ),
                            ),
                    ).build(),
            )

        fun physicalSchema(detail: DbTableDetail.Builder): String? =
            handle(detail).tables(SchemaCode.DB, "dbo").getValue(studium).physicalSchema

        "(4) db_schema empty is no physical schema, and a bound one is passed verbatim" {
            physicalSchema(DbTableDetail.newBuilder()) shouldBe null
            physicalSchema(DbTableDetail.newBuilder().setDbSchema("")) shouldBe null
            physicalSchema(DbTableDetail.newBuilder().setDbSchema("   ")) shouldBe null
            physicalSchema(DbTableDetail.newBuilder().setDbSchema("X").setDatabase("Univerzita")) shouldBe "X"
            physicalSchema(DbTableDetail.newBuilder().setDbSchema("Virtualni_Univerzita")) shouldBe
                "Virtualni_Univerzita"
        }
    })
