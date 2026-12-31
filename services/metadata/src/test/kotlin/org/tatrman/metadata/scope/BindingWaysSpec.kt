// SPDX-License-Identifier: Apache-2.0
package org.tatrman.metadata.scope

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotStartWith
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import org.slf4j.LoggerFactory
import org.tatrman.meta.v1.GetSnapshotRequest
import org.tatrman.meta.v1.ListMemberVocabulariesRequest
import org.tatrman.meta.v1.ListObjectsRequest
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectEntry
import org.tatrman.meta.v1.PageRequest
import org.tatrman.meta.v1.ResolveTagsRequest
import org.tatrman.metadata.grpc.MetadataServiceImpl
import org.tatrman.metadata.grpc.PackageIndex
import org.tatrman.metadata.read.FilteredBindingSource
import org.tatrman.metadata.read.ReadEdge
import org.tatrman.metadata.read.StructuralReadProjectionCache
import org.tatrman.metadata.refresh.YamlKindSource
import org.tatrman.plan.v1.ColumnRef
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.FilterNode
import org.tatrman.plan.v1.FunctionCall
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.snapshot.SnapshotModelHandle
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.framework.EntityMapping
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.TranslateResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.ttr.metadata.graph.ModelGraph
import org.tatrman.ttr.metadata.model.AttributeMappingTarget
import org.tatrman.ttr.metadata.model.ErSchema
import org.tatrman.ttr.metadata.model.ModelDescriptor
import org.tatrman.ttr.metadata.reconcile.ModelReconciler
import org.tatrman.ttr.metadata.registry.MetadataRegistry
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LoadedFile
import org.tatrman.ttr.metadata.source.LocalFsStorage
import org.tatrman.ttr.metadata.world.EntityBindings
import org.tatrman.ttr.yaml.CanonicalYaml
import java.io.File
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * A model whose binding writes the package and the kind of what it names, from the text to the SQL: loaded as
 * `metadata` loads it, from TTR and from YAML, and read through the snapshot and the adapter that `translate` has.
 * Whatever the way, the answers are those of the bare one. The ways are in `shared/testdata/bindings/ways.tsv`.
 */
