// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.columns

import com.typesafe.config.ConfigFactory
import kotlinx.coroutines.runBlocking
import org.tatrman.common.v1.Severity
import org.tatrman.meta.v1.AttributeDetail
import org.tatrman.meta.v1.AttributeJoinPair
import org.tatrman.meta.v1.DbColumnSummary
import org.tatrman.meta.v1.DbForeignKeyDetail
import org.tatrman.meta.v1.DbTableDetail
import org.tatrman.meta.v1.EntityDetail
import org.tatrman.meta.v1.Er2DbAttributeMappingDetail
import org.tatrman.meta.v1.Er2DbEntityMappingDetail
import org.tatrman.meta.v1.GetSnapshotResponse
import org.tatrman.meta.v1.ModelDescriptor
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectDescriptor
import org.tatrman.meta.v1.ObjectEntry
import org.tatrman.meta.v1.ParseStatus
import org.tatrman.meta.v1.QueryDetail
import org.tatrman.meta.v1.RelationDetail
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.grpc.TranslatorServiceImpl
import org.tatrman.translate.model.ModelHandleProvider
import org.tatrman.translate.model.ServedModel
import org.tatrman.translate.snapshot.SnapshotModelHandle
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translate.v1.ParseResponse
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.translate.v1.UnparseResponse
import org.tatrman.translator.codec.dfdsl.DfDslCodec
import org.tatrman.translator.codec.transdsl.TransDslCodec
import org.tatrman.validate.client.LocalPolicyClient
import org.tatrman.validate.client.StaticMetadataClient
import org.tatrman.validate.grpc.ValidateServiceImpl
import org.tatrman.validate.policy.PolicyConfigLoader
import org.tatrman.validate.policy.PolicyEngine
import org.tatrman.validate.policy.PolicyRegistry
import org.tatrman.validate.policy.RelationPlacer
import org.tatrman.validate.stages.LlmGuard
import org.tatrman.validate.stages.RuleEnforcer
import org.tatrman.validate.stages.SecurityApplier
import org.tatrman.validate.v1.ValidateRequest
import org.tatrman.validate.v1.ValidateResponse
import org.tatrman.validate.v1.ValidationOptions

/**
 * One small model, the real translate and validate over it, and its tables for a database. A question goes the way
 * that `query` sends it: a question on tables through each service once, one on entities twice.
 */
object SmallShop {
    /** A column of a table and the attribute that an entity has for it. */
    class Column(
        val name: String,
        val type: String,
        val attribute: String = name,
    )

    class Table(
        val name: QualifiedName,
        val columns: List<Column>,
        /** Each row as SQL says its values. */
        val rows: List<String>,
    )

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

    private fun entityName(name: String) = name(SchemaCode.ER, "entity", name)

    /** The same columns in two tables, so that a rule on the one has a neighbour with a column of that name. */
    private val columns =
        listOf(
            Column("id", "int"),
            Column("person", "varchar(20)", "who"),
            Column("amount", "int", "wage"),
            Column("rate", "numeric(10,2)"),
            Column("active", "boolean"),
            Column("since", "date"),
            Column("seen", "timestamp"),
            Column("note", "varchar(20)"),
        )

    /** The columns by what a value of theirs is in a plan: a date and a timestamp are the same there. */
    val typed: Map<String, String> =
        mapOf(
            "amount" to "int",
            "rate" to "float",
            "active" to "bool",
            "since" to "datetime",
            "seen" to "datetime",
            "note" to "text",
        )

    /** The amounts of `finance.salary` that stand nowhere else. The fourth, 70002, is one of `shop.orders` too. */
    val rawAmounts = listOf("70003", "70001", "70004")

    // The amounts do not go up with the ids: a sort by them is seen.
    val salary =
        Table(
            name(SchemaCode.DB, "finance", "salary"),
            columns,
            listOf(
                "1, 'ann', 70003, 1.50, true, date '2020-01-01', timestamp '2020-01-01 10:00:00', 'first'",
                "2, 'bob', 70001, 2.50, false, date '2020-02-01', timestamp '2020-02-01 10:00:00', 'second'",
                "3, 'ann', 70004, 3.50, true, date '2020-03-01', timestamp '2020-03-01 10:00:00', 'third'",
                "4, 'cid', 70002, 4.50, true, date '2020-04-01', timestamp '2020-04-01 10:00:00', 'fourth'",
            ),
        )

