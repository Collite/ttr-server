// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.policy

import com.google.protobuf.TextFormat
import com.typesafe.config.ConfigFactory
import io.grpc.Context
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.kotlin.GrpcContextElement
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.tatrman.meta.v1.AttributeDetail
import org.tatrman.meta.v1.DbColumnSummary
import org.tatrman.meta.v1.DbTableDetail
import org.tatrman.meta.v1.EntityDetail
import org.tatrman.meta.v1.Er2DbAttributeMappingDetail
import org.tatrman.meta.v1.Er2DbEntityMappingDetail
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
import org.tatrman.translate.grpc.TranslatorServiceImpl
import org.tatrman.translate.model.ModelHandleProvider
import org.tatrman.translate.model.ServedModel
import org.tatrman.translate.snapshot.ModelName
import org.tatrman.translate.snapshot.SnapshotModelHandle
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translator.codec.dfdsl.DfDslCodec
import org.tatrman.translator.codec.transdsl.TransDslCodec
import org.tatrman.translator.framework.ModelHandle
import org.tatrman.validate.client.LocalPolicyClient
import org.tatrman.validate.client.StaticMetadataClient
import org.tatrman.validate.grpc.ValidateServiceImpl
import org.tatrman.validate.stages.LlmGuard
import org.tatrman.validate.stages.PlanWalker
import org.tatrman.validate.stages.RuleEnforcer
import org.tatrman.validate.stages.SecurityApplier
import org.tatrman.validate.v1.ValidateRequest
import org.tatrman.validate.v1.ValidateResponse
import org.tatrman.validate.v1.ValidationOptions

/**
 * The rules are compared with the model's own names, and the plan goes on with them: the real translate and validate
 * over one small model, for every plan language, every kind of match and both lanes.
 */