class BindingWaysSpec :
    StringSpec({
        val ways =
            File(checkNotNull(System.getProperty("bindingWays")))
                .readLines()
                .filterNot { it.startsWith("#") || it.isBlank() }
                .map { it.split('\t') }

        fun name(
            code: SchemaCode,
            namespace: String,
            name: String,
        ) = QualifiedName
            .newBuilder()
            .setSchemaCode(code)
            .setNamespace(namespace)
            .setName(name)
            .build()

        val sale = name(SchemaCode.ER, "entity", "sale")
        val table = name(SchemaCode.DB, "dbo", "t_sale")

        fun ModelSnapshot.sql(
            text: String,
            dialect: SqlDialect,
        ): String {
            val result =
                Translator(SnapshotModelHandle.from(this)).translate(
                    source = text,
                    sourceLanguage = Language.SQL,
                    targetLanguage = Language.SQL,
                    targetSchema = SchemaCode.DB,
                    targetDialect = dialect,
                    sourceSchema = SchemaCode.ER,
                )
            return when (result) {
                is TranslateResult.Success -> result.output
                is TranslateResult.Failure -> "${result.code}: ${result.message}"
            }
        }

        // The SQL of the bare way, taken from the code before the kind was read.
        val golden =
            mapOf(
                SqlDialect.POSTGRESQL to "postgresql.sql",
                SqlDialect.MSSQL to "mssql.sql",
            ).mapValues { (_, file) ->
                checkNotNull(this::class.java.classLoader.getResource("binding-ways/$file")) { file }.readText().trim()
            }

        fun ModelSnapshot.shouldHaveTheSqlOfTheBareWay() {
            for ((dialect, expected) in golden) {
                withClue(dialect.name) {
                    sql("SELECT id, note FROM sale WHERE id > 10", dialect) shouldBe expected
                }
            }
        }

        for ((way, entityPack, tablePack, entity, target) in ways) {
            val names = Names(entityPack, tablePack, entity, target)
            for (yaml in listOf(false, true)) {
                val from = if (yaml) "YAML" else "TTR"

                "$way, $from: a query has the SQL that it always had" {
                    val snapshot = served(yaml, sales(names)).snapshot()
                    SnapshotModelHandle.from(snapshot).entityMapping(sale) shouldBe EntityMapping.ToTable(table)
                    snapshot.shouldHaveTheSqlOfTheBareWay()
                }

                "$way, $from: and the same SQL where no attribute is over an expression" {
                    served(yaml, sales(names, expression = false)).snapshot().shouldHaveTheSqlOfTheBareWay()
                }

                "$way, $from: an attribute reads its own column where the entity is bound the bare way" {
                    val bare = Names(entityPack, tablePack, "er.entity.sale", "db.dbo.t_sale")
                    served(yaml, sales(bare, expression = false, attributes = entity))
                        .snapshot()
                        .shouldHaveTheSqlOfTheBareWay()
                }

                "$way, $from: a column without a table is one of the entity's table" {
                    val served = served(yaml, sales(names, expression = false, columnsOf = ""))
                    served.snapshot().shouldHaveTheSqlOfTheBareWay()
                    served.indexedColumns().first shouldContainExactly listOf("t_sale.o_note")
                }

                "$way, $from: and so it is where the entity itself has the binding" {
                    val served = served(yaml, boundInTheEntity(names))
                    served.snapshot().shouldHaveTheSqlOfTheBareWay()
                    served.indexedColumns().first shouldContainExactly listOf("t_sale.o_note")
                }

                "$way, $from: a bound entity does not get a table of its own name" {
                    val snapshot = served(yaml, sales(names)).snapshot()
                    val handle = SnapshotModelHandle.from(snapshot, placedPackages = setOf(entityPack))
                    handle.entityMapping(sale) shouldBe EntityMapping.ToTable(table)
                }

                "$way, $from: the table is in the scope of the entity's tag" {
                    served(yaml, sales(names)).run {
                        scope().warnings.shouldBeEmpty()
                        resolveTags().complete shouldBe true
                    }
                }

                "$way, $from: indexed_only lists the column behind the attribute, and the log has no word of it" {
                    val (columns, log) = served(yaml, sales(names)).indexedColumns()
                    columns shouldContainExactly listOf("t_sale.o_note")
                    log.shouldBeEmpty()
                }

                "$way, $from: the attribute has one list of its members" {
                    val lists = served(yaml, sales(names)).memberLists()
                    lists.map { it.category } shouldContainExactly listOf("er.entity.sale.note")
                    lists.single().readSql shouldContain "\"o_note\""
                }

                "$way, $from: an indexed attribute over an expression has no list, and the reason is said" {
                    val served = served(yaml, sales(names, labelIndexed = true))
                    val (columns, log) = served.indexedColumns()
                    columns shouldContainExactly listOf("t_sale.o_note")
                    log.single() shouldContain "er.entity.sale.label maps to an expression"
                    val label = served.memberLists().single { it.category == "er.entity.sale.label" }
                    label.readSql shouldBe ""
                    label.diagnosticsList.single().humanMessage shouldContain "maps to an expression"
                }

                "$way, $from: a filter becomes a query over the table" {
                    val snapshot = served(yaml, sales(names, filter = "o_id = 1")).snapshot()
                    val query = snapshot.objectsList.single { it.contentCase == ObjectEntry.ContentCase.QUERY }
                    query.query.sourceText shouldBe "SELECT * FROM t_sale WHERE o_id = 1"
                    SnapshotModelHandle.from(snapshot).entityMapping(sale) shouldBe
                        EntityMapping.ToQuery(query.objectDescriptor.qualifiedName)
                }

                "$way, $from: the catalog leads from the entity to its table" {
                    served(yaml, sales(names)).mapsTo("er.entity.sale") shouldContainExactly
                        listOf(ReadEdge("er.entity.sale", "db.dbo.t_sale", "MAPS_TO"))
                }

                "$way, $from: the lookup of the compiler leads to the same table and columns" {
                    served(yaml, sales(names)).leadsOfTheCompiler("sale") shouldContainExactly
                        listOf("db.dbo.t_sale", "db.dbo.t_sale.o_id", "db.dbo.t_sale.o_note")
                }
            }

            // ttr-metadata looks a quoted name up among the declared ones, and those have no kind.
            if (".table." !in target) {
                "$way: the target may stand in quotes" {
                    val snapshot = served(false, sales(names, expression = false, quoted = true)).snapshot()
                    SnapshotModelHandle.from(snapshot).entityMapping(sale) shouldBe EntityMapping.ToTable(table)
                    snapshot.shouldHaveTheSqlOfTheBareWay()
                }
            }
        }

        "an indexed attribute without a binding is the one that the log calls so" {
            val files =
                sales(shop, expression = false).mapValues { (_, text) ->
                    text.lines().filterNot { "sale_note" in it }.joinToString("\n")
                }
            val (columns, log) = served(false, files).indexedColumns()
            columns.shouldBeEmpty()
            log.single() shouldContain "er.entity.sale.note has no er2db column mapping"
        }

        val views = listOf("db.dbo.v_sale", "shop.db.dbo.v_sale", "db.dbo.view.v_sale", "shop.db.dbo.view.v_sale")
        for (word in listOf("view", "table")) {
            for (written in views) {
                "a filter over the view `$word: $written` becomes a query over the view" {
                    val names = Names("shop", "shop", "er.entity.sale", written)
                    val files =
                        sales(names, filter = "o_id = 1", expression = false, word = word) +
                            (
                                "shop/view.ttrm" to
                                    """
                                    package shop
                                    model db schema dbo

                                    def view v_sale {
                                        definitionSql: "SELECT o_id, o_note FROM t_sale",
                                        columns: [def column o_id { type: int }, def column o_note { type: text }]
                                    }
                                    """
                            )
                    val snapshot = served(false, files).snapshot()
                    val query = snapshot.objectsList.single { it.contentCase == ObjectEntry.ContentCase.QUERY }
                    query.query.sourceText shouldBe "SELECT * FROM v_sale WHERE o_id = 1"
                }
            }
        }

        "an entity bound to two tables is not read, the others are, and the load names both tables" {
            val files = sales(shop).toMutableMap()
            files["shop/more.ttrm"] =
                """
                package shop
                model binding

                def er2db_entity sale_again { entity: er.entity.sale, target: { table: db.dbo.table.t_other } }
                def er2db_entity other_map { entity: er.entity.other, target: { table: db.dbo.table.t_other } }
                """
            val served = served(false, files)
            val snapshot = served.snapshot()
            // In a placed package too: it is bound, only not to one thing, and has no table of its own name.
            for (placed in listOf(emptySet(), setOf("shop"))) {
                withClue("placed: $placed") {
                    val handle = SnapshotModelHandle.from(snapshot, placedPackages = placed)
                    handle.entityMapping(sale) shouldBe null
                    handle.tables(SchemaCode.DB, "").keys.map { it.name } shouldNotContain "sale"
                    handle.entityMapping(name(SchemaCode.ER, "entity", "other")) shouldBe
                        EntityMapping.ToTable(name(SchemaCode.DB, "dbo", "t_other"))
                }
            }
            for (dialect in golden.keys) {
                snapshot.sql("SELECT id, note FROM sale WHERE id > 10", dialect) shouldStartWith "entity_unmapped"
            }
            val warning = served.bindingWarnings().single().message
            for (part in listOf("er.entity.sale", "sale_map", "sale_again", "t_sale", "t_other")) {
                warning shouldContain part
            }
        }

        "two bindings that lead to one table are one, however they write it" {
            val files = sales(shop).toMutableMap()
            files["shop/more.ttrm"] =
                """
                package shop
                model binding

                def er2db_entity sale_again { entity: shop.er.entity.sale, target: { table: shop.db.dbo.table.t_sale } }
                """
            val served = served(false, files)
            SnapshotModelHandle.from(served.snapshot()).entityMapping(sale) shouldBe EntityMapping.ToTable(table)
            served.bindingWarnings().shouldBeEmpty()
        }

        "an attribute bound to two columns is not read, the others are, and the load names both columns" {
            val again = "attribute: er.entity.sale.note, target: { column: db.dbo.t_sale.note }"
            val files = sales(shop).toMutableMap()
            files["shop/more.ttrm"] =
                """
                package shop
                model binding

                def er2db_attribute note_again { $again }
                """
            val served = served(false, files)
            val snapshot = served.snapshot()
            for (dialect in golden.keys) {
                withClue(dialect.name) {
                    snapshot.sql("SELECT note FROM sale WHERE id > 10", dialect) shouldNotStartWith "SELECT"
                    snapshot.sql("SELECT id FROM sale WHERE note = 'x'", dialect) shouldNotStartWith "SELECT"
                    val others = snapshot.sql("SELECT id FROM sale WHERE id > 10", dialect)
                    others shouldStartWith "SELECT"
                    others shouldContain "o_id"
                }
            }
            val warning = served.bindingWarnings().single().message
            for (part in listOf("er.entity.sale.note", "sale_note", "note_again", "t_sale.o_note", "t_sale.note")) {
                warning shouldContain part
            }
        }

        "an attribute bound to two columns has no indexed column and no list, and the log says why" {
            val again = "attribute: er.entity.sale.note, target: { column: db.dbo.t_sale.note }"
            val files = sales(shop).toMutableMap()
            files["shop/more.ttrm"] =
                """
                package shop
                model binding

                def er2db_attribute note_again { $again }
                """
            val served = served(false, files)
            val (columns, log) = served.indexedColumns()
            columns.shouldBeEmpty()
            log.single() shouldContain "er.entity.sale.note is bound to more than one"
            val list = served.memberLists().single { it.category == "er.entity.sale.note" }
            list.readSql shouldBe ""
            list.diagnosticsList.single().humanMessage shouldContain "bound to more than one"
        }

        "a plan with a filter over an attribute bound to two columns gives no SQL, one over another attribute does" {
            val again = "attribute: er.entity.sale.note, target: { column: db.dbo.t_sale.note }"
            val files = sales(shop).toMutableMap()
            files["shop/more.ttrm"] =
                """
                package shop
                model binding

                def er2db_attribute note_again { $again }
                """

            // The filter goes directly above the scan, and the question does not name its attribute.
            suspend fun sql(
                model: Map<String, String>,
                attribute: String,
                value: Literal.Builder,
            ): TranslateResult {
                val translator = Translator(SnapshotModelHandle.from(served(false, model).snapshot()))
                val question = "SELECT id FROM sale"
                val plan =
                    translator
                        .parseToRelNode(question, Language.SQL, SchemaCode.ER, sourceSchema = SchemaCode.ER)
                        .shouldBeInstanceOf<ParseResult.Success>()
                        .plan
                val filtered = plan.toBuilder()
                filtered.projectBuilder.input = filterOver(plan.project.input, attribute, value)
                return translator.translate(
                    source = String(filtered.build().toByteArray(), Charsets.ISO_8859_1),
                    sourceLanguage = Language.REL_NODE,
                    targetLanguage = Language.SQL,
                    targetSchema = SchemaCode.DB,
                    targetDialect = SqlDialect.POSTGRESQL,
                    sourceSchema = SchemaCode.ER,
                )
            }

            fun text() = Literal.newBuilder().setStringValue("x").setType("text")
            sql(files, "note", text()).shouldBeInstanceOf<TranslateResult.Failure>()
            // The same filter where the attribute has one column: so it is the second binding that refuses it.
            sql(sales(shop), "note", text())
                .shouldBeInstanceOf<TranslateResult.Success>()
                .output shouldContain "'x'"
            sql(files, "id", Literal.newBuilder().setIntValue(10).setType("int"))
                .shouldBeInstanceOf<TranslateResult.Success>()
                .output shouldContain "= 10"
        }

        "two bindings of an attribute that lead to one column are one, however they write it" {
            val again = "attribute: shop.er.entity.sale.note, target: { column: shop.db.dbo.table.t_sale.o_note }"
            val files = sales(shop).toMutableMap()
            files["shop/more.ttrm"] =
                """
                package shop
                model binding

                def er2db_attribute note_again { $again }
                """
            val served = served(false, files)
            served.snapshot().shouldHaveTheSqlOfTheBareWay()
            served.bindingWarnings().shouldBeEmpty()
        }

        // The files are read in the order of their paths, and of two tables of one name the last one is kept.
        "a table that a package read before declares too is read, and the load names both" {
            val served = served(false, sales(shop) + tableOf("outlet"))
            val snapshot = served.snapshot()
            SnapshotModelHandle.from(snapshot).entityMapping(sale) shouldBe EntityMapping.ToTable(table)
            snapshot.shouldHaveTheSqlOfTheBareWay()
            val warning = served.bindingWarnings().single().message
            for (part in listOf("t_sale", "shop", "outlet")) warning shouldContain part
        }

        "where the other package is read after, its table is the one that is asked, and the load names both" {
            val served = served(false, sales(shop) + tableOf("zoo"))
            val snapshot = served.snapshot()
            SnapshotModelHandle.from(snapshot).entityMapping(sale) shouldBe EntityMapping.ToTable(table)
            // That table has no column `o_note`: the question fails and reads nothing else.
            for (dialect in golden.keys) {
                withClue(dialect.name) {
                    snapshot.sql("SELECT id, note FROM sale WHERE id > 10", dialect) shouldStartWith
                        "sql_unparse_failed"
                }
            }
            val warning = served.bindingWarnings().single().message
            for (part in listOf("t_sale", "shop", "zoo")) warning shouldContain part
        }

        "a filter over a table that two packages declare is warned of too" {
            val served = served(false, sales(shop, filter = "o_id = 1") + tableOf("outlet"))
            val warning = served.loadWarnings().single { "sale_map" in it.message }.message
            for (part in listOf("t_sale", "shop", "outlet")) warning shouldContain part
        }

        "a binding that says its package is not warned of where its own table is the one that is kept" {
            val served = served(false, sales(shopWithKind) + tableOf("outlet"))
            served.snapshot().shouldHaveTheSqlOfTheBareWay()
            served.bindingWarnings().shouldBeEmpty()
        }

        "a binding that says its package does not get the table of the other one, and the load names both" {
            val served = served(false, sales(shopWithKind) + tableOf("zoo"))
            val snapshot = served.snapshot()
            SnapshotModelHandle.from(snapshot).entityMapping(sale) shouldBe null
            for (dialect in golden.keys) {
                snapshot.sql("SELECT id, note FROM sale WHERE id > 10", dialect) shouldStartWith "entity_unmapped"
            }
            val warning = served.bindingWarnings().single().message
            for (part in listOf("t_sale", "shop", "zoo")) warning shouldContain part
        }
    })