    // One amount as in the other table, and one as a mask writes it: a join and a membership by it are seen.
    val orders =
        Table(
            name(SchemaCode.DB, "shop", "orders"),
            columns,
            listOf(
                "1, 'ann', 11, 0.10, true, date '2021-01-01', timestamp '2021-01-01 10:00:00', 'o1'",
                "2, 'bob', 70002, 0.20, false, date '2021-02-01', timestamp '2021-02-01 10:00:00', 'o2'",
                "4, 'cid', $MASK, 0.30, true, date '2021-03-01', timestamp '2021-03-01 10:00:00', 'o3'",
                "9, 'eve', 55, 0.40, true, date '2021-04-01', timestamp '2021-04-01 10:00:00', 'o4'",
            ),
        )

    private val owned =
        listOf(Column("id", "int"), Column("salary_id", "int", "salary"), Column("label", "varchar(20)"))

    /** Its entity has a relation to `staff_pay` that names the attributes. */
    val badge =
        Table(name(SchemaCode.DB, "finance", "badge"), owned, listOf("21, 1, 'b1'", "22, 2, 'b2'", "23, 3, 'b3'"))

    /** Its entity has a relation to `staff_pay` that names nothing: the condition is the tables' foreign key. */
    val paper =
        Table(name(SchemaCode.DB, "finance", "paper"), owned, listOf("31, 1, 'p1'", "32, 2, 'p2'", "33, 3, 'p3'"))

    val tables = listOf(salary, orders, badge, paper)

    val staffPay = entityName("staff_pay")
    val badgeEntity = entityName("badge")
    private val paperEntity = entityName("paper")

    /** An entity over the stored query [allPay]. */
    val payView = entityName("pay_view")
    private val allPay = name(SchemaCode.ER, "query", "all_pay")

    /** The stored query over `staff_pay`, as a question reads it by its own name. */
    val allPayByName = name(SchemaCode.OBJ, "query", "all_pay")
    private val payViewColumns =
        listOf(Column("id", "int"), Column("who", "varchar(20)"), Column("wage", "int", "pay"))

    /** An entity whose binding has a filter: metadata serves that as a stored query on the table. */
    val goodPay = entityName("good_pay")
    private val goodPayFilter = name(SchemaCode.DB, "query", "good_pay__filter")

    /** The same for the stored query over a table. */
    val goodPayByName = name(SchemaCode.OBJ, "query", "good_pay__filter")

    /**
     * Stored queries that are written in the DataFrame DSL and in TransDSL. Metadata keeps their plans as they are
     * written. The first two read [allPay], the others the table.
     */
    val payInDslByName = listOf("pay_in_frames", "pay_in_parts").map { name(SchemaCode.OBJ, "query", it) }
    val salaryInDslByName = listOf("salary_in_frames", "salary_in_parts").map { name(SchemaCode.OBJ, "query", it) }

    /** An entity over a stored query that leaves rows out. */
    val highPay = entityName("high_pay")
    private val onlyHighPay = name(SchemaCode.ER, "query", "only_high_pay")

    private fun QualifiedName.member(member: String): QualifiedName = toBuilder().setName("$name.$member").build()

    private fun entry(qname: QualifiedName): ObjectEntry.Builder =
        ObjectEntry
            .newBuilder()
            .setObjectDescriptor(
                ObjectDescriptor
                    .newBuilder()
                    .setQualifiedName(qname)
                    .setLocalName(qname.name)
                    .setPackageName("shop"),
            )

    private fun Table.entry(): ObjectEntry =
        entry(name)
            .setTable(
                DbTableDetail.newBuilder().addAllColumns(
                    columns.map {
                        DbColumnSummary
                            .newBuilder()
                            .setName(it.name)
                            .setDataType(it.type)
                            .setNullable(true)
                            .build()
                    },
                ),
            ).build()

    private fun entity(
        entity: QualifiedName,
        columns: List<Column>,
        boundTo: QualifiedName,
        toTable: Boolean = boundTo.schemaCode == SchemaCode.DB,
    ): List<ObjectEntry> {
        val binding = name(SchemaCode.SCHEMA_CODE_UNSPECIFIED, "er2db", "${entity.name}_map")
        val target =
            Er2DbEntityMappingDetail.newBuilder().setEntity(entity).apply {
                if (toTable) table = boundTo else sqlQuery = boundTo
            }
        return listOf(
            entry(entity).setEntity(EntityDetail.getDefaultInstance()).build(),
            entry(binding).setEr2DbEntityMapping(target).build(),
        ) +
            columns.flatMap {
                val attribute = entity.member(it.attribute)
                listOf(
                    entry(attribute)
                        .setAttribute(
                            AttributeDetail
                                .newBuilder()
                                .setEntity(entity)
                                .setType(it.type)
                                .setNullable(true)
                                .setIsKey(it.name == "id"),
                        ).build(),
                    entry(binding.member(it.attribute))
                        .setEr2DbAttributeMapping(
                            Er2DbAttributeMappingDetail
                                .newBuilder()
                                .setAttribute(attribute)
                                .setColumn(boundTo.member(it.name)),
                        ).build(),
                )
            }
    }

