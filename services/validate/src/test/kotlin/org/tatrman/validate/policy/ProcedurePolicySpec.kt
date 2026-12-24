// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.policy

import com.typesafe.config.ConfigFactory
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProcedureArg
import org.tatrman.plan.v1.ProcedureCall
import org.tatrman.plan.v1.ProcedureOut
import org.tatrman.plan.v1.ProjectNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.security.v1.EvaluatePoliciesResponse
import org.tatrman.validate.client.LocalPolicyClient
import org.tatrman.validate.client.SecurityClient
import org.tatrman.validate.client.StaticMetadataClient
import org.tatrman.validate.grpc.ValidateServiceImpl
import org.tatrman.validate.stages.LlmGuard
import org.tatrman.validate.stages.RuleEnforcer
import org.tatrman.validate.stages.SecurityApplier
import org.tatrman.validate.v1.ValidateRequest
import org.tatrman.validate.v1.ValidateResponse
import org.tatrman.validate.v1.ValidationOptions

/** Who may execute a procedure: the caller a rule names, and no one else. */
class ProcedurePolicySpec :
    StringSpec({
        "a caller with the rule's role passes, and the node comes back as it was sent" {
            val answer = service(rule()).call(roles = listOf("reader", "releaser"))
            answer.plan shouldBe procedure()
            answer.messagesList.shouldBeEmpty()
            answer.securityAppliedList.shouldBeEmpty()
        }

        "a call is recorded with its connection and name, never with the value of an argument" {
            val context = service(rule()).call(roles = listOf("releaser")).context
            val used = context.usedObjectsList.single()
            used.kind shouldBe "procedure"
            used.qualifiedName shouldBe "shop/sales.release_order"
            context.toString() shouldNotContain SECRET
        }

        "without a rule for the caller the procedure is denied, with the reason" {
            val releaser = listOf("releaser")
            val cases =
                listOf(
                    Triple("no rule at all", service(), releaser),
                    Triple("a rule for another role", service(rule()), listOf("reader")),
                    Triple("a caller without roles", service(rule()), emptyList()),
                    Triple("the administrator's role alone", service(rule()), listOf("query-platform-admin")),
                    Triple("a role in another letter case", service(rule()), listOf("Releaser")),
                    Triple("another connection", service(rule(connection = "shop2")), releaser),
                    Triple("the connection in another letter case", service(rule(connection = "Shop")), releaser),
                    Triple("the name in another letter case", service(rule(name = "sales.Release_Order")), releaser),
                    Triple("another schema", service(rule(name = "stock.release_order")), releaser),
                )
            for ((case, service, roles) in cases) {
                withClue(case) {
                    val reason = service.denied(roles = roles).status.description!!
                    reason shouldContain "sales.release_order"
                    reason shouldContain "shop"
                    reason shouldNotContain SECRET
                }
            }
        }

        "an administrator who asks for no security is still denied, and allowed only by the rule" {
            service(rule()).denied(roles = listOf("query-platform-admin"), applySecurity = false)
            service(rule())
                .call(roles = listOf("query-platform-admin", "releaser"), applySecurity = false)
                .plan shouldBe procedure()
        }

        "a rule on a table grants no procedure" {
            for (match in listOf(
                """{ type = "all" }""",
                """{ type = "exact", qname = "db.sales.release_order" }""",
                """{ type = "namespace", schema = "db", namespace = "sales" }""",
            )) {
                withClue(match) {
                    service("""{ id = "rows", roles = ["releaser"], match $match, $PREDICATE }""")
                        .denied(roles = listOf("releaser"))
                }
            }
        }

        "a rule on a procedure neither narrows nor grants a table of the same name" {
            val name =
                QualifiedName
                    .newBuilder()
                    .setSchemaCode(SchemaCode.DB)
                    .setNamespace("sales")
                    .setName("release_order")
            val table = PlanNode.newBuilder().setTableScan(TableScanNode.newBuilder().setTable(name)).build()
            val rows = """{ id = "rows", match { type = "exact", qname = "db.sales.release_order" }, $PREDICATE }"""
            for (roles in listOf(listOf("reader"), listOf("releaser"))) {
                service(rule()).call(table, roles).securityAppliedList.shouldBeEmpty()
                service(rule(), rows)
                    .call(table, roles)
                    .securityAppliedList
                    .map { it.ruleId } shouldBe listOf("rows")
            }
        }

        "a call under another node is denied whatever the rules say" {
            val nested = PlanNode.newBuilder().setProject(ProjectNode.newBuilder().setInput(procedure())).build()
            for (applySecurity in listOf(true, false)) {
                service(rule()).denied(nested, listOf("releaser", "query-platform-admin"), applySecurity)
            }
        }

        "a caller without a name is refused before the policy" {
            val answer = service(rule()).call(roles = listOf("releaser"), user = "")
            answer.hasPlan() shouldBe false
            answer.messagesList.single().code shouldBe "identity"
        }

        "an engine that says nothing about the procedure grants nothing" {
            serviceOver { EvaluatePoliciesResponse.newBuilder().setContext(it.context).build() }
                .denied(roles = listOf("releaser"))
        }

        "row caps and strict coercion leave the node alone" {
            val options =
                ValidationOptions
                    .newBuilder()
                    .setApplySecurity(true)
                    .setEnforceTopN(true)
                    .setStrictCoercion(true)
            service(rule())
                .validate(request(procedure(), listOf("releaser")).toBuilder().setOptions(options).build())
                .plan shouldBe procedure()
        }

        "a rule loads beside the row policies" {
            val rows = """{ id = "rows", match { type = "all" }, $PREDICATE }"""
            val described = rule(more = """description = "d",""")
            val config = ConfigFactory.parseString("validate.policies = [ $rows, $described ]")
            PolicyConfigLoader.load(config).map { it.id } shouldBe listOf("rows")
            PolicyConfigLoader.loadProcedures(config) shouldBe
                listOf(ProcedureRule("may_release", "shop", "sales.release_order", listOf("releaser"), "d"))
            PolicyConfigLoader.loadProcedures(ConfigFactory.empty()).shouldBeEmpty()
        }

        "a rule that could not mean what it says is refused when the rules load" {
            fun match(fields: String) =
                """{ id = "may_release", roles = ["r"], match { type = "procedure", $fields } }"""
            val cases =
                listOf(
                    rule(more = "$PREDICATE,") to "predicate",
                    rule(more = "predicate = null,") to "predicate",
                    rule(more = """column-rules = [ { column = "a", action = "deny" } ],""") to "column-rules",
                    rule(more = """exempt-roles = ["x"],""") to "exempt-roles",
                    rule(more = """subject-attribute = "tenant_id",""") to "subject-attribute",
                    rule(more = """role = ["x"],""") to "role",
                    rule(name = "release_order") to "schema.name",
                    rule(name = "shop.sales.release_order") to "schema.name",
                    rule(name = "sales.") to "schema.name",
                    rule(name = "sales. release_order") to "schema.name",
                    rule(connection = "") to "connection",
                    rule(connection = " shop") to "connection",
                    rule(roles = "[]") to "roles",
                    """{ id = "x", match { type = "procedure", connection = "c", name = "a.b" } }""" to "roles",
                    """{ roles = ["r"], match { type = "procedure", connection = "c", name = "a.b" } }""" to "id",
                    match("""name = "a.b"""") to "connection",
                    match("""connection = "c"""") to "name",
                    match("""connection = "c", name = "a.b", schema = "db"""") to "schema",
                )
            for ((hocon, reason) in cases) {
                withClue(hocon) {
                    val config = ConfigFactory.parseString("validate.policies = [ $hocon ]")
                    shouldThrow<PolicyConfigException> { PolicyConfigLoader.loadProcedures(config) }
                        .message!! shouldContain reason
                }
            }
        }
    })

private const val SECRET = "order-4711"
private const val PREDICATE = """predicate { type = "eq", column = "a", value { kind = "literal", value = "a" } }"""

private fun rule(
    roles: String = """["releaser"]""",
    connection: String = "shop",
    name: String = "sales.release_order",
    more: String = "",
) = """{ id = "may_release", roles = $roles, $more
        match { type = "procedure", connection = "$connection", name = "$name" } }"""

private fun procedure(): PlanNode =
    PlanNode
        .newBuilder()
        .setProcedureCall(
            ProcedureCall
                .newBuilder()
                .setConnection("shop")
                .setProcedure("sales.release_order")
                .addArgs(
                    ProcedureArg.newBuilder().setName("p_order").setValue(Literal.newBuilder().setStringValue(SECRET)),
                ).addOuts(ProcedureOut.newBuilder().setName("released_at").setType("datetime"))
                .setCodeOut("result_code"),
        ).build()

private fun service(vararg rules: String): ValidateServiceImpl {
    val config = ConfigFactory.parseString("validate.policies = [ ${rules.joinToString()} ]")
    val registry = PolicyRegistry(PolicyConfigLoader.load(config), PolicyConfigLoader.loadProcedures(config))
    return serviceOver(LocalPolicyClient(PolicyEngine(registry)))
}

private fun serviceOver(client: SecurityClient) =
    ValidateServiceImpl(
        SecurityApplier(client),
        RuleEnforcer(serviceDefault = 30),
        LlmGuard(enabled = false),
        StaticMetadataClient(""),
    )

private fun request(
    plan: PlanNode,
    roles: List<String>,
    applySecurity: Boolean = true,
    user: String = "eva",
): ValidateRequest =
    ValidateRequest
        .newBuilder()
        .setPlan(plan)
        .setContext(PipelineContext.newBuilder().setUserId(user).addAllAuthRoles(roles))
        .setOptions(ValidationOptions.newBuilder().setApplySecurity(applySecurity))
        .build()

private suspend fun ValidateServiceImpl.call(
    plan: PlanNode = procedure(),
    roles: List<String>,
    applySecurity: Boolean = true,
    user: String = "eva",
): ValidateResponse = validate(request(plan, roles, applySecurity, user))

private suspend fun ValidateServiceImpl.denied(
    plan: PlanNode = procedure(),
    roles: List<String>,
    applySecurity: Boolean = true,
): StatusRuntimeException =
    shouldThrow<StatusRuntimeException> { call(plan, roles, applySecurity) }
        .also { it.status.code shouldBe Status.Code.PERMISSION_DENIED }