/** The entity stands in one package, its table and the binding in another or in the same; what the binding writes. */
private class Names(
    val entityPack: String,
    val tablePack: String,
    val entity: String,
    val target: String,
)

private val shop = Names("shop", "shop", "er.entity.sale", "db.dbo.t_sale")
private val shopWithKind = Names("shop", "shop", "shop.er.entity.sale", "shop.db.dbo.table.t_sale")

private fun folder(pack: String) = pack.replace('.', '/')

/** Another package with a table of the same name. */
private fun tableOf(pack: String) =
    "$pack/db.ttrm" to
        """
        package $pack
        model db schema dbo

        def table t_sale { columns: [def column o_id { type: int }] }
        """

/** The column `note` is there to be taken by mistake: the attribute `note` is bound to `o_note`. */
private fun sales(
    names: Names,
    filter: String? = null,
    expression: Boolean = true,
    attributes: String = names.entity,
    columnsOf: String = "${names.target}.",
    word: String = "table",
    quoted: Boolean = false,
    labelIndexed: Boolean = false,
): Map<String, String> {
    val target = if (quoted) "\"${names.target}\"" else names.target
    val where = filter?.let { ", whereFilter: { sql: \"$it\" }" }.orEmpty()
    val search = if (labelIndexed) ", search { searchable method: EXACT }" else ""
    val label = if (expression) "def attribute label { type: text$search }" else ""
    val overExpression =
        if (expression) {
            "def er2db_attribute sale_label { attribute: $attributes.label, target: { expression: \"o_note || '!'\" } }"
        } else {
            ""
        }
    val entities = if (names.entityPack == names.tablePack) "" else "import ${names.entityPack}.*"
    return mapOf(
        "${folder(names.tablePack)}/db.ttrm" to
            """
            package ${names.tablePack}
            model db schema dbo

            def table t_sale {
                tags: ["scope"],
                columns: [
                    def column o_id { type: int },
                    def column o_note { type: text },
                    def column note { type: text }
                ]
            }
            def table t_other { columns: [def column id { type: int }] }
            """,
        "${folder(names.entityPack)}/er.ttrm" to
            """
            package ${names.entityPack}
            model er

            def entity sale {
                tags: ["scope"],
                attributes: [
                    def attribute id { type: int, isKey: true },
                    def attribute note { type: text, search { searchable method: EXACT } }${if (expression) "," else ""}
                    $label
                ]
            }
            def entity other { attributes: [def attribute id { type: int, isKey: true }] }
            """,
        "${folder(names.tablePack)}/binding.ttrm" to
            """
            package ${names.tablePack}
            $entities
            model binding

            def er2db_entity sale_map { entity: ${names.entity}, target: { $word: $target }$where }
            def er2db_attribute sale_id { attribute: $attributes.id, target: { column: ${columnsOf}o_id } }
            def er2db_attribute sale_note { attribute: $attributes.note, target: { column: ${columnsOf}o_note } }
            $overExpression
            """,
    )
}