    private fun relation(
        from: QualifiedName,
        vararg pairs: Pair<String, String>,
    ): ObjectEntry =
        entry(name(SchemaCode.ER, "relation", "${from.name}_${staffPay.name}"))
            .setRelation(
                RelationDetail
                    .newBuilder()
                    .setFromEntity(from)
                    .setToEntity(staffPay)
                    .addAllJoinPairs(
                        pairs.map { (own, other) ->
                            AttributeJoinPair
                                .newBuilder()
                                .setFromAttr(from.member(own))
                                .setToAttr(staffPay.member(other))
                                .build()
                        },
                    ),
            ).build()

    private val plain: List<ObjectEntry> =
        tables.map { it.entry() } +
            entity(staffPay, columns, salary.name) +
            entity(badgeEntity, owned, badge.name) +
            entity(paperEntity, owned, paper.name) +
            relation(badgeEntity, "salary" to "id") +
            relation(paperEntity) +
            entry(name(SchemaCode.DB, "finance", "paper_salary"))
                .setForeignKey(
                    DbForeignKeyDetail
                        .newBuilder()
                        .addFromColumns(paper.name.member("salary_id"))
                        .addToColumns(salary.name.member("id")),
                ).build()

    private fun snapshot(entries: List<ObjectEntry>): ModelSnapshot =
        ModelSnapshot
            .newBuilder()
            .setModel(ModelDescriptor.newBuilder().setVersion(VERSION))
            .addAllObjects(entries)
            .build()

    private fun translateOver(snapshot: ModelSnapshot): TranslatorServiceImpl {
        val handle = SnapshotModelHandle.from(snapshot, savedQueriesAsObj = true)
        return TranslatorServiceImpl(
            object : ModelHandleProvider {
                override fun current() = handle

                override fun served() = ServedModel(handle, VERSION)
            },
        )
    }

    private fun storedQuery(
        name: QualifiedName,
        sql: String,
        lane: SchemaCode = SchemaCode.ER,
    ): ObjectEntry = storedPlan(name, parse(translateOver(snapshot(plain)), sql, Language.SQL, lane).plan)

    private fun storedPlan(
        name: QualifiedName,
        plan: PlanNode,
    ): ObjectEntry =
        entry(name)
            .setQuery(
                QueryDetail
                    .newBuilder()
                    .setSourceLanguage(org.tatrman.meta.v1.Language.SQL)
                    .setParseStatus(ParseStatus.PARSE_STATUS_PARSED)
                    .setCanonicalForm(plan),
            ).build()

    /** The [columns] of [from] as two stored queries, one in each language; [names] are the names of the two. */
    private fun storedInDsl(
        names: List<QualifiedName>,
        from: QualifiedName,
        vararg columns: String,
    ): List<ObjectEntry> {
        val schema = from.schemaCode
        val source = """{"schemaCode": "$schema", "namespace": "${from.namespace}", "name": "${from.name}"}"""
        val select = """"columns": [${columns.joinToString { """{"name": "$it"}""" }}]"""
        val (inFrames, inParts) = names.map { it.toBuilder().setSchemaCode(SchemaCode.DB).build() }
        return listOf(
            storedPlan(
                inFrames,
                DfDslCodec.parseJson("""{"ops": [{"from": {"table": $source}}, {"select": {$select}}]}"""),
            ),
            storedPlan(inParts, TransDslCodec.parseJson("""{"core": [{"dataObject": $source}], $select}""")),
        )
    }

    private val model: ModelSnapshot =
        snapshot(
            plain +
                storedQuery(allPay, "select id, who, wage from staff_pay") +
                entity(payView, payViewColumns, allPay) +
                storedQuery(
                    goodPayFilter,
                    "select id, person, amount from finance.salary where amount > $GOOD",
                    SchemaCode.DB,
                ) +
                entity(goodPay, columns.take(3), goodPayFilter, toTable = false) +
                storedQuery(onlyHighPay, "select id, who, wage from staff_pay where wage > $GOOD") +
                entity(highPay, payViewColumns, onlyHighPay) +
                storedInDsl(payInDslByName, allPayByName, "id", "who", "wage") +
                storedInDsl(salaryInDslByName, salary.name, "id", "person", "amount"),
        )

    private val translate = translateOver(model)

