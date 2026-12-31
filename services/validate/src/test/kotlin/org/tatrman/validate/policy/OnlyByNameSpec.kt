// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.policy

import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigResolveOptions
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.tatrman.meta.v1.DbTableDetail
import org.tatrman.meta.v1.EntityDetail
import org.tatrman.meta.v1.GetSnapshotResponse
import org.tatrman.meta.v1.ModelDescriptor
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectDescriptor
import org.tatrman.meta.v1.ObjectEntry
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.RowWriteOp
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.validate.client.LocalPolicyClient
import org.tatrman.validate.client.StaticMetadataClient
import org.tatrman.validate.grpc.ValidateServiceImpl
import org.tatrman.validate.stages.LlmGuard
import org.tatrman.validate.stages.RuleEnforcer
import org.tatrman.validate.stages.SecurityApplier
import org.tatrman.validate.v1.ValidateRequest
import org.tatrman.validate.v1.ValidateResponse
import org.tatrman.validate.v1.ValidationOptions
import java.io.File

/** A rule on a schema in which no connection opens, `only-by-name`: what it leaves alone, and what it still refuses. */
class OnlyByNameSpec :
    StringSpec({
        fun name(
            schemaCode: SchemaCode,
            namespace: String,
            name: String,
        ): QualifiedName =
            QualifiedName
                .newBuilder()
                .setSchemaCode(schemaCode)
                .setNamespace(namespace)
                .setName(name)
                .build()

        fun table(
            schema: String,
            name: String,
        ) = name(SchemaCode.DB, schema, name)

        fun entry(
            qname: QualifiedName,
            pack: String,
        ): ObjectEntry.Builder =
            ObjectEntry.newBuilder().setObjectDescriptor(
                ObjectDescriptor
                    .newBuilder()
                    .setQualifiedName(qname)
                    .setLocalName(qname.name)
                    .setPackageName(pack),
            )

        /** A table whose schema in the model is bound to the [dbSchema] of the database; to none when it is empty. */
        fun bound(
            qname: QualifiedName,
            dbSchema: String = "",
            pack: String = "shop",
        ): ObjectEntry = entry(qname, pack).setTable(DbTableDetail.newBuilder().setDbSchema(dbSchema)).build()

        /** An entity without a binding: the model gives its table no schema. */
        fun unbound(name: String): ObjectEntry =
            entry(name(SchemaCode.ER, "entity", name), "shop").setEntity(EntityDetail.getDefaultInstance()).build()

        fun model(vararg entries: ObjectEntry): ModelSnapshot =
            ModelSnapshot
                .newBuilder()
                .setModel(ModelDescriptor.newBuilder().setVersion("m1"))
                .addAllObjects(entries.toList())
                .build()

        val runs = table("automation", "runs")
        val archived = table("archive", "runs")
        val note = table("", "note")
        val orders = table("sales", "orders")
        val snapshot = model(bound(runs), bound(archived), bound(orders), unbound("note"))

        fun registry(policies: String) = PolicyRegistry(PolicyConfigLoader.load(ConfigFactory.parseString(policies)))

        fun service(
            policies: String,
            of: ModelSnapshot = snapshot,
        ): ValidateServiceImpl {
            val registry = registry(policies)
            return ValidateServiceImpl(
                securityApplier = SecurityApplier(LocalPolicyClient(PolicyEngine(registry))),
                ruleEnforcer = RuleEnforcer(serviceDefault = 30),
                llmGuard = LlmGuard(enabled = false),
                metadataClient = StaticMetadataClient("m1"),
                relationPlacer =
                    RelationPlacer(registry) {
                        GetSnapshotResponse
                            .newBuilder()
                            .setEtag("m1")
                            .setSnapshot(of)
                            .build()
                    },
            )
        }

        fun read(table: QualifiedName): PlanNode =
            PlanNode.newBuilder().setTableScan(TableScanNode.newBuilder().setTable(table)).build()

        fun write(table: QualifiedName): PlanNode =
            PlanNode
                .newBuilder()
                .apply { rowWritesBuilder.addRowsBuilder().setTarget(table).setOp(RowWriteOp.INSERT) }
                .build()

        fun ValidateServiceImpl.ask(
            plan: PlanNode,
            vararg roles: String,
        ): ValidateResponse =
            runBlocking {
                validate(
                    ValidateRequest
                        .newBuilder()
                        .setPlan(plan)
                        .setContext(
                            PipelineContext
                                .newBuilder()
                                .setUserId("svc-workflow")
                                .setModelVersion("m1")
                                .addAllAuthRoles(roles.toList()),
                        ).setOptions(ValidationOptions.newBuilder().setApplySecurity(true))
                        .build(),
                )
            }

        fun ValidateResponse.codes() = messagesList.map { it.code }

        fun ValidateServiceImpl.refuses(
            table: QualifiedName,
            code: String,
        ) {
            for ((lane, plan) in mapOf("read" to read(table), "written" to write(table))) {
                withClue("$lane: ${table.namespace}.${table.name}") {
                    val answer = ask(plan)
                    answer.hasPlan() shouldBe false
                    answer.codes().first() shouldBe
                        if (code == COVERED && lane == "written") "write_under_row_policy" else code
                    ask(plan, "keeper").hasPlan() shouldBe true
                }
            }
        }

        fun ValidateServiceImpl.lets(table: QualifiedName) {
            for ((lane, plan) in mapOf("read" to read(table), "written" to write(table))) {
                withClue("$lane: ${table.namespace}.${table.name}") {
                    val answer = ask(plan)
                    answer.codes() shouldNotContain UNDECIDED
                    answer.hasPlan() shouldBe true
                    ask(plan, "keeper").hasPlan() shouldBe true
                }
            }
        }

        /** Who has the role `keeper` is exempt; nobody has the attribute, so the rule closes what it covers. */
        fun closed(
            match: String,
            id: String = "r",
        ) = """{ id = "$id", exempt-roles = ["keeper"], match { $match }
              predicate { type = "eq", column = "id", value { kind = "user-attr", attribute = "nobody_has_it" } } }"""

        fun rules(vararg rules: String) = "validate.policies = [ ${rules.joinToString(",\n")} ]"

        fun onSchema(schema: String) = """type = "namespace", schema = "db", namespace = "$schema" """

        val plain = onSchema("automation")
        val word = "$plain, only-by-name = true"

        "an entity without a binding, for a workflow under the rule: refused without the word, not with it" {
            service(rules(closed(plain))).refuses(note, UNDECIDED)
            service(rules(closed("$plain, only-by-name = false"))).refuses(note, UNDECIDED)
            service(rules(closed(word))).lets(note)
        }

        "a table of the same name in another schema: refused without the word, not with it" {
            service(rules(closed(plain))).refuses(archived, UNDECIDED)
            service(rules(closed(word))).lets(archived)
        }

        "the tables of the schema itself are covered in either case, however they are written" {
            for (match in listOf(plain, word, """$word, namespace = "Automation" """)) {
                service(rules(closed(match))).refuses(runs, COVERED)
                service(rules(closed(match))).refuses(table("AUTOMATION", "Runs"), COVERED)
                service(rules(closed(match))).lets(orders)
            }
        }

        "a rule that narrows is one with the word too" {
            val rows =
                rules(
                    """{ id = "r", match { $word }, predicate { type = "eq", column = "state"
                      value { kind = "literal", value = "only-open", literal-type = "text" } } }""",
                )
            ("only-open" in service(rows).ask(read(runs)).plan.toString()) shouldBe true
            service(rows).ask(read(archived)).plan shouldBe read(archived)
            service(rows).ask(read(note)).plan shouldBe read(note)
        }

        "with the word, a table that the model binds to the schema by another name is refused" {
            // One has a namesake in the rule's schema, the other a name that is not in it.
            for (name in listOf("runs", "tasks")) {
                for (dbSchema in listOf("automation", "AUTOMATION")) {
                    withClue("$name in $dbSchema") {
                        val of = model(bound(runs), bound(orders), bound(table("ops", name), dbSchema))
                        service(rules(closed(word)), of).refuses(table("ops", name), UNDECIDED)
                        service(rules(closed(word)), of).refuses(table("OPS", name.uppercase()), UNDECIDED)
                        service(rules(closed(word)), of).lets(orders)
                    }
                }
                for (dbSchema in listOf("", " ", "ops_data", "automation2")) {
                    withClue("$name in '$dbSchema'") {
                        val of = model(bound(runs), bound(table("ops", name), dbSchema))
                        service(rules(closed(word)), of).lets(table("ops", name))
                    }
                }
            }
        }

        "with the word, an entity without a binding is refused when a table of its name is bound to the schema" {
            // A connection that opens in `dbo` reads `dbo.note` for it, and that is the rule's schema.
            for (name in listOf("note", "NOTE")) {
                val archivedNote = table("archive", "note")
                val of = model(unbound("note"), bound(table("dbo", name), "Automation"), bound(archivedNote))
                service(rules(closed(word)), of).refuses(note, UNDECIDED)
                // One with a schema of its own is read there.
                service(rules(closed(word)), of).lets(archivedNote)
                service(rules(closed(word)), of)
                    .ask(read(note))
                    .messagesList
                    .single()
                    .humanMessage shouldContain "has no schema in the model"
            }
            for (dbSchema in listOf("", "ops_data")) {
                val of = model(bound(runs), unbound("note"), bound(table("dbo", "note"), dbSchema))
                service(rules(closed(word)), of).lets(note)
                service(rules(closed(word)), of).lets(table("dbo", "note"))
            }
        }

        "without the word such a table is refused as well, with a namesake or without" {
            val of =
                model(
                    bound(runs),
                    bound(table("ops", "runs"), "automation"),
                    bound(table("ops", "tasks"), "automation"),
                )
            service(rules(closed(plain)), of).refuses(table("ops", "runs"), UNDECIDED)
            service(rules(closed(plain)), of).refuses(table("ops", "tasks"), UNDECIDED)
        }

        "a table that two packages declare is refused when one of them binds it to the schema" {
            val ops = table("ops", "tasks")
            for (entries in listOf("" to "automation", "automation" to "", "automation" to "ops_data")) {
                val of = model(bound(ops, entries.first, "a"), bound(ops, entries.second, "b"))
                service(rules(closed(word)), of).refuses(ops, UNDECIDED)
            }
        }

        "the refusal says what it is about" {
            val ops = table("ops", "tasks")
            val refused = service(rules(closed(word)), model(bound(ops, "automation"))).ask(read(ops))
            refused.messagesList.single().humanMessage shouldContain "the model binds the schema of 'tasks' to it"
            refused.messagesList.single().humanMessage shouldContain "It is not a missing right"
        }

        "of several rules each is looked at by itself" {
            val exact = closed("""type = "exact", qname = "db.sales.orders" """, "exact")
            val onSales = closed("""${onSchema("sales")}, only-by-name = true""", "sales")
            for (both in listOf(
                rules(closed(word, "says"), closed(plain, "silent"), exact),
                rules(exact, closed(plain, "silent"), closed(word, "says")),
            )) {
                for (table in listOf(note, archived)) {
                    service(both).refuses(table, UNDECIDED)
                    service(both)
                        .ask(read(table))
                        .messagesList
                        .single()
                        .humanMessage shouldContain "'silent'"
                }
            }
            val all = rules(closed(word), onSales, exact)
            service(all).lets(note)
            service(all).lets(archived)
            service(all).refuses(runs, COVERED)
            service(all).refuses(orders, COVERED)
            // An exact rule on the same name is not decided by the word of the other one.
            service(rules(closed(word), closed("""type = "exact", qname = "db.automation.runs" """, "exact")))
                .refuses(archived, UNDECIDED)
            service(rules(closed(word), closed("""type = "exact", qname = "db.automation.note" """, "exact")))
                .refuses(note, UNDECIDED)
            // The second rule finds what the first one leaves.
            val of = model(bound(table("ops", "tasks"), "sales"))
            service(rules(closed(word), onSales), of).refuses(table("ops", "tasks"), UNDECIDED)
        }

        "the log at a new model names what the rule leaves undecided, and nothing else" {
            val ops = table("ops", "tasks")
            val of = model(bound(runs), bound(archived), bound(ops, "Automation"), unbound("note"))
            registry(rules(closed(plain))).rulesWithNamesakes(ModelNames.of(of)).values.toList() shouldContainExactly
                listOf(listOf(archived, ops))
            registry(rules(closed(word))).rulesWithNamesakes(ModelNames.of(of)).values.toList() shouldContainExactly
                listOf(listOf(ops))
            registry(rules(closed(word))).rulesWithNamesakes(ModelNames.of(snapshot)).shouldBeEmpty()
        }

        "the word where it says nothing refuses the start and names the rule" {
            val exact = """type = "exact", qname = "db.automation.runs" """
            val wrong =
                listOf("true", "false").flatMap { value ->
                    listOf(
                        closed("$exact, only-by-name = $value"),
                        closed("""type = "all", only-by-name = $value"""),
                        closed("""type = "namespace", schema = "er", namespace = "entity", only-by-name = $value"""),
                        closed("""type = "namespace", schema = "obj", namespace = "query", only-by-name = $value"""),
                        // Beside the match and not in it.
                        closed(plain).replace("exempt-roles", "only-by-name = $value, exempt-roles"),
                    )
                } +
                    listOf("\"true\"", "yes", "1", "null", "[true]", "{ a = true }").map {
                        closed("$plain, only-by-name = $it")
                    }
            for (rule in wrong) {
                withClue(rule) {
                    val refused = shouldThrow<PolicyConfigException> { registry(rules(rule)) }.message.orEmpty()
                    refused shouldContain "policy 'r'"
                    refused shouldContain "only-by-name"
                }
            }
            val procedure =
                """{ id = "r", roles = ["a"], match { type = "procedure", connection = "shop"
                  name = "sales.release", only-by-name = true } }"""
            shouldThrow<PolicyConfigException> {
                PolicyConfigLoader.loadProcedures(ConfigFactory.parseString(rules(procedure)))
            }.message.orEmpty() shouldContain "only-by-name"
        }

        "automation's own rules: with the word the estate's entities are answered, the service's tables never" {
            val offered = File("../automation/src/main/resources/ops/policies.conf")

            fun offered(onlyByName: Boolean?) =
                ConfigFactory
                    .parseFile(offered)
                    .resolveWith(
                        ConfigFactory.parseMap(
                            mapOf("automationOpsRoles" to listOf("keeper")) +
                                listOfNotNull(onlyByName?.let { "automationOpsOnlyByName" to it }),
                        ),
                        ConfigResolveOptions.noSystem(),
                    ).root()
                    .render()

            val entities = listOf("obligation", "state_history", "release_verdict", "approvals")
            val own = listOf(runs, table("engine", "act_ru_variable"), table("pgmq", "meta"))
            val estate = table("cz", "deployments")
            val of =
                model(
                    *entities.map(::unbound).toTypedArray(),
                    *own.map { bound(it) }.toTypedArray(),
                    bound(table("automation", "deployments")),
                    bound(estate),
                    bound(table("x", "queues"), "pgmq"),
                )
            for (said in listOf(null, true)) {
                val rules = service(offered(said), of)
                for (table in own) rules.refuses(table, COVERED)
                for (table in entities.map { table("", it) } + estate) {
                    if (said == true) rules.lets(table) else rules.refuses(table, UNDECIDED)
                }
            }
            service(offered(true), of).refuses(table("x", "queues"), UNDECIDED)
        }
    }) {
    private companion object {
        const val UNDECIDED = "relation_undecided"
        const val COVERED = "access_denied"
    }
}
