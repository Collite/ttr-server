// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.policy

import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigResolveOptions
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.security.v1.EvaluatePoliciesRequest
import java.io.File

class AutomationOpsFragmentSpec :
    StringSpec({
        val source = File("../automation/src/main/resources/ops/policies.conf")
        val fixtureRole = "fixture-ops"

        fun policies(roles: List<String>) =
            PolicyConfigLoader.load(
                ConfigFactory.parseFile(source).resolveWith(
                    if (roles.isEmpty()) {
                        ConfigFactory.empty()
                    } else {
                        ConfigFactory.parseMap(mapOf("automationOpsRoles" to roles))
                    },
                    ConfigResolveOptions.noSystem(),
                ),
            )

        suspend fun evaluate(
            engine: PolicyEngine,
            entity: String,
            vararg roles: String,
        ) = engine.evaluatePolicies(
            EvaluatePoliciesRequest
                .newBuilder()
                .setContext(PipelineContext.newBuilder().setUserId("fixture-user").addAllAuthRoles(roles.toList()))
                .setPlan(
                    PlanNode.newBuilder().setTableScan(
                        TableScanNode.newBuilder().setTable(
                            QualifiedName
                                .newBuilder()
                                .setSchemaCode(
                                    SchemaCode.ER,
                                ).setNamespace("entity")
                                .setName(entity),
                        ),
                    ),
                ).build(),
        )

        "only the configured ops role bypasses the ops table restriction" {
            val engine = PolicyEngine(PolicyRegistry(policies(listOf(fixtureRole))))
            for (entity in listOf("run", "deployment", "approvals")) {
                val denied =
                    evaluate(engine, entity, "analyst")
                        .predicatesList
                        .single()
                        .predicate.function
                denied.operation shouldBe "and"
                val eq = denied.operandsList.first()
                val negated = denied.operandsList.last().function
                negated.operation shouldBe "not"
                negated.operandsList.single() shouldBe eq
                evaluate(engine, entity, fixtureRole).predicatesCount shouldBe 0
            }
        }

        "empty role config restricts all callers and preserves owning-world predicates" {
            val rules = policies(emptyList())
            val worldPolicy =
                DefaultPolicies.erCustomerRegionIsolation.copy(
                    tableMatch =
                        TableMatcher.Exact(
                            QualifiedName
                                .newBuilder()
                                .setSchemaCode(SchemaCode.ER)
                                .setNamespace("entity")
                                .setName("obligation")
                                .build(),
                        ),
                )
            val engine = PolicyEngine(PolicyRegistry(rules + worldPolicy))
            evaluate(engine, "run", fixtureRole).predicatesCount shouldBe 1
            evaluate(engine, "obligation").messagesList.any { it.code == "access_denied" } shouldBe true
            evaluate(engine, "state_history").predicatesCount shouldBe 0
            evaluate(engine, "fixture_verdict").predicatesCount shouldBe 0
        }
    })