    private fun parse(
        translate: TranslatorServiceImpl,
        source: String,
        language: Language,
        lane: SchemaCode,
        target: SchemaCode = lane,
    ): ParseResponse =
        runBlocking {
            translate.parseToRelNode(
                ParseRequest
                    .newBuilder()
                    .setSource(source)
                    .setSourceLanguage(language)
                    .setSourceSchema(lane)
                    .setTargetSchema(target)
                    .setExpandLogicalBodies(target == SchemaCode.ER)
                    .setContext(context())
                    .build(),
            )
        }

    private fun context(vararg roles: String): PipelineContext =
        PipelineContext
            .newBuilder()
            .setUserId("ann")
            .setModelVersion(VERSION)
            .addAllAuthRoles(roles.toList())
            .build()

    fun bytes(plan: PlanNode) = String(plan.toByteArray(), Charsets.ISO_8859_1)

    fun parsed(question: Question): ParseResponse = parse(translate, question.source, question.language, question.lane)

    fun unparsed(
        plan: PlanNode,
        dialect: SqlDialect,
    ): UnparseResponse =
        runBlocking {
            translate.unparseFromRelNode(
                UnparseRequest
                    .newBuilder()
                    .setPlan(plan)
                    .setTargetLanguage(Language.SQL)
                    .setTargetDialect(dialect)
                    .setContext(context())
                    .build(),
            )
        }

    /** Validate with [rules], the entries of `validate.policies`. */
    fun validateWith(vararg rules: String): ValidateServiceImpl {
        val config = ConfigFactory.parseString("validate.policies = [ ${rules.joinToString()} ]")
        val registry = PolicyRegistry(PolicyConfigLoader.load(config), PolicyConfigLoader.loadProcedures(config))
        val answer =
            GetSnapshotResponse
                .newBuilder()
                .setEtag(VERSION)
                .setSnapshot(model)
                .build()
        return ValidateServiceImpl(
            securityApplier = SecurityApplier(LocalPolicyClient(PolicyEngine(registry))),
            ruleEnforcer = RuleEnforcer(serviceDefault = 30),
            llmGuard = LlmGuard(enabled = false),
            metadataClient = StaticMetadataClient(VERSION),
            relationPlacer = if (registry.hasTableRules()) RelationPlacer(registry, { answer }) else null,
        )
    }

    /** Validate's answer to [plan] as it is, without translate before it. */
    fun ValidateServiceImpl.check(
        plan: PlanNode,
        vararg roles: String,
    ): ValidateResponse =
        runBlocking {
            validate(
                ValidateRequest
                    .newBuilder()
                    .setPlan(plan)
                    .setContext(context(*roles))
                    .setOptions(ValidationOptions.newBuilder().setApplySecurity(true).setEnforceTopN(false))
                    .build(),
            )
        }

    /** What came of a question: the plan that would run, or none and what refused it. */
    class Answer(
        val plan: PlanNode?,
        /** The codes of every message on the way, in their order. */
        val codes: List<String>,
        /** The plans that validate was given and those that it gave back. */
        val given: List<PlanNode>,
        val taken: List<PlanNode>,
    ) {
        fun sql(dialect: SqlDialect = SqlDialect.POSTGRESQL): String {
            val answer = unparsed(checkNotNull(plan) { "refused: $codes" }, dialect)
            check(answer.output.isNotEmpty()) { "no SQL: ${answer.messagesList}" }
            return answer.output
        }
    }

    fun ValidateServiceImpl.ask(
        question: Question,
        vararg roles: String,
    ): Answer {
        val codes = mutableListOf<String>()
        val given = mutableListOf<PlanNode>()
        val taken = mutableListOf<PlanNode>()

        fun translated(answer: ParseResponse): PlanNode? {
            codes += answer.messagesList.map { it.code }
            return answer.plan.takeIf { answer.hasPlan() && answer.messagesList.none { it.severity == Severity.ERROR } }
        }

        fun checked(plan: PlanNode): PlanNode? {
            given += plan
            val answer = check(plan, *roles)
            codes += answer.messagesList.map { it.code } + answer.context.warningsList.map { it.code }
            if (!answer.hasPlan() || answer.messagesList.any { it.severity == Severity.ERROR }) return null
            return answer.plan.also { taken += it }
        }

        val first = translated(parsed(question))?.let(::checked)
        val last =
            if (question.lane == SchemaCode.DB) {
                first
            } else {
                first
                    ?.let { parse(translate, bytes(it), Language.REL_NODE, SchemaCode.ER, SchemaCode.DB) }
                    ?.let(::translated)
                    ?.let(::checked)
            }
        return Answer(last, codes, given, taken)
    }

    private const val VERSION = "m1"

    /** The two entities with a filter have the salaries above this, two of the four. */
    const val GOOD = 70002

    /** The value of the masks. */
    const val MASK = "-77"

    /** The role that every rule of [Rules] exempts. */
    const val KEEPER = "keeper"
}
