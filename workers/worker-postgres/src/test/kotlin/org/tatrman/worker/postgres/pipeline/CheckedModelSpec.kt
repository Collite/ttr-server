// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.postgres.pipeline

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWriteOp
import org.tatrman.plan.v1.RowWrites
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.translate.v1.UnparseResponse
import org.tatrman.worker.postgres.client.TranslatorClient
import org.tatrman.worker.postgres.connection.ConnectionPoolManager
import org.tatrman.worker.v1.ExecuteRequest

/** Translate is asked for SQL from the model that the plan was checked with. */
class CheckedModelSpec :
    StringSpec({
        val note =
            QualifiedName
                .newBuilder()
                .setSchemaCode(SchemaCode.DB)
                .setNamespace("dbo")
                .setName("note")
                .build()
        val read = PlanNode.newBuilder().setTableScan(TableScanNode.newBuilder().setTable(note)).build()

        fun write(rows: Int): PlanNode =
            PlanNode
                .newBuilder()
                .setRowWrites(
                    RowWrites.newBuilder().addAllRows(
                        List(rows) {
                            RowWrite
                                .newBuilder()
                                .setTarget(note)
                                .setOp(RowWriteOp.INSERT)
                                .build()
                        },
                    ),
                ).build()

        /** What translate is asked for [plan]. No connection is given out: the asking is over by then. */
        suspend fun asked(
            plan: PlanNode,
            checked: String,
            model: String = "m1",
        ): List<UnparseRequest> {
            val requests = mutableListOf<UnparseRequest>()
            val translate =
                object : TranslatorClient {
                    override suspend fun probe() = Unit

                    override suspend fun unparse(request: UnparseRequest): UnparseResponse {
                        requests += request
                        return UnparseResponse
                            .newBuilder()
                            .setOutput("SELECT 1")
                            .setModelName(model)
                            .build()
                    }
                }
            val pool = mockk<ConnectionPoolManager>()
            every { pool.supportedConnections } returns setOf("shop")
            every { pool.requiresTenantId("shop") } returns false
            every { pool.isReadOnly("shop") } returns false
            every { pool.acquire("shop") } throws IllegalStateException("no database here")
            ExecutePipeline(pool, translate, ExecutePipeline.ExecutionLimits(100, 1000, 30, 60, 1048576))
                .execute(
                    ExecuteRequest
                        .newBuilder()
                        .setPlan(plan)
                        .setConnectionId("shop")
                        .setCheckedModel(checked)
                        .build(),
                ).toList()
                .single()
                .messagesCount shouldBe 1
            return requests
        }

        "a read carries the name as it came, or none" {
            for (checked in listOf("1;v7;0011223344556677", "")) {
                asked(read, checked).map { it.checkedModel to it.modelName } shouldBe listOf(checked to "")
            }
        }

        "the first row of a write carries it, and each other row translate's own name of the first answer" {
            asked(write(3), "1;v7;0011223344556677").map { it.checkedModel to it.modelName } shouldBe
                listOf("1;v7;0011223344556677" to "", "" to "m1", "" to "m1")
            asked(write(1), "1;v7;0011223344556677").map { it.checkedModel to it.modelName } shouldBe
                listOf("1;v7;0011223344556677" to "")
        }

        "a dispatch that gives no name, and a translate that names no model: asked as before" {
            asked(write(3), "").map { it.checkedModel to it.modelName } shouldBe
                listOf("" to "", "" to "m1", "" to "m1")
            asked(write(2), "1;v7;0011223344556677", model = "").map { it.modelName } shouldBe listOf("", "")
        }
    })
