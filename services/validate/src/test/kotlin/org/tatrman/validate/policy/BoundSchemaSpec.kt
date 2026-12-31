// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.policy

import com.typesafe.config.ConfigFactory
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.tatrman.meta.v1.DbTableDetail
import org.tatrman.meta.v1.DbViewDetail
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

/** A rule on the schema `jobs`, where the model says which schema of the database a schema of its own stands for. */
class BoundSchemaSpec :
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

        /** The table `schema.name`, whose schema the model binds to [to]; to none when it is empty. */
        fun held(
            table: String,
            to: String = "",
            pack: String = "shop",
        ): ObjectEntry =
            entry(table(table.substringBefore('.'), table.substringAfter('.')), pack)
                .setTable(DbTableDetail.newBuilder().setDbSchema(to))
                .build()

        fun view(table: String): ObjectEntry =
            entry(table(table.substringBefore('.'), table.substringAfter('.')), "shop")
                .setView(DbViewDetail.getDefaultInstance())
                .build()

        /** An entity without a binding: the model gives its table no schema. */
        fun unbound(name: String): ObjectEntry =
            entry(name(SchemaCode.ER, "entity", name), "shop").setEntity(EntityDetail.getDefaultInstance()).build()

        fun model(vararg entries: ObjectEntry): ModelSnapshot =
            ModelSnapshot
                .newBuilder()
                .setModel(ModelDescriptor.newBuilder().setVersion("m1"))
                .addAllObjects(entries.toList())
                .build()

        fun registry(policies: String) = PolicyRegistry(PolicyConfigLoader.load(ConfigFactory.parseString(policies)))

        fun ask(
            policies: String,
            of: ModelSnapshot,
            plan: PlanNode,
            roles: List<String> = emptyList(),
        ): ValidateResponse {
            val registry = registry(policies)
            val service =
                ValidateServiceImpl(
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
            val context =
                PipelineContext
                    .newBuilder()
                    .setUserId("svc-workflow")
                    .setModelVersion("m1")
                    .addAllAuthRoles(roles)
            return runBlocking {
                service.validate(
                    ValidateRequest
                        .newBuilder()
                        .setPlan(plan)
                        .setContext(context)
                        .setOptions(ValidationOptions.newBuilder().setApplySecurity(true))
                        .build(),
                )
            }
        }

        fun lanes(table: QualifiedName): Map<String, PlanNode> =
            mapOf(
                "read" to PlanNode.newBuilder().setTableScan(TableScanNode.newBuilder().setTable(table)).build(),
                "written" to
                    PlanNode
                        .newBuilder()
                        .apply { rowWritesBuilder.addRowsBuilder().setTarget(table).setOp(RowWriteOp.INSERT) }
                        .build(),
            )

        /** Who has the role `keeper` is exempt; nobody has the attribute, so the rule closes what it covers. */
        fun closed(match: String) =
            """validate.policies = [ { id = "r", exempt-roles = ["keeper"], match { $match }
              predicate { type = "eq", column = "id", value { kind = "user-attr", attribute = "nobody_has_it" } } } ]"""

        val plain = """type = "namespace", schema = "db", namespace = "jobs" """
        val word = "$plain, only-by-name = true"
        val either = mapOf("without the word" to closed(plain), "with it" to closed(word))

        /** Refused as undecided, read and written; the exempt role goes on. */
        fun refuses(
            policies: String,
            of: ModelSnapshot,
            table: QualifiedName,
        ) {
            for ((lane, plan) in lanes(table)) {
                withClue("$lane: ${table.namespace}.${table.name}") {
                    val answer = ask(policies, of, plan)
                    answer.messagesList.map { it.code } shouldContainExactly listOf("relation_undecided")
                    answer.hasPlan() shouldBe false
                    ask(policies, of, plan, listOf("keeper")).hasPlan() shouldBe true
                }
            }
        }

        fun covers(
            policies: String,
            of: ModelSnapshot,
            table: QualifiedName,
        ) {
            for ((lane, plan) in lanes(table)) {
                withClue("$lane: ${table.namespace}.${table.name}") {
                    val answer = ask(policies, of, plan)
                    answer.messagesList.first().code shouldBe
                        if (lane == "read") "access_denied" else "write_under_row_policy"
                    answer.hasPlan() shouldBe false
                    ask(policies, of, plan, listOf("keeper")).hasPlan() shouldBe true
                }
            }
        }

        fun lets(
            policies: String,
            of: ModelSnapshot,
            table: QualifiedName,
        ) {
            for ((lane, plan) in lanes(table)) {
                withClue("$lane: ${table.namespace}.${table.name}") {
                    val answer = ask(policies, of, plan)
                    answer.messagesList.map { it.code } shouldNotContain "relation_undecided"
                    answer.hasPlan() shouldBe true
                }
            }
        }

        fun said(
            policies: String,
            of: ModelSnapshot,
            table: QualifiedName,
        ): String =
            ask(policies, of, lanes(table).getValue("read"))
                .messagesList
                .single()
                .humanMessage

        "a table that another schema of the model leads to the rule's schema, though it has no namesake there" {
            for ((clue, rule) in either) {
                for (to in listOf("jobs", "JOBS")) {
                    withClue("$clue, bound to $to") {
                        val of = model(held("jobs.runs"), held("old.tasks", to), held("sales.orders", "sales"))
                        refuses(rule, of, table("old", "tasks"))
                        refuses(rule, of, table("OLD", "Tasks"))
                        covers(rule, of, table("jobs", "runs"))
                        lets(rule, of, table("sales", "orders"))
                    }
                }
            }
        }

        "the rule's own schema bound to another name: what leads to that one is refused" {
            for ((clue, rule) in either) {
                withClue(clue) {
                    val of =
                        model(
                            held("jobs.runs", "work"),
                            held("jobs.tasks", "work"),
                            held("old.tasks", "Work"),
                            held("old.plans", "work"),
                            // The rule's name stays one of its schemas, for a model that binds only a part of it.
                            held("other.steps", "jobs"),
                            held("sales.orders", "sales"),
                        )
                    for (name in listOf("tasks", "plans")) refuses(rule, of, table("old", name))
                    refuses(rule, of, table("other", "steps"))
                    covers(rule, of, table("jobs", "tasks"))
                    lets(rule, of, table("sales", "orders"))
                }
            }
        }

        "two packages that bind the rule's schema differently: each of the two counts" {
            for ((clue, rule) in either) {
                withClue(clue) {
                    val of =
                        model(
                            held("jobs.runs", "work", "a"),
                            held("jobs.runs", "night", "b"),
                            held("old.tasks", "work"),
                            held("older.tasks", "night"),
                            held("sales.orders", "day"),
                        )
                    refuses(rule, of, table("old", "tasks"))
                    refuses(rule, of, table("older", "tasks"))
                    lets(rule, of, table("sales", "orders"))
                }
            }
        }

        "a table that two packages lead to different places is refused when one of them is the rule's" {
            for ((clue, rule) in either) {
                for (places in listOf("work" to "day", "day" to "work", "work" to "", "" to "work")) {
                    withClue("$clue, $places") {
                        val of =
                            model(
                                held("jobs.runs", "work"),
                                held("old.tasks", places.first, "a"),
                                held("old.tasks", places.second, "b"),
                            )
                        refuses(rule, of, table("old", "tasks"))
                    }
                }
            }
        }

        "two schemas whose names differ in letter case alone: the binding of one counts for both" {
            for ((clue, rule) in either) {
                // translate takes one table for the two, and which one is not decided here.
                val pairs =
                    listOf(
                        listOf(held("old.tasks", "jobs"), held("Old.tasks")),
                        listOf(held("old.tasks", "jobs"), held("Old.tasks", "day")),
                        listOf(held("old.tasks", "jobs"), view("Old.tasks")),
                    )
                for (pair in pairs) {
                    for (order in listOf(pair, pair.reversed())) {
                        withClue("$clue, ${order.map { it.objectDescriptor.qualifiedName.namespace }}") {
                            val of = model(held("jobs.runs"), *order.toTypedArray())
                            refuses(rule, of, table("Old", "tasks"))
                            refuses(rule, of, table("old", "tasks"))
                        }
                    }
                }
                withClue("$clue, bound elsewhere") {
                    val of = model(held("jobs.runs"), held("old.tasks", "day"), held("Old.tasks"))
                    lets(rule, of, table("Old", "tasks"))
                    lets(rule, of, table("old", "tasks"))
                }
            }
        }

        "the bindings of the rule's schema count in each letter case in which the rule covers it" {
            // The capital of the Turkish `i` keeps its dot, and `lowercase()` makes two characters of it.
            val small = "i\u015f"
            val capital = "\u0130\u015e"
            for (only in listOf("", ", only-by-name = true")) {
                val rule = closed("""type = "namespace", schema = "db", namespace = "$small"$only """)
                val of =
                    model(held("$capital.runs", "work"), held("old.tasks", "work"), held("sales.orders", "sales"))
                covers(rule, of, table(capital, "runs"))
                refuses(rule, of, table("old", "tasks"))
                lets(rule, of, table("sales", "orders"))
            }
        }

        "a blank at the end of a schema's name does not count" {
            for ((clue, rule) in either) {
                withClue(clue) {
                    refuses(rule, model(held("jobs.runs"), held("old.tasks", "jobs ")), table("old", "tasks"))
                    val of =
                        model(held("jobs.runs", "work "), held("old.tasks", "work"), held("sales.orders", "sales "))
                    refuses(rule, of, table("old", "tasks"))
                    lets(rule, of, table("sales", "orders"))
                }
            }
        }

        "a relation whose schema is bound to nothing counts by the name of that schema, a view too" {
            for ((clue, rule) in either) {
                withClue(clue) {
                    val of =
                        model(
                            held("jobs.runs", "work"),
                            held("Work.tasks"),
                            view("Work.open_tasks"),
                            held("day.tasks"),
                            view("day.open_tasks"),
                        )
                    refuses(rule, of, table("Work", "tasks"))
                    refuses(rule, of, table("Work", "open_tasks"))
                    // The same names in another schema: not in the rule's, and no namesake is.
                    lets(rule, of, table("day", "tasks"))
                    lets(rule, of, table("day", "open_tasks"))
                }
            }
        }

        "a schema that has the name, and is bound elsewhere, goes on" {
            for ((clue, rule) in either) {
                withClue(clue) {
                    val of = model(held("jobs.runs", "work"), held("work.tasks", "archive"))
                    lets(rule, of, table("work", "tasks"))
                }
            }
        }

        "a model that binds nothing: as before" {
            for ((clue, rule) in either) {
                withClue(clue) {
                    val of = model(held("jobs.runs"), held("old.tasks"), held("sales.orders", " "))
                    lets(rule, of, table("old", "tasks"))
                    lets(rule, of, table("sales", "orders"))
                }
            }
        }

        "a relation without a schema, with the word: refused where a namesake leads to the rule's schema" {
            val note = table("", "note")
            for (other in listOf(held("old.note", "Work"), held("work.NOTE"), view("work.note"))) {
                refuses(closed(word), model(held("jobs.runs", "work"), unbound("note"), other), note)
            }
            for (other in listOf(held("old.note", "day"), held("work.note", "day"), held("old.note"))) {
                lets(closed(word), model(held("jobs.runs", "work"), unbound("note"), other), note)
            }
            // The rule's own table of that name is no way in: no connection opens in its schema. That is the word.
            for (to in listOf("", "jobs", "work")) {
                lets(closed(word), model(held("jobs.note", to), unbound("note")), note)
                refuses(closed(plain), model(held("jobs.note", to), unbound("note")), note)
            }
        }

        "an `exact` rule goes by the name of its table, whatever the model binds" {
            val exact = closed("""type = "exact", qname = "db.jobs.tasks" """)
            val of =
                model(
                    held("jobs.tasks", "work"),
                    held("old.tasks", "work"),
                    held("day.tasks", "day"),
                    held("old.plans", "work"),
                )
            covers(exact, of, table("jobs", "tasks"))
            refuses(exact, of, table("old", "tasks"))
            refuses(exact, of, table("day", "tasks"))
            lets(exact, of, table("old", "plans"))
        }

        "the predicate of a rule that narrows is not put on the other table" {
            val rows =
                """validate.policies = [ { id = "r", match { $plain }, predicate { type = "eq", column = "state"
                  value { kind = "literal", value = "only-open", literal-type = "text" } } } ]"""
            val of = model(held("jobs.runs", "work"), held("old.tasks", "work"))
            val answer = ask(rows, of, lanes(table("old", "tasks")).getValue("read"))
            answer.hasPlan() shouldBe false
            answer.messagesList.map { it.code } shouldContainExactly listOf("relation_undecided")
        }

        "the refusal names the schema of the database, and how the relation comes to it" {
            for ((clue, rule) in either) {
                withClue(clue) {
                    val of = model(held("jobs.runs", "work"), held("old.tasks", "Work"), held("work.plans"))
                    said(rule, of, table("old", "tasks")) shouldContain
                        "the model binds the schema of 'tasks' to it: 'Work' in the database"
                    said(rule, of, table("work", "plans")) shouldContain
                        "the model binds to 'work' in the database, and 'plans' is in a schema of that name"
                    said(rule, of, table("work", "plans")) shouldContain "It is not a missing right"
                }
            }
        }

        "the log at a new model: what leads to the rule's schema, and a rule whose schema alone is not bound" {
            fun unseen(vararg entries: ObjectEntry) =
                registry(closed(plain)).rulesOnUnboundSchema(ModelNames.of(model(*entries))).map { it.id }

            val led = model(held("jobs.runs", "work"), held("old.tasks", "work"), held("day.tasks", "day"))
            for (rule in either.values) {
                registry(rule).rulesWithNamesakes(ModelNames.of(led)).values.toList() shouldContainExactly
                    listOf(listOf(table("old", "tasks")))
            }
            unseen(held("jobs.runs"), held("old.tasks", "work")) shouldContainExactly listOf("r")
            // One package binds it, the other one does not.
            val half = arrayOf(held("jobs.runs", "work", "a"), held("jobs.tasks", "", "b"), held("day.tasks", "day"))
            unseen(*half) shouldContainExactly listOf("r")
            unseen(held("jobs.runs", "jobs"), held("old.tasks", "work")).shouldBeEmpty()
            unseen(held("jobs.runs"), held("old.tasks")).shouldBeEmpty()
            // For a view the model cannot say it, and a rule that fits nothing has a line of its own.
            unseen(view("jobs.open_runs"), held("old.tasks", "work")).shouldBeEmpty()
            unseen(held("old.tasks", "work")).shouldBeEmpty()

            val exact = registry(closed("""type = "exact", qname = "db.jobs.runs" """))
            val bare = ModelNames.of(model(held("jobs.runs"), held("old.tasks", "work")))
            exact.rulesOnUnboundSchema(bare).shouldBeEmpty()
            exact.rulesWithNamesakes(bare).shouldBeEmpty()
        }
    })
