// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.mssql.pipeline

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.toList
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.translate.v1.UnparseResponse
import org.tatrman.worker.mssql.client.TranslatorClient
import org.tatrman.worker.mssql.connection.ConnectionConfig
import org.tatrman.worker.mssql.connection.ConnectionPoolManager
import org.tatrman.worker.v1.ExecuteRequest

/** Translate is asked for SQL from the model that the plan was checked with. */
class CheckedModelSpec :
    StringSpec({
        "a read carries the name as it came, or none" {
            val table =
                QualifiedName
                    .newBuilder()
                    .setSchemaCode(SchemaCode.DB)
                    .setNamespace("dbo")
                    .setName("note")
            val shop =
                ConnectionConfig(
                    id = "shop",
                    jdbcUrl = "jdbc:sqlserver://nope:1433;databaseName=X",
                    username = "u",
                    password = "p",
                    database = "X",
                )
            for (checked in listOf("1;v7;0011223344556677", "")) {
                val requests = mutableListOf<UnparseRequest>()
                val translate =
                    object : TranslatorClient {
                        override suspend fun probe() = Unit

                        // Refused, so that no connection is asked for.
                        override suspend fun unparse(request: UnparseRequest): UnparseResponse {
                            requests += request
                            return UnparseResponse
                                .newBuilder()
                                .addMessages(ResponseMessage.newBuilder().setSeverity(Severity.ERROR))
                                .build()
                        }
                    }
                ExecutePipeline(
                    ConnectionPoolManager(mapOf("shop" to shop)),
                    translate,
                    ExecutePipeline.ExecutionLimits(100, 1000, 30, 60, 1048576),
                ).execute(
                    ExecuteRequest
                        .newBuilder()
                        .setPlan(PlanNode.newBuilder().setTableScan(TableScanNode.newBuilder().setTable(table)))
                        .setConnectionId("shop")
                        .setCheckedModel(checked)
                        .build(),
                ).toList()
                requests.map { it.checkedModel to it.modelName } shouldBe listOf(checked to "")
            }
        }
    })
