// SPDX-License-Identifier: Apache-2.0
package org.tatrman.metadata.scope

import com.typesafe.config.ConfigFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import org.tatrman.meta.v1.GetSnapshotRequest
import org.tatrman.meta.v1.GetSnapshotResponse
import org.tatrman.metadata.grpc.MetadataServiceImpl
import org.tatrman.metadata.grpc.PackageIndex
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.testkit.containers.Containers
import org.tatrman.translate.grpc.TranslatorServiceImpl
import org.tatrman.translate.model.ModelHandleProvider
import org.tatrman.translate.model.ServedModel
import org.tatrman.translate.snapshot.SnapshotModelHandle
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.ttr.metadata.graph.ModelGraph
import org.tatrman.ttr.metadata.model.ModelDescriptor
import org.tatrman.ttr.metadata.reconcile.ModelReconciler
import org.tatrman.ttr.metadata.registry.MetadataRegistry
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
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
import org.tatrman.validate.v1.ValidationOptions
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * One entity from its text to the rows of a real PostgreSQL: loaded by `metadata`, found by the real `translate`,
 * checked by the real `validate` with a rule on its table. The binding that writes the package and the kind of a table
 * in another package has the rows of the one that writes neither.
 */
class BindingChainComponentSpec :
    StringSpec({
        val pg = Containers.postgres().also { it.start() }
        afterSpec { pg.stop() }

        fun <T> onDatabase(work: (java.sql.Statement) -> T): T =
            DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { connection ->
                connection.createStatement().use(work)
            }

        beforeSpec {
            onDatabase {
                it.execute("CREATE TABLE t_sale (o_id int, o_note text, note text, state text)")
                it.execute(
                    "INSERT INTO t_sale VALUES (1, 'one', 'wrong', 'open'), (2, 'two', 'wrong', 'shut'), " +
                        "(3, 'three', 'wrong', 'open')",
                )
            }
        }

        val ways =
            mapOf(
                "neither" to Triple("shop", "er.entity.sale", "db.dbo.t_sale"),
                "package and kind" to Triple("store", "shop.er.entity.sale", "store.db.dbo.table.t_sale"),
            )
        for ((way, names) in ways) {
            "a binding that writes $way: the entity is found, checked and read" {
                val (tablePack, entity, target) = names
                val model = snapshot(tablePack, entity, target)
                val sql = chain(model, "SELECT id, note FROM sale WHERE id > 1")
                val rows =
                    onDatabase { statement ->
                        statement.executeQuery(sql).use { row ->
                            buildList { while (row.next()) add(row.getInt("id") to row.getString("note")) }
                        }
                    }
                // Not 2: the rule leaves only what is open.
                rows shouldContainExactly listOf(3 to "three")
            }
        }
    })

/**
 * The entity stands in the package `shop`, the table and the binding in [tablePack]. The table has a column `note` too:
 * the attribute `note` is bound to `o_note`.
 */
private suspend fun snapshot(
    tablePack: String,
    entity: String,
    target: String,
): GetSnapshotResponse {
    val files =
        mapOf(
            "$tablePack/db.ttrm" to
                """
                package $tablePack
                model db schema dbo

                def table t_sale {
                    columns: [
                        def column o_id { type: int },
                        def column o_note { type: text },
                        def column note { type: text },
                        def column state { type: text }
                    ]
                }
                """,
            "shop/er.ttrm" to
                """
                package shop
                model er

                def entity sale {
                    attributes: [
                        def attribute id { type: int, isKey: true },
                        def attribute note { type: text }
                    ]
                }
                """,
            "$tablePack/binding.ttrm" to
                """
                package $tablePack
                model binding

                def er2db_entity sale_map { entity: $entity, target: { table: $target } }
                def er2db_attribute sale_id { attribute: $entity.id, target: { column: $target.o_id } }
                def er2db_attribute sale_note { attribute: $entity.note, target: { column: $target.o_note } }
                """,
        )
    val root = Files.createTempDirectory("binding-chain")
    try {
        for ((path, text) in files) {
            val file = root.resolve(path)
            file.parent.createDirectories()
            file.writeText(text.trimIndent() + "\n")
        }
        val loaded = FileBasedSource("shop", 100, LocalFsStorage("shop", root)).load()
        loaded.errors.shouldBeEmpty()
        val result = ModelReconciler(ModelDescriptor("shop", "shop", "shop")).reconcile(listOf(loaded))
        result.errors.shouldBeEmpty()
        val registry =
            MetadataRegistry().apply {
                swap(result.model, ModelGraph.build(result.model), result.warnings, files = result.files)
            }
        val packages =
            PackageIndex().apply {
                record(loaded)
                commit()
            }
        return MetadataServiceImpl(registry, packageIndex = packages)
            .getSnapshot(GetSnapshotRequest.getDefaultInstance())
    } finally {
        root.toFile().deleteRecursively()
    }
}

/** The SQL that a worker gets for [question], asked over entities: as `query` calls the two services. */
private suspend fun chain(
    model: GetSnapshotResponse,
    question: String,
): String {
    val version = model.snapshot.model.version
    val context =
        PipelineContext
            .newBuilder()
            .setUserId("ann")
            .setModelVersion(version)
            .build()

    val handle = SnapshotModelHandle.from(model.snapshot)
    val translate =
        TranslatorServiceImpl(
            object : ModelHandleProvider {
                override fun current() = handle

                override fun served() = ServedModel(handle, version)
            },
        )

    suspend fun parsed(
        source: String,
        language: Language,
        target: SchemaCode,
    ): PlanNode {
        val answer =
            translate.parseToRelNode(
                ParseRequest
                    .newBuilder()
                    .setSource(source)
                    .setSourceLanguage(language)
                    .setSourceSchema(SchemaCode.ER)
                    .setTargetSchema(target)
                    .setContext(context)
                    .build(),
            )
        answer.messagesList.shouldBeEmpty()
        return answer.plan
    }
    val overEntities = parsed(question, Language.SQL, SchemaCode.ER)
    val overTables =
        parsed(String(overEntities.toByteArray(), Charsets.ISO_8859_1), Language.REL_NODE, SchemaCode.DB)

    val rules =
        PolicyRegistry(
            PolicyConfigLoader.load(
                ConfigFactory.parseString(
                    """
                    validate.policies = [ { id = "only-open"
                      match { type = "exact", qname = "db.dbo.t_sale" }
                      predicate { type = "eq", column = "state"
                        value { kind = "literal", value = "open", literal-type = "text" } } } ]
                    """,
                ),
            ),
        )
    val checked =
        ValidateServiceImpl(
            securityApplier = SecurityApplier(LocalPolicyClient(PolicyEngine(rules))),
            ruleEnforcer = RuleEnforcer(serviceDefault = 30),
            llmGuard = LlmGuard(enabled = false),
            metadataClient = StaticMetadataClient(version),
            relationPlacer = RelationPlacer(rules) { model },
        ).validate(
            ValidateRequest
                .newBuilder()
                .setPlan(overTables)
                .setContext(context)
                .setOptions(ValidationOptions.newBuilder().setApplySecurity(true))
                .build(),
        )
    checked.messagesList.shouldBeEmpty()

    val written =
        translate.unparseFromRelNode(
            UnparseRequest
                .newBuilder()
                .setPlan(checked.plan)
                .setTargetLanguage(Language.SQL)
                .setTargetDialect(SqlDialect.POSTGRESQL)
                .setContext(context)
                .build(),
        )
    written.messagesList.shouldBeEmpty()
    return written.output
}