/** The same model with the binding in the entity, which names its columns without the table. */
private fun boundInTheEntity(names: Names): Map<String, String> =
    sales(names, expression = false).filterKeys { it.endsWith("/db.ttrm") } +
        (
            "${folder(names.entityPack)}/er.ttrm" to
                """
                package ${names.entityPack}
                model er

                def entity sale {
                    binding: { target: { table: ${names.target} }, columns: { id: o_id, note: o_note } },
                    attributes: [
                        def attribute id { type: int, isKey: true },
                        def attribute note { type: text, search { searchable method: EXACT } }
                    ]
                }
                """
        )

private fun filterOver(
    input: PlanNode,
    attribute: String,
    value: Literal.Builder,
): PlanNode {
    val column = ColumnRef.newBuilder().setName(attribute).setType("unknown")
    val equal =
        FunctionCall
            .newBuilder()
            .setOperation("eq")
            .addOperands(Expression.newBuilder().setColumnRef(column).setResultType("unknown"))
            .addOperands(Expression.newBuilder().setLiteral(value).setResultType(value.type))
    val condition = Expression.newBuilder().setFunction(equal).setResultType("bool")
    return PlanNode.newBuilder().setFilter(FilterNode.newBuilder().setInput(input).setCondition(condition)).build()
}

