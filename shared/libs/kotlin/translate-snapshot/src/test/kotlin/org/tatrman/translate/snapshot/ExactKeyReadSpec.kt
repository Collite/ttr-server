// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.snapshot

import com.google.protobuf.Descriptors.FieldDescriptor.JavaType
import com.google.protobuf.Message
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.meta.v1.AttributeDetail
import org.tatrman.meta.v1.EntityDetail
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectDescriptor
import org.tatrman.meta.v1.ObjectEntry
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.Value
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult
import org.tatrman.translator.params.SqlParam

/**
 * A read by a table's key with text parameters. The translator folds the case of an equality with a text parameter, on both
 * sides, and then no index on the column serves it; two bounds that are the same value it leaves as they are.
 */
class ExactKeyReadSpec :
    StringSpec({
        val model = SnapshotModelHandle.from(snapshot(), placedPackages = setOf(GENERATED))

        /** As the translate service does it for query and for the worker. */
        fun sql(filter: String): String {
            val plan =
                Translator(model)
                    .parseToRelNode(
                        source =
                            "SELECT \"block_id\", \"ordinal\", CAST(\"written_at\" AS VARCHAR) AS \"written_at\" " +
                                "FROM \"release_verdict\" WHERE $filter",
                        sourceLanguage = Language.SQL,
                        targetSchema = SchemaCode.DB,
                        sourceSchema = SchemaCode.ER,
                        parameters = listOf(SqlParam("run", "text", "r1"), SqlParam("step", "text", "each/verdict")),
                    ).let { it as? ParseResult.Success ?: error("$it") }
                    .plan
                    .toBuilder()
                    .also(::place)
                    .build()
            return Translator(withPlanNamespaces(model, plan))
                .unparseFromRelNode(
                    plan,
                    Language.SQL,
                    SqlDialect.POSTGRESQL,
                    parameters = listOf(text("run"), text("step")),
                ).let { it as? UnparseResult.Success ?: error("$it") }
                .output
        }

        "an equality is folded, and two bounds are not" {
            val equal = sql("\"run\" = {run} AND \"step\" = {step}")
            val bounds =
                sql("\"run\" >= {run} AND \"run\" <= {run} AND \"step\" >= {step} AND \"step\" <= {step}")
            withClue("equality: $equal\nbounds: $bounds") {
                equal shouldContain "LOWER"
                val filter = bounds.substringAfter("WHERE")
                filter shouldNotContain "LOWER"
                filter shouldNotContain "CAST"
            }
        }
    })

private fun text(name: String): ParameterBinding =
    ParameterBinding
        .newBuilder()
        .setName(name)
        .setType("text")
        .setValue(Value.newBuilder().setStringValue("a value"))
        .build()

private const val GENERATED = "hartland.automation.generated"

private fun snapshot(): ModelSnapshot {
    val entity = named("release_verdict")
    val snapshot =
        ModelSnapshot.newBuilder().addObjects(
            ObjectEntry
                .newBuilder()
                .setObjectDescriptor(
                    ObjectDescriptor
                        .newBuilder()
                        .setQualifiedName(entity)
                        .setLocalName("release_verdict")
                        .setPackageName(GENERATED),
                ).setEntity(EntityDetail.getDefaultInstance()),
        )
    for ((name, type, key) in listOf(
        Triple("run", "text", true),
        Triple("step", "text", true),
        Triple("block_id", "int", true),
        Triple("ordinal", "int", true),
        Triple("written_at", "timestamp", false),
    )) {
        snapshot.addObjects(
            ObjectEntry
                .newBuilder()
                .setObjectDescriptor(
                    ObjectDescriptor
                        .newBuilder()
                        .setQualifiedName(named("release_verdict.$name"))
                        .setLocalName("release_verdict.$name"),
                ).setAttribute(
                    AttributeDetail
                        .newBuilder()
                        .setEntity(entity)
                        .setType(type)
                        .setIsKey(key)
                        .setNullable(!key),
                ),
        )
    }
    return snapshot.build()
}

/** As dispatch does it: a table without a namespace has the schema of its connection. */
private fun place(at: Message.Builder) {
    if (at is QualifiedName.Builder) {
        if (at.schemaCode == SchemaCode.DB && at.namespace.isEmpty()) at.namespace = "verdicts"
        return
    }
    for (field in at.allFields.keys.filter { it.javaType == JavaType.MESSAGE && !it.isMapField }) {
        if (field.isRepeated) {
            repeat(at.getRepeatedFieldCount(field)) { place(at.getRepeatedFieldBuilder(field, it)) }
        } else {
            place(at.getFieldBuilder(field))
        }
    }
}

private fun named(name: String): QualifiedName =
    QualifiedName
        .newBuilder()
        .setSchemaCode(SchemaCode.ER)
        .setNamespace("entity")
        .setName(name)
        .build()
