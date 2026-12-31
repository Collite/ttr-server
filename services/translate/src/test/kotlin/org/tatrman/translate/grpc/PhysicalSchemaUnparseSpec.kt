// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.grpc

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.meta.v1.DbColumnSummary
import org.tatrman.meta.v1.DbTableDetail
import org.tatrman.meta.v1.GetSnapshotResponse
import org.tatrman.meta.v1.ModelDescriptor
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectDescriptor
import org.tatrman.meta.v1.ObjectEntry
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.model.MetadataServiceModelHandleProvider
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translate.v1.UnparseRequest

/**
 * SB-ttr-server-P2 · S2.1 T1 (5) (SB-C5, C6, C7, C8): a table the snapshot binds to a physical schema is written under it
 * by `UnparseFromRelNode` for SQL Server and for Postgres, through the translate service's own path (metadata snapshot →
 * [MetadataServiceModelHandleProvider] → translate-snapshot → the translator). Unbound, Postgres writes the bare name.
 */
class PhysicalSchemaUnparseSpec :
    StringSpec({
        suspend fun service(dbSchema: String?): TranslatorServiceImpl {
            val studium =
                QualifiedName
                    .newBuilder()
                    .setSchemaCode(SchemaCode.DB)
                    .setNamespace("dbo")
                    .setName("Studium")
                    .build()
            val detail =
                DbTableDetail
                    .newBuilder()
                    .addColumns(
                        DbColumnSummary
                            .newBuilder()
                            .setName("id")
                            .setDataType("int")
                            .setNullable(false),
                    ).addColumns(DbColumnSummary.newBuilder().setName("nazev").setDataType("varchar(90)"))
                    .addPrimaryKey("id")
            if (dbSchema != null) detail.setDatabase("Univerzita").setDbSchema(dbSchema)
            val response =
                GetSnapshotResponse
                    .newBuilder()
                    .setEtag("v1")
                    .setSnapshot(
                        ModelSnapshot
                            .newBuilder()
                            .setModel(ModelDescriptor.newBuilder().setId("university").setVersion("v1"))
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
                                    ).setTable(detail),
                            ),
                    ).build()
            val provider = MetadataServiceModelHandleProvider(getSnapshot = { response })
            provider.refreshOnce()
            return TranslatorServiceImpl(provider)
        }

        suspend fun TranslatorServiceImpl.sql(dialect: SqlDialect): String {
            val parsed =
                parseToRelNode(
                    ParseRequest
                        .newBuilder()
                        .setSource("SELECT id, nazev FROM Studium WHERE id > 10")
                        .setSourceLanguage(Language.SQL)
                        .setTargetSchema(SchemaCode.DB)
                        .build(),
                )
            parsed.messagesList shouldHaveSize 0
            val unparsed =
                unparseFromRelNode(
                    UnparseRequest
                        .newBuilder()
                        .setPlan(parsed.plan)
                        .setTargetLanguage(Language.SQL)
                        .setTargetDialect(dialect)
                        .build(),
                )
            unparsed.messagesList shouldHaveSize 0
            return unparsed.output
        }

        "(5) a bound table is written with its schema, for tsql and for Postgres; an unbound one as before" {
            val bound = service("Virtualni_Univerzita")
            val unbound = service(null)

            val mssql = bound.sql(SqlDialect.MSSQL)
            mssql shouldContain "[Virtualni_Univerzita].[Studium]"
            mssql shouldNotContain "[dbo]."
            // Unbound (and a snapshot from a metadata without the field): the handle, as before (SB-C7).
            unbound.sql(SqlDialect.MSSQL) shouldContain "[dbo].[Studium]"
            // Nothing else in the SQL moves (SB-C5).
            mssql shouldBe unbound.sql(SqlDialect.MSSQL).replace("[dbo].[Studium]", "[Virtualni_Univerzita].[Studium]")

            val postgres = bound.sql(SqlDialect.POSTGRESQL)
            postgres shouldContain "\"Virtualni_Univerzita\".\"Studium\""
            val bare = unbound.sql(SqlDialect.POSTGRESQL)
            bare shouldNotContain "dbo"
            postgres shouldBe bare.replace("\"Studium\"", "\"Virtualni_Univerzita\".\"Studium\"")
        }
    })