private class ServedModel(
    private val registry: MetadataRegistry,
    private val packages: PackageIndex,
    private val files: List<LoadedFile>,
) {
    private val service = MetadataServiceImpl(registry, packageIndex = packages)

    suspend fun snapshot(): ModelSnapshot = service.getSnapshot(GetSnapshotRequest.getDefaultInstance()).snapshot

    fun scope() = TagScope.resolve(registry.read()!!, setOf("scope"), checkQueries = false)

    fun mapsTo(entity: String) =
        StructuralReadProjectionCache(registry, packages)
            .read(registry.read()!!)
            .edges
            .filter { it.from == entity && it.type == "MAPS_TO" }

    /** The table of [entity] and the columns of its attributes, by the library that the compiler reads a model with. */
    fun leadsOfTheCompiler(entity: String): List<String> {
        val model = registry.read()!!.model
        val bindings = EntityBindings(model)
        val found =
            model.schemas.values
                .filterIsInstance<ErSchema>()
                .flatMap { it.entities.values }
                .single { it.qname.name == entity }
        val columns = found.attributes.flatMap { bindings.of(it) }.map { it.target }
        return bindings.of(found).map { bindings.target(it.target.written).dotted() } +
            columns.filterIsInstance<AttributeMappingTarget.Column>().map { bindings.target(it.qname).dotted() }
    }

    fun bindingWarnings() = bindingWarnings(registry.read()!!.model, files)

    /** Those that the sources gave with the model. */
    fun loadWarnings() = registry.read()!!.warnings

    suspend fun resolveTags() =
        service.resolveTags(
            ResolveTagsRequest
                .newBuilder()
                .addTags("scope")
                .setStrict(true)
                .build(),
        )

    /** The names, and what the service logs of the indexed attributes that it does not list. */
    suspend fun indexedColumns(): Pair<List<String>, List<String>> {
        val logger = LoggerFactory.getLogger(MetadataServiceImpl::class.java) as Logger
        val log = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(log)
        try {
            val request =
                ListObjectsRequest
                    .newBuilder()
                    .setKind("column")
                    .setIndexedOnly(true)
                    .build()
            val names = service.listObjects(request).itemsList.map { it.qualifiedName.name }
            return names to log.list.map { it.formattedMessage }.filter { it.startsWith("Indexed attribute") }
        } finally {
            logger.detachAppender(log)
        }
    }

    suspend fun memberLists() =
        service
            .listMemberVocabularies(
                ListMemberVocabulariesRequest
                    .newBuilder()
                    .setDialect("POSTGRESQL")
                    .setPage(PageRequest.newBuilder().setPageSize(100))
                    .build(),
            ).itemsList
}

private fun served(
    yaml: Boolean,
    files: Map<String, String>,
): ServedModel {
    val root = Files.createTempDirectory("binding-ways")
    try {
        for ((path, text) in files) {
            val ttr = text.trimIndent() + "\n"
            val file = root.resolve(if (yaml) path.replace(".ttrm", ".yaml") else path)
            file.parent.createDirectories()
            file.writeText(if (yaml) CanonicalYaml.write(CanonicalYaml.fromTtr(ttr, path)) else ttr)
        }
        val storage = LocalFsStorage("ways", root)
        val source = if (yaml) YamlKindSource("ways", 100, storage, null) else FileBasedSource("ways", 100, storage)
        val loaded = FilteredBindingSource(source).load()
        loaded.errors.shouldBeEmpty()
        val result = ModelReconciler(ModelDescriptor("ways", "ways", "ways")).reconcile(listOf(loaded))
        result.errors.shouldBeEmpty()
        val packages =
            PackageIndex().apply {
                record(loaded)
                commit()
            }
        val registry =
            MetadataRegistry().apply {
                swap(result.model, ModelGraph.build(result.model), result.warnings, files = result.files)
            }
        return ServedModel(registry, packages, result.files)
    } finally {
        root.toFile().deleteRecursively()
    }
}