class RulesAndModelNamesSpec :
    StringSpec({
        val db = SchemaCode.DB
        val er = SchemaCode.ER
        val pack = "shop"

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

        val orders = name(db, "sales", "orders")
        val parts = name(db, "stock", "parts")
        val order = name(er, "entity", "order_head")
        // No binding: its table has its own name, and the model gives it no schema.
        val note = name(er, "entity", "note")
        val placedNote = name(db, "", "note")

        fun entry(qname: QualifiedName): ObjectEntry.Builder =
            ObjectEntry
                .newBuilder()
                .setObjectDescriptor(
                    ObjectDescriptor
                        .newBuilder()
                        .setQualifiedName(qname)
                        .setLocalName(qname.name)
                        .setPackageName(pack),
                )

        fun table(
            qname: QualifiedName,
            vararg columns: String,
        ): ObjectEntry =
            entry(qname)
                .setTable(
                    DbTableDetail.newBuilder().addAllColumns(
                        columns.map {
                            DbColumnSummary
                                .newBuilder()
                                .setName(it)
                                .setDataType(if (it == "id") "int" else "varchar(20)")
                                .build()
                        },
                    ),
                ).build()

        fun entity(
            entity: QualifiedName,
            boundTo: QualifiedName?,
            vararg attributes: String,
        ): List<ObjectEntry> {
            fun of(
                owner: QualifiedName,
                member: String,
            ) = owner.toBuilder().setName("${owner.name}.$member").build()
            val own =
                entry(entity).setEntity(EntityDetail.getDefaultInstance()).build()
            val members =
                attributes.map {
                    entry(of(entity, it))
                        .setAttribute(
                            AttributeDetail
                                .newBuilder()
                                .setEntity(entity)
                                .setType(if (it == "id") "int" else "text"),
                        ).build()
                }
            if (boundTo == null) return listOf(own) + members
            val binding = name(SchemaCode.SCHEMA_CODE_UNSPECIFIED, "er2db", "${entity.name}_map")
            return listOf(own) + members +
                entry(binding)
                    .setEr2DbEntityMapping(
                        Er2DbEntityMappingDetail.newBuilder().setEntity(entity).setTable(boundTo),
                    ).build() +
                attributes.map {
                    entry(binding.toBuilder().setName("${binding.name}.$it").build())
                        .setEr2DbAttributeMapping(
                            Er2DbAttributeMappingDetail
                                .newBuilder()
                                .setAttribute(of(entity, it))
                                .setColumn(of(boundTo, it)),
                        ).build()
                }
        }

        val snapshot =
            ModelSnapshot
                .newBuilder()
                .setModel(ModelDescriptor.newBuilder().setVersion("m1"))
                .addObjects(table(orders, "id", "state"))
                .addObjects(table(parts, "id", "state"))
                .addAllObjects(entity(order, orders, "id", "state"))
                .addAllObjects(entity(note, null, "id", "state"))
                .build()
        val handle: ModelHandle = SnapshotModelHandle.from(snapshot, placedEntities = setOf("note"))
        val translate =
            TranslatorServiceImpl(
                object : ModelHandleProvider {
                    override fun current() = handle

                    override fun served() = ServedModel(handle, "m1")
                },
            )

        fun context(roles: List<String> = emptyList()): PipelineContext =
            PipelineContext
                .newBuilder()
                .setUserId("ann")
                .setModelVersion("m1")
                .addAllAuthRoles(roles)
                .build()

        fun bytes(plan: PlanNode) = String(plan.toByteArray(), Charsets.ISO_8859_1)

        fun parsed(
            source: String,
            language: Language,
            lane: SchemaCode,
            target: SchemaCode = if (lane == er) er else db,
        ): PlanNode? =
            runBlocking {
                translate.parseToRelNode(
                    ParseRequest
                        .newBuilder()
                        .setSource(source)
                        .setSourceLanguage(language)
                        .setSourceSchema(lane)
                        .setTargetSchema(target)
                        .setContext(context())
                        .build(),
                )
            }.takeIf { it.hasPlan() }?.plan

        /** As query asks for entities: the plan over them, and that plan over their tables. */
        fun entityRead(
            source: String,
            language: Language = Language.SQL,
        ): PlanNode? = parsed(source, language, er)?.let { parsed(bytes(it), Language.REL_NODE, er, db) }

        fun answering(model: ModelSnapshot): suspend (String) -> GetSnapshotResponse =
            {
                GetSnapshotResponse
                    .newBuilder()
                    .setEtag("m1")
                    .setSnapshot(model)
                    .build()
            }
        val answers = answering(snapshot)
        val nobody = Caller(emptyList(), emptySet())

        fun registry(policies: String) = PolicyRegistry(PolicyConfigLoader.load(ConfigFactory.parseString(policies)))

        fun service(
            policies: String,
            metadata: suspend (String) -> GetSnapshotResponse = answers,
        ): ValidateServiceImpl {
            val registry = registry(policies)
            return ValidateServiceImpl(
                securityApplier = SecurityApplier(LocalPolicyClient(PolicyEngine(registry))),
                ruleEnforcer = RuleEnforcer(serviceDefault = 30),
                llmGuard = LlmGuard(enabled = false),
                metadataClient = StaticMetadataClient("m1"),
                relationPlacer = if (registry.hasTableRules()) RelationPlacer(registry, metadata) else null,
            )
        }

        fun ValidateServiceImpl.ask(
            plan: PlanNode,
            vararg roles: String,
        ): ValidateResponse =
            runBlocking {
                validate(
                    ValidateRequest
                        .newBuilder()
                        .setPlan(plan)
                        .setContext(context(roles.toList()))
                        .setOptions(ValidationOptions.newBuilder().setApplySecurity(true))
                        .build(),
                )
            }

        fun ValidateResponse.codes() = messagesList.map { it.code }

        /** The rule leaves only rows in the state `open`; who has the role `keeper` is exempt. */
        fun rule(
            match: String,
            more: String = "",
        ) = """
            validate.policies = [ { id = "r", exempt-roles = ["keeper"], match { $match }
              predicate { type = "eq", column = "state"
                value { kind = "literal", value = "only-open", literal-type = "text" } }
              $more } ]
            """

        /** The rule needs an attribute that nobody has: it closes what it matches. */
        fun closed(match: String) =
            """
            validate.policies = [ { id = "r", exempt-roles = ["keeper"], match { $match }
              predicate { type = "eq", column = "state", value { kind = "user-attr", attribute = "nobody_has_it" } } } ]
            """

        val matches =
            mapOf(
                "namespace" to """type = "namespace", schema = "db", namespace = "sales" """,
                "exact" to """type = "exact", qname = "db.sales.orders" """,
                "all" to """type = "all" """,
            )

        /** A way of writing a name; [change] takes the whole name of a relation. */
        val spellings: Map<String, (QualifiedName.Builder) -> Unit> =
            mapOf(
                "as the model has it" to { _ -> },
                "schema in capitals" to { it.namespace = it.namespace.uppercase() },
                "schema capitalised" to { it.namespace = it.namespace.replaceFirstChar(Char::uppercase) },
                "name in capitals" to { it.name = it.name.uppercase() },
                "both in capitals" to {
                    it.namespace = it.namespace.uppercase()
                    it.name = it.name.uppercase()
                },
                "no schema code" to { it.clearSchemaCode() },
                "no schema code, schema in capitals" to {
                    it.clearSchemaCode()
                    it.namespace = it.namespace.uppercase()
                },
                "no schema" to { it.clearNamespace() },
                "neither schema nor schema code" to {
                    it.clearNamespace()
                    it.clearSchemaCode()
                },
                "the model's package" to { it.`package` = pack },
                "another package" to { it.`package` = "other" },
            )

        fun PlanNode.withTable(change: (QualifiedName.Builder) -> Unit): PlanNode {
            if (hasTableScan()) return toBuilder().apply { change(tableScanBuilder.tableBuilder) }.build()
            check(hasProject()) { "the plan is a projection over a scan: $this" }
            return toBuilder().apply { projectBuilder.input = project.input.withTable(change) }.build()
        }

        fun scan(
            table: QualifiedName,
            change: (QualifiedName.Builder) -> Unit = {},
        ): PlanNode {
            // What a read of the table is in SQL, with the name changed.
            val plan = checkNotNull(parsed("select id, state from ${table.namespace}.${table.name}", Language.SQL, db))
            return plan.withTable(change)
        }

        /** [plan] as the languages say it that can. */
        fun sources(plan: PlanNode): Map<Language, String> =
            buildMap {
                put(Language.REL_NODE, bytes(plan))
                runCatching { TransDslCodec.unparseJson(plan) }.onSuccess { put(Language.TRANSFORMATION_DSL, it) }
                runCatching { DfDslCodec.unparseJson(plan) }.onSuccess { put(Language.DATAFRAME_DSL, it) }
            }

        fun PlanNode.narrowed() = "only-open" in toString()

        /** What is wrong with the answers to [plan] under each kind of match, for the caller and the exempt role. */
        fun wrongs(
            what: String,
            plan: PlanNode,
        ): List<String> =
            matches.flatMap { (kind, match) ->
                val rows = service(rule(match)).ask(plan)
                val shut = service(closed(match)).ask(plan)
                val keeper = service(rule(match)).ask(plan, "keeper")
                listOfNotNull(
                    "$what, $kind: rows not narrowed".takeIf { rows.hasPlan() && !rows.plan.narrowed() },
                    "$what, $kind: a closed table is read".takeIf { shut.hasPlan() },
                    "$what, $kind: another table is read".takeIf {
                        keeper.hasPlan() && PlanWalker.scannedTables(keeper.plan).toSet() != setOf(orders)
                    },
                )
            }

        "every way of writing a table's name is under its rules, in each plan language" {
            val languages = mutableSetOf<Language>()
            val wrong =
                spellings.flatMap { (what, change) ->
                    sources(scan(orders, change)).flatMap { (language, source) ->
                        listOf(db, SchemaCode.SCHEMA_CODE_UNSPECIFIED).flatMap { lane ->
                            // A source that translate refuses reads nothing.
                            parsed(source, language, lane)
                                ?.let {
                                    languages += language
                                    wrongs("$language stated $lane, $what", it)
                                }.orEmpty()
                        }
                    }
                }
            wrong.shouldBeEmpty()
            languages shouldBe setOf(Language.REL_NODE, Language.TRANSFORMATION_DSL, Language.DATAFRAME_DSL)
        }

        "a plan whose names translate has not written is under the rules as well" {
            spellings.flatMap { (what, change) -> wrongs(what, scan(orders, change)) }.shouldBeEmpty()
        }

        "every way of writing a name that means one table goes through for the exempt role, with the model's name" {
            for ((what, change) in spellings) {
                val keeper = service(rule(matches.getValue("namespace"))).ask(scan(orders, change), "keeper")
                if (what == "another package") {
                    keeper.codes() shouldContainExactly listOf("unknown_table")
                } else {
                    PlanWalker.scannedTables(keeper.plan).toList() shouldContainExactly listOf(orders)
                }
            }
        }

        "every way of writing an entity's name is under the rules of its table, in each plan language" {
            val base = scan(orders)
            val read = mutableSetOf<String>()
            val wrong =
                spellings.flatMap { (what, change) ->
                    val entity = order.toBuilder().also(change).build()
                    val plan =
                        base
                            .toBuilder()
                            .apply { projectBuilder.inputBuilder.tableScanBuilder.table = entity }
                            .build()
                    sources(plan).flatMap { (language, source) ->
                        entityRead(source, language)
                            ?.let {
                                read += "$language, $what"
                                wrongs("$language, $what", it)
                            }.orEmpty()
                    }
                }
            wrong.shouldBeEmpty()
            read.filter { it.endsWith("as the model has it") }.size shouldBe 3
        }

        "SQL is under the rules however it writes the names" {
            for (sql in listOf(
                "select state from sales.orders",
                "select STATE from SALES.ORDERS",
                "select o.state from Sales.orders o join SALES.Orders p on o.id = p.id",
                "select id from stock.parts where id in (select id from Sales.Orders)",
            )) {
                val plan = checkNotNull(parsed(sql, Language.SQL, db)) { sql }
                for (kind in listOf("namespace", "exact")) {
                    service(rule(matches.getValue(kind))).ask(plan).plan.narrowed() shouldBe true
                    service(closed(matches.getValue(kind))).ask(plan).codes() shouldContainExactly
                        listOf("access_denied", "policy_unresolvable_attribute")
                }
            }
            checkNotNull(entityRead("select state from order_head")).let {
                service(rule(matches.getValue("exact"))).ask(it).plan.narrowed() shouldBe true
            }
        }

        "a rule on an entity covers it by any spelling, where the plan still names it" {
            val match = """type = "exact", qname = "er.entity.order_head" """
            for ((what, change) in spellings - "another package") {
                val plan =
                    PlanNode
                        .newBuilder()
                        .apply {
                            projectBuilder.inputBuilder.valuesBuilder
                            projectBuilder.expandedFrom = order.toBuilder().also(change).build()
                        }.build()
                val answer = service(closed(match)).ask(plan)
                // Without a schema code the name is the entity's alone: no table is called so.
                answer.hasPlan() shouldBe false
                (what to answer.codes().first()) shouldBe (what to "access_denied")
            }
        }

        "two spellings in one join, and a table no rule names beside it" {
            val upper: (QualifiedName.Builder) -> Unit = { it.namespace = it.namespace.uppercase() }

            fun join(
                left: PlanNode,
                right: PlanNode,
            ) = PlanNode.newBuilder().apply { joinBuilder.setLeft(left).setRight(right) }.build()
            val rules = service(rule(matches.getValue("exact")))
            val both = rules.ask(join(scan(orders), scan(orders, upper))).plan
            both.join.left.narrowed() shouldBe true
            both.join.right.narrowed() shouldBe true
            val beside = rules.ask(join(scan(parts, upper), scan(orders, upper))).plan
            beside.join.left.narrowed() shouldBe false
            beside.join.left shouldBe scan(parts)
            beside.join.right.narrowed() shouldBe true
        }

        "a write's target, by any spelling" {
            fun write(target: QualifiedName) =
                PlanNode
                    .newBuilder()
                    .apply { rowWritesBuilder.addRowsBuilder().setTarget(target).setOp(RowWriteOp.UPDATE) }
                    .build()
            for ((what, change) in spellings - "another package") {
                val plan = write(orders.toBuilder().also(change).build())
                for (match in matches.values) {
                    val rules = service(rule(match))
                    (what to rules.ask(plan).codes()) shouldBe (what to listOf("write_under_row_policy"))
                    rules.ask(plan, "keeper").plan shouldBe write(orders)
                }
            }
        }

        "a rule on a column covers it in any letters" {
            fun onState(action: String) = """column-rules = [ { column = "state", action = "$action" } ]"""
            val deny = service(rule(matches.getValue("exact"), onState("deny")))
            val mask = service(rule(matches.getValue("exact"), onState("mask")))

            fun read(column: String): PlanNode =
                scan(orders).let { plan ->
                    val text = TextFormat.printer().printToString(plan).replace("\"state\"", "\"$column\"")
                    PlanNode.newBuilder().also { TextFormat.merge(text, it) }.build()
                }
            for (column in listOf("state", "STATE", "State")) {
                deny.ask(read(column)).codes() shouldContainExactly listOf("column_denied")
                // The mask stands under the question's own projection, over the rule's filter.
                val masked =
                    mask
                        .ask(read(column))
                        .plan.project.input.project
                masked.input.hasFilter() shouldBe true
                masked.expressionsList
                    .filter { it.expression.hasColumnRef() }
                    .map {
                        it.expression.columnRef.name
                            .lowercase()
                    } shouldContainExactly listOf("id")
            }
        }

        "a relation without a schema in the model: a rule on a schema refuses it with a code of its own" {
            val plan = checkNotNull(entityRead("select state from note"))
            PlanWalker.scannedTables(plan).toList() shouldContainExactly listOf(placedNote)
            val rules = service(closed(matches.getValue("namespace")))
            val refused = rules.ask(plan)
            refused.hasPlan() shouldBe false
            refused.codes() shouldContainExactly listOf("relation_undecided")
            refused.messagesList.single().humanMessage shouldContain "It is not a missing right"
            // The exempt role reads it, and writes to it; its schema stays open, also when the sender wrote one.
            rules.ask(plan, "keeper").plan shouldBe plan

            fun write(target: QualifiedName) =
                PlanNode
                    .newBuilder()
                    .apply { rowWritesBuilder.addRowsBuilder().setTarget(target).setOp(RowWriteOp.INSERT) }
                    .build()
            for (written in listOf(placedNote, name(db, "sales", "note"), name(db, "elsewhere", "NOTE"))) {
                rules.ask(write(written)).codes() shouldContainExactly listOf("relation_undecided")
                rules.ask(write(written), "keeper").plan shouldBe write(placedNote)
            }
        }

        "a relation without a schema in the model: `all` and `exact` can name it" {
            val plan = checkNotNull(entityRead("select state from note"))
            service(rule(matches.getValue("all"))).ask(plan).plan.narrowed() shouldBe true
            service(rule("""type = "exact", qname = "db..note" """)).ask(plan).plan.narrowed() shouldBe true
            service(rule(matches.getValue("exact"))).ask(plan).plan shouldBe plan
            // Which schema it gets is not known, so a rule that names one for it is not decided.
            service(rule("""type = "exact", qname = "db.sales.note" """)).ask(plan).codes() shouldContainExactly
                listOf("relation_undecided")
        }

        fun write(target: QualifiedName) =
            PlanNode
                .newBuilder()
                .apply { rowWritesBuilder.addRowsBuilder().setTarget(target).setOp(RowWriteOp.INSERT) }
                .build()

        "a relation without a schema beside a table of its name: the name without a schema is the relation's" {
            val shopNote = name(db, "shop", "note")
            val model = answering(snapshot.toBuilder().addObjects(table(shopNote, "id", "state")).build())
            val read = checkNotNull(entityRead("select state from note"))
            val written = write(placedNote)
            val elsewhere = service(rule(matches.getValue("exact")), model)
            elsewhere.ask(read).plan shouldBe read
            elsewhere.ask(written).plan shouldBe written
            for (onTable in listOf(
                """type = "exact", qname = "db.shop.note" """,
                """type = "namespace", schema = "db", namespace = "shop" """,
            )) {
                for (plan in listOf(read, written)) {
                    service(rule(onTable), model).ask(plan).codes() shouldContainExactly listOf("relation_undecided")
                    service(rule(onTable), model).ask(plan, "keeper").plan shouldBe plan
                }
            }
            for (onIt in listOf("""type = "all" """, """type = "exact", qname = "db..note" """)) {
                service(rule(onIt), model).ask(read).plan.narrowed() shouldBe true
                service(rule(onIt), model).ask(written).codes() shouldContainExactly listOf("write_under_row_policy")
                service(rule(onIt), model).ask(written, "keeper").plan shouldBe written
            }
            // The table keeps its own name, and a rule on the other one is not decided for it.
            elsewhere.ask(write(shopNote)).plan shouldBe write(shopNote)
            val onOther = service(rule("""type = "exact", qname = "db..note" """), model)
            onOther.ask(write(shopNote)).codes() shouldContainExactly listOf("relation_undecided")
            // Without a schema code the name could be the entity's as well.
            val bare = write(name(SchemaCode.SCHEMA_CODE_UNSPECIFIED, "", "note"))
            elsewhere.ask(bare, "keeper").codes() shouldContainExactly listOf("unknown_table")
        }

        "two tables of one name: a rule on one is not decided for the other" {
            val archived = name(db, "archive", "orders")
            val model = answering(snapshot.toBuilder().addObjects(table(archived, "id", "state")).build())
            val read = scan(orders) { it.namespace = "archive" }

            fun column(action: String) = """column-rules = [ { column = "state", action = "$action" } ]"""
            for (match in listOf(
                matches.getValue("exact"),
                matches.getValue("namespace"),
                """type = "exact", qname = "db.SALES.Orders" """,
            )) {
                val kinds = listOf(rule(match), closed(match), rule(match, column("deny")), rule(match, column("mask")))
                for (rules in kinds.map { service(it, model) }) {
                    for (plan in listOf(read, write(archived))) {
                        val refused = rules.ask(plan)
                        refused.hasPlan() shouldBe false
                        refused.codes() shouldContainExactly listOf("relation_undecided")
                        refused.messagesList.single().humanMessage shouldContain "It is not a missing right"
                        rules.ask(plan, "keeper").plan shouldBe plan
                    }
                }
                // The table that the rule names is under it as before, and another name goes on.
                val rules = service(rule(match), model)
                rules.ask(scan(orders)).plan.narrowed() shouldBe true
                rules.ask(scan(parts)).plan shouldBe scan(parts)
                val inCapitals = read.withTable { it.name = "ORDERS" }
                rules.ask(inCapitals).codes() shouldContainExactly listOf("relation_undecided")
            }
            // Asked for each rule: one that covers the relation itself does not answer for the other.
            val onBoth =
                """
                validate.policies = [
                  { id = "own", match { type = "exact", qname = "db.archive.orders" }
                    predicate { type = "eq", column = "id"
                      value { kind = "literal", value = 1, literal-type = "int" } } }
                  { id = "other", match { type = "exact", qname = "db.sales.orders" }
                    predicate { type = "eq", column = "state"
                      value { kind = "user-attr", attribute = "nobody_has_it" } } }
                ]
                """
            for (table in listOf(read, scan(orders), write(archived), write(orders))) {
                service(onBoth, model).ask(table).codes() shouldContainExactly listOf("relation_undecided")
            }
            service(rule(matches.getValue("all")), model).ask(read).plan.narrowed() shouldBe true
            // The rule's own name decides, also when the model does not have its table.
            val absent = service(rule("""type = "exact", qname = "db.archive.orders" """))
            absent.ask(scan(orders)).codes() shouldContainExactly listOf("relation_undecided")
            val names = ModelNames.of(snapshot.toBuilder().addObjects(table(archived, "id")).build())
            registry(rule(matches.getValue("namespace"))).rulesWithNamesakes(names).values.toList() shouldContainExactly
                listOf(listOf(archived))
            registry(rule(matches.getValue("all"))).rulesWithNamesakes(names).size shouldBe 0
        }

        "a relation the model does not have is refused where a rule is loaded, for everybody" {
            val plan = scan(orders) { it.name = "ghosts" }
            for (match in matches.values) {
                service(rule(match)).ask(plan).codes() shouldContainExactly listOf("unknown_table")
                service(rule(match)).ask(plan, "keeper").codes() shouldContainExactly listOf("unknown_table")
            }
            service("validate.policies = []").ask(plan).plan shouldBe plan
        }

        "without the model nothing is read under a rule, and the message names the cause" {
            val away: suspend (String) -> GetSnapshotResponse = { error("no connection") }
            val empty: suspend (String) -> GetSnapshotResponse = { GetSnapshotResponse.getDefaultInstance() }
            for (metadata in listOf(away, empty)) {
                val rules = service(rule(matches.getValue("exact")), metadata)
                for (roles in listOf(emptyArray(), arrayOf("keeper"))) {
                    val status = shouldThrow<StatusRuntimeException> { rules.ask(scan(parts), *roles) }.status
                    status.code shouldBe Status.Code.UNAVAILABLE
                    status.description.orEmpty() shouldContain "nothing about the caller's rights"
                }
            }
        }

        "an unchanged model is asked for by its ETag and kept" {
            val asked = mutableListOf<String>()
            val rules =
                service(rule(matches.getValue("exact"))) { etag ->
                    asked += etag
                    if (etag == "m1") {
                        GetSnapshotResponse
                            .newBuilder()
                            .setNotModified(true)
                            .setEtag("m1")
                            .build()
                    } else {
                        answers(etag)
                    }
                }
            repeat(2) { rules.ask(scan(orders)).plan.narrowed() shouldBe true }
            asked shouldContainExactly listOf("", "m1")
        }

        "calls that are under way at once fetch a new model once" {
            var whole = 0
            var asked = 0
            val plan = scan(orders)
            val gate = CompletableDeferred<Unit>()
            val placer =
                RelationPlacer(registry(rule(matches.getValue("all")))) { etag ->
                    asked++
                    gate.await()
                    if (etag == "m1") {
                        GetSnapshotResponse
                            .newBuilder()
                            .setNotModified(true)
                            .setEtag("m1")
                            .build()
                    } else {
                        answers(etag).also { whole++ }
                    }
                }
            runBlocking {
                val calls = List(20) { async { placer.place(plan, nobody) } }
                yield()
                gate.complete(Unit)
                calls.awaitAll().forEach { it shouldBe RelationPlacer.Placed(plan, ModelName.checked(snapshot)) }
            }
            whole shouldBe 1
            // The one that was first, and one for all who came while it was on its way.
            asked shouldBe 2
        }

        "calls that waited for a request that failed fail with it, and the next one asks again" {
            var asked = 0
            val plan = scan(orders)
            val gate = CompletableDeferred<Unit>()
            val placer =
                RelationPlacer(registry(rule(matches.getValue("all")))) { etag ->
                    asked++
                    gate.await()
                    if (asked <= 2) error("no connection") else answers(etag)
                }
            runBlocking {
                val calls = List(20) { async { runCatching { placer.place(plan, nobody) } } }
                yield()
                gate.complete(Unit)
                calls.awaitAll().count { it.isFailure } shouldBe 20
                asked shouldBe 2
                placer.place(plan, nobody) shouldBe RelationPlacer.Placed(plan, ModelName.checked(snapshot))
            }
        }

        "calls that waited do not fail because the one that asked ran out of time" {
            var asked = 0
            val plan = scan(orders)
            val short = Context.current().withCancellation()
            val placer =
                RelationPlacer(registry(rule(matches.getValue("all")))) { etag ->
                    asked++
                    yield()
                    // Its request is the first that a waiting call may share.
                    if (asked == 2) {
                        short.cancel(Status.DEADLINE_EXCEEDED.asRuntimeException())
                        throw Status.DEADLINE_EXCEEDED.asRuntimeException()
                    }
                    answers(etag)
                }
            runBlocking {
                val first = async { placer.place(plan, nobody) }
                val over = async(GrpcContextElement(short)) { runCatching { placer.place(plan, nobody) } }
                val others = List(8) { async { placer.place(plan, nobody) } }
                first.await() shouldBe RelationPlacer.Placed(plan, ModelName.checked(snapshot))
                over.await().isFailure shouldBe true
                others.awaitAll().forEach { it shouldBe RelationPlacer.Placed(plan, ModelName.checked(snapshot)) }
            }
            asked shouldBe 3
        }

        "a binding that names no entity of the model binds none" {
            val stray =
                snapshot
                    .toBuilder()
                    .addObjects(
                        entry(name(SchemaCode.SCHEMA_CODE_UNSPECIFIED, "er2db", "stray"))
                            .setEr2DbEntityMapping(
                                Er2DbEntityMappingDetail
                                    .newBuilder()
                                    .setEntity(name(er, "entity", "NOTE"))
                                    .setTable(parts),
                            ),
                    ).build()
            ModelNames.of(stray).all shouldBe ModelNames.of(snapshot).all
            ModelNames.of(stray).place(placedNote) shouldBe placedNote
        }

        "a rule that fits nothing in the model is found" {
            fun named(
                id: String,
                qname: String,
            ) = """{ id = "$id", match { type = "exact", qname = "$qname" }
                predicate { type = "eq", column = "a"
                  value { kind = "literal", value = "b", literal-type = "text" } } }"""
            val text = "validate.policies = [ ${named("fits", "DB.SALES.ORDERS")}, ${named("lost", "db.sales.order")} ]"
            val lost = registry(text).rulesWithoutRelation(ModelNames.of(snapshot).all)
            lost.map { it.id } shouldContainExactly listOf("lost")
            ModelNames.of(snapshot).all.shouldNotBeEmpty()
        }
    })
