// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.policy

import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigResolveOptions
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.security.v1.EvaluatePoliciesRequest
import org.tatrman.security.v1.EvaluatePoliciesResponse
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

        fun name(
            code: SchemaCode,
            namespace: String,
            name: String,
            pkg: String = "",
        ) = QualifiedName
            .newBuilder()
            .setSchemaCode(code)
            .setNamespace(namespace)
            .setName(name)
            .setPackage(pkg)
            .build()

        suspend fun evaluate(
            engine: PolicyEngine,
            table: QualifiedName,
            vararg roles: String,
        ) = engine.evaluatePolicies(
            EvaluatePoliciesRequest
                .newBuilder()
                .setContext(PipelineContext.newBuilder().setUserId("fixture-user").addAllAuthRoles(roles.toList()))
                .setPlan(
                    PlanNode.newBuilder().setTableScan(TableScanNode.newBuilder().setTable(table)),
                ).build(),
        )

        suspend fun evaluate(
            engine: PolicyEngine,
            entity: String,
            vararg roles: String,
        ) = evaluate(engine, name(SchemaCode.ER, "entity", entity), *roles)

        fun EvaluatePoliciesResponse.refused() = messagesList.any { it.code == PolicyEngine.ACCESS_DENIED }

        // `bundle_files` stands for a table that no rule names, `ops_runs` for what the operator's lists read.
        // A model gives its tables a package or none.
        val ownTables =
            listOf(
                "automation" to listOf("runs", "deployments", "approvals", "bundle_files", "ops_runs"),
                "engine" to listOf("act_ru_variable"),
                "pgmq" to listOf("meta"),
            ).flatMap { (schema, tables) ->
                tables.flatMap { table ->
                    listOf("", "automation.ops").map { name(SchemaCode.DB, schema, table, it) }
                }
            }

        "the ops entities are for the configured ops role alone, and nobody else gets an empty answer" {
            val engine = PolicyEngine(PolicyRegistry(policies(listOf(fixtureRole))))
            val entities =
                listOf("run", "deployment", "step", "effect", "decision", "review_item", "callback") +
                    "admission_refusal"
            for (entity in entities) {
                withClue(entity) {
                    val refused = evaluate(engine, entity, "analyst")
                    refused.refused() shouldBe true
                    refused.predicatesCount shouldBe 0
                    val allowed = evaluate(engine, entity, fixtureRole)
                    allowed.refused() shouldBe false
                    allowed.predicatesCount shouldBe 0
                }
            }
        }

        "empty role config refuses all callers and preserves owning-world predicates" {
            val rules = policies(emptyList())
            val worldPolicy =
                DefaultPolicies.erCustomerRegionIsolation.copy(
                    tableMatch = TableMatcher.Exact(name(SchemaCode.ER, "entity", "obligation")),
                )
            val engine = PolicyEngine(PolicyRegistry(rules + worldPolicy))
            evaluate(engine, "run", fixtureRole).refused() shouldBe true
            evaluate(engine, "deployment", fixtureRole).refused() shouldBe true
            evaluate(engine, "obligation").refused() shouldBe true
        }

        "an entity of the estate's own is not touched" {
            val engine = PolicyEngine(PolicyRegistry(policies(listOf(fixtureRole))))
            for (entity in listOf("approvals", "obligation", "state_history", "fixture_verdict")) {
                withClue(entity) {
                    val answer = evaluate(engine, entity, "workflow")
                    answer.refused() shouldBe false
                    answer.predicatesCount shouldBe 0
                }
            }
        }

        "every table of the service's own schemas is for the configured ops role alone" {
            val engine = PolicyEngine(PolicyRegistry(policies(listOf(fixtureRole))))
            for (table in ownTables) {
                withClue(table.namespace) { evaluate(engine, table, "analyst").refused() shouldBe true }
                evaluate(engine, table).refused() shouldBe true
                val allowed = evaluate(engine, table, "analyst", fixtureRole)
                allowed.refused() shouldBe false
                allowed.predicatesCount shouldBe 0
            }
        }

        "without a configured role nobody reads the service's own tables" {
            val engine = PolicyEngine(PolicyRegistry(policies(emptyList())))
            for (table in ownTables) {
                withClue(table.namespace) { evaluate(engine, table, fixtureRole).refused() shouldBe true }
            }
        }

        "a table of another schema is not touched" {
            val engine = PolicyEngine(PolicyRegistry(policies(listOf(fixtureRole))))
            for (table in listOf(
                name(SchemaCode.DB, "dbo", "release_verdict"),
                name(SchemaCode.DB, "cz", "state_history"),
                name(SchemaCode.DB, "dbo", "runs"),
            )) {
                val answer = evaluate(engine, table, "analyst")
                answer.refused() shouldBe false
                answer.predicatesCount shouldBe 0
            }
        }
    })
