// SPDX-License-Identifier: Apache-2.0
package org.tatrman.dispatch.grpc

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import org.tatrman.dispatch.client.WorkerClient
import org.tatrman.dispatch.registry.WorkerEntry
import org.tatrman.dispatch.registry.WorkerRegistry
import org.tatrman.dispatch.sticky.StickyRegistry
import org.tatrman.dispatch.v1.DispatchRequest
import org.tatrman.dispatch.v1.WorkerHealthStatus
import org.tatrman.dispatch.world.WorldConfig
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWriteOp
import org.tatrman.plan.v1.RowWrites
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.worker.v1.ConnectionInfo
import org.tatrman.worker.v1.ExecuteRequest
import org.tatrman.worker.v1.GetCapabilitiesResponse
import org.tatrman.worker.v1.ResultBatch

/** The name of the model that a plan was checked with goes on to the worker as it came. */
class CheckedModelDispatchSpec :
    StringSpec({
        fun table(namespace: String): QualifiedName =
            QualifiedName
                .newBuilder()
                .setSchemaCode(SchemaCode.DB)
                .setNamespace(namespace)
                .setName("note")
                .build()

        class Worker : WorkerClient {
            val sent = mutableListOf<ExecuteRequest>()

            override suspend fun getCapabilities(): GetCapabilitiesResponse =
                GetCapabilitiesResponse
                    .newBuilder()
                    .addSupportedConnections("shop")
                    .addConnections(ConnectionInfo.newBuilder().setConnectionId("shop").setDefaultSchema("public"))
                    .build()

            override fun execute(request: ExecuteRequest): Flow<ResultBatch> {
                sent += request
                return flowOf(
                    ResultBatch
                        .newBuilder()
                        .setIsFirst(true)
                        .setIsLast(true)
                        .build(),
                )
            }

            override fun close() = Unit
        }

        "with a read, also one whose tables get the connection's schema, and with rows to write" {
            val plans =
                mapOf(
                    "a read" to
                        PlanNode
                            .newBuilder()
                            .setTableScan(TableScanNode.newBuilder().setTable(table("dbo")))
                            .build(),
                    "a read without a schema" to
                        PlanNode.newBuilder().setTableScan(TableScanNode.newBuilder().setTable(table(""))).build(),
                    "a write" to
                        PlanNode
                            .newBuilder()
                            .setRowWrites(
                                RowWrites.newBuilder().addRows(
                                    RowWrite.newBuilder().setTarget(table("dbo")).setOp(RowWriteOp.INSERT),
                                ),
                            ).build(),
                )
            for ((what, plan) in plans) {
                for (checked in listOf("1;v7;0011223344556677", "anything else", "")) {
                    withClue("$what '$checked'") {
                        val worker = Worker()
                        val registry = WorkerRegistry()
                        registry.seed(
                            listOf(
                                WorkerEntry(
                                    endpoint = "worker:9000",
                                    roleHint = "postgres",
                                    client = worker,
                                    capabilities = worker.getCapabilities(),
                                    health = WorkerHealthStatus.HEALTHY,
                                    lastPolled = null,
                                    consecutiveFailures = 0,
                                ),
                            ),
                        )
                        val world = WorldConfig(defaultConnection = "shop", patterns = emptyList())
                        DispatchServiceImpl(registry, StickyRegistry(), world)
                            .dispatch(
                                DispatchRequest
                                    .newBuilder()
                                    .setPlan(plan)
                                    .setConnectionId("shop")
                                    .setCheckedModel(checked)
                                    .build(),
                            ).toList()
                            .flatMap { it.messagesList }
                            .shouldBeEmpty()
                        worker.sent.single().checkedModel shouldBe checked
                    }
                }
            }
        }
    })
