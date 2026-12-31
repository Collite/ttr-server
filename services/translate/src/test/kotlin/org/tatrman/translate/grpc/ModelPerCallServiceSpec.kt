// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.grpc

import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.meta.v1.AttributeDetail
import org.tatrman.meta.v1.DbColumnSummary
import org.tatrman.meta.v1.DbTableDetail
import org.tatrman.meta.v1.EntityDetail
import org.tatrman.meta.v1.GetSnapshotResponse
import org.tatrman.meta.v1.ModelDescriptor
import org.tatrman.meta.v1.ModelSnapshot
import org.tatrman.meta.v1.ObjectDescriptor
import org.tatrman.meta.v1.ObjectEntry
import org.tatrman.meta.v1.ParseStatus
import org.tatrman.meta.v1.QueryDetail
import org.tatrman.plan.v1.ColumnRef
import org.tatrman.plan.v1.ColumnValue
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWriteOp
import org.tatrman.plan.v1.RowWrites
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.translate.model.MetadataServiceModelHandleProvider
import org.tatrman.translate.v1.ExplainRequest
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translate.v1.TranslateRequest
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.translate.v1.UnparseResponse

/** What a call answers when the model has changed since the call before it, and while a new one is on its way. */
class ModelPerCallServiceSpec :
    StringSpec({
        val tables = QualifiedName.newBuilder().setSchemaCode(SchemaCode.DB)
        val er = QualifiedName.newBuilder().setSchemaCode(SchemaCode.ER)

        fun db(table: String): QualifiedName =
            tables
                .clone()
                .setNamespace("dbo")
                .setName(table)
                .build()

        fun table(
            name: String,
            dbSchema: String,
        ): ObjectEntry =
            ObjectEntry
                .newBuilder()
                .setObjectDescriptor(ObjectDescriptor.newBuilder().setQualifiedName(db(name)).setLocalName(name))
                .setTable(
                    DbTableDetail
                        .newBuilder()
                        .setDbSchema(dbSchema)
                        .addColumns(DbColumnSummary.newBuilder().setName("id").setDataType("int")),
                ).build()

        /** An entity without a binding, which translate is told to place. */
        val placed: List<ObjectEntry> =
            er.clone().setNamespace("entity").setName("note").build().let { note ->
                listOf(
                    ObjectEntry
                        .newBuilder()
                        .setObjectDescriptor(ObjectDescriptor.newBuilder().setQualifiedName(note))
                        .setEntity(EntityDetail.getDefaultInstance())
                        .build(),
                    ObjectEntry
                        .newBuilder()
                        .setObjectDescriptor(ObjectDescriptor.newBuilder().setLocalName("note.id"))
                        .setAttribute(
                            AttributeDetail
                                .newBuilder()
                                .setEntity(note)
                                .setType("int")
                                .setIsKey(true),
                        ).build(),
                )
            }

        val unread: ObjectEntry =
            ObjectEntry
                .newBuilder()
                .setObjectDescriptor(
                    ObjectDescriptor
                        .newBuilder()
                        .setQualifiedName(er.clone().setNamespace("query").setName("unread")),
                ).setQuery(QueryDetail.newBuilder().setParseStatus(ParseStatus.PARSE_STATUS_PENDING))
                .build()

        class Estate(
            vararg first: ObjectEntry,
        ) {
            private var version = 1
            var entries = first.toList()
                set(value) {
                    field = value
                    version++
                }
            private val provider =
                MetadataServiceModelHandleProvider(
                    getSnapshot = { request ->
                        val etag = "v$version"
                        val answer = GetSnapshotResponse.newBuilder().setEtag(etag)
                        if (request.ifNoneMatch == etag) {
                            answer.setNotModified(true).build()
                        } else {
                            answer
                                .setSnapshot(
                                    ModelSnapshot
                                        .newBuilder()
                                        .setModel(ModelDescriptor.newBuilder().setVersion(etag))
                                        .addAllObjects(entries),
                                ).build()
                        }
                    },
                    placedEntities = setOf("note"),
                )
            val service = TranslatorServiceImpl(provider)
        }

        fun scan(table: String): PlanNode =
            PlanNode
                .newBuilder()
                .setTableScan(
                    TableScanNode
                        .newBuilder()
                        .setTable(db(table))
                        .addOutputColumns(ColumnRef.newBuilder().setName("id").setType("int")),
                ).build()

        fun unparse(
            table: String,
            model: String = "",
        ): UnparseRequest =
            UnparseRequest
                .newBuilder()
                .setPlan(scan(table))
                .setTargetLanguage(Language.SQL)
                .setTargetDialect(SqlDialect.POSTGRESQL)
                .setModelName(model)
                .build()

        fun write(
            table: String,
            model: String = "",
        ): UnparseRequest =
            unparse(table, model)
                .toBuilder()
                .setPlan(
                    PlanNode.newBuilder().setRowWrites(
                        RowWrites.newBuilder().addRows(
                            RowWrite
                                .newBuilder()
                                .setTarget(db(table))
                                .setOp(RowWriteOp.INSERT)
                                .addValues(
                                    ColumnValue.newBuilder().setName("id").setValue(
                                        Expression
                                            .newBuilder()
                                            .setLiteral(Literal.newBuilder().setType("text").setStringValue("1")),
                                    ),
                                ),
                        ),
                    ),
                ).build()

        fun parse(
            source: String,
            language: Language,
            schema: SchemaCode = SchemaCode.DB,
        ): ParseRequest =
            ParseRequest
                .newBuilder()
                .setSource(source)
                .setSourceLanguage(language)
                .setSourceSchema(schema)
                .setTargetSchema(SchemaCode.DB)
                .build()

        fun translate(source: ParseRequest): TranslateRequest =
            TranslateRequest
                .newBuilder()
                .setSource(source.source)
                .setSourceLanguage(source.sourceLanguage)
                .setSourceSchema(source.sourceSchema)
                .setTargetSchema(SchemaCode.DB)
                .setTargetLanguage(Language.SQL)
                .setTargetDialect(SqlDialect.POSTGRESQL)
                .build()

        fun UnparseResponse.sql(): String {
            messagesList.shouldBeEmpty()
            return output
        }

        /** Every RPC that makes a plan or writes SQL, for one table; a statement names it as [schema] does. */
        fun calls(
            table: String,
            schema: SchemaCode = SchemaCode.DB,
        ): Map<String, suspend (TranslatorServiceImpl) -> List<ResponseMessage>> {
            val sql = parse("SELECT id FROM $table", Language.SQL, schema)
            val plan = parse(String(scan(table).toByteArray(), Charsets.ISO_8859_1), Language.REL_NODE)
            return buildMap {
                put("unparse") { it.unparseFromRelNode(unparse(table)).messagesList }
                put("unparse a row write") { it.unparseFromRelNode(write(table)).messagesList }
                for ((what, source) in listOf("a statement" to sql, "a plan" to plan)) {
                    put("parse $what") { it.parseToRelNode(source).messagesList }
                    put("translate $what") { it.translate(translate(source)).messagesList }
                    put("explain $what") {
                        it.explain(ExplainRequest.newBuilder().setParse(source).build()).messagesList
                    }
                }
            }
        }

        /** [but]: Translate has no SQL for a placed entity, whose table gets its schema only when a plan is dispatched. */
        suspend fun Estate.refusesAll(
            table: String,
            schema: SchemaCode = SchemaCode.DB,
            but: String = "",
        ) = calls(table, schema).filterKeys { it != but }.forEach { (what, call) ->
            withClue(what) {
                val refused = shouldThrow<StatusRuntimeException> { call(service) }
                refused.status.code shouldBe Status.Code.UNAVAILABLE
                refused.status.description!! shouldContain "a new model is being taken in"
                // The table of a placed entity has no schema in a plan.
                refused.status.description!! shouldContain Regex("'db\\.(dbo\\.)?$table'")
                refused.status.description!! shouldContain "the call may come again"
            }
        }

        suspend fun Estate.answersAll(table: String) =
            calls(table).forEach { (what, call) -> withClue(what) { call(service).shouldBeEmpty() } }

        "a table is bound to another schema: the next call writes that one" {
            val e = Estate(table("note", "old"))
            e.service.unparseFromRelNode(unparse("note")).sql() shouldContain "\"old\".\"note\""
            e.entries = listOf(table("note", "new"))
            e.service.unparseFromRelNode(unparse("note")).sql().let {
                it shouldContain "\"new\".\"note\""
                it shouldNotContain "old"
            }
            // The binding is taken away.
            e.entries = listOf(table("note", ""))
            e.service.unparseFromRelNode(unparse("note")).sql() shouldNotContain "new"
        }

        "a new table is known with the next call" {
            val e = Estate(table("note", ""))
            e.answersAll("note")
            e.entries = listOf(table("note", ""), table("task", ""))
            e.answersAll("task")
        }

        "a new model is unfinished and binds the table elsewhere: every call over it is refused, the others go on" {
            val e = Estate(table("note", "old"), table("task", "old"))
            e.answersAll("note")
            e.entries = listOf(table("note", "new"), table("task", "old"), unread)
            e.refusesAll("note")
            e.answersAll("task")
            e.service.unparseFromRelNode(unparse("task")).sql() shouldContain "\"old\".\"task\""
            // Its queries are parsed.
            e.entries = listOf(table("note", "new"), table("task", "old"))
            e.answersAll("note")
        }

        "the rows of one write: an unfinished model is offered after the first one, and leads the table elsewhere" {
            val e = Estate(table("note", "old"), table("task", "old"))
            val model = e.service.unparseFromRelNode(write("note")).modelName
            e.entries = listOf(table("note", "new"), table("task", "old"), unread)
            // Another call finds the new model.
            e.answersAll("task")
            shouldThrow<StatusRuntimeException> { e.service.unparseFromRelNode(write("note", model)) }
                .status.code shouldBe Status.Code.UNAVAILABLE
            e.service.unparseFromRelNode(write("task", model)).let {
                it.sql() shouldContain "\"old\".\"task\""
                it.modelName shouldBe model
            }
        }

        "a new model is unfinished and has the table no more" {
            val e = Estate(table("note", "old"), table("task", "old"))
            e.answersAll("note")
            e.entries = listOf(table("task", "old"), unread)
            e.refusesAll("note")
            e.answersAll("task")
        }

        "a placed entity becomes a bound table, and a bound table a placed entity" {
            val e = Estate(*placed.toTypedArray())
            e.service.unparseFromRelNode(unparse("note")).sql() shouldContain "\"note\""
            e.entries = placed + table("note", "other") + unread
            e.refusesAll("note", SchemaCode.ER, but = "translate a statement")

            val back = Estate(table("note", "other"), *placed.toTypedArray())
            back.service.unparseFromRelNode(unparse("note")).sql() shouldContain "\"other\".\"note\""
            back.entries = placed + unread
            back.refusesAll("note")
            back.refusesAll("note", SchemaCode.ER, but = "translate a statement")
        }

        "the answer names its model, a refusal of the plan too; the name asks for the same model again" {
            val e = Estate(table("note", "old"))
            val first = e.service.unparseFromRelNode(unparse("note"))
            first.modelName.isNotEmpty() shouldBe true
            e.service.unparseFromRelNode(unparse("nothing")).let {
                it.messagesCount shouldBe 1
                it.modelName shouldBe first.modelName
            }
            // Metadata has a new model by now. The model of the name is still held, and answers.
            e.entries = listOf(table("note", "new"))
            e.service.unparseFromRelNode(unparse("note", first.modelName)).let {
                it.sql() shouldContain "\"old\".\"note\""
                it.modelName shouldBe first.modelName
            }
            // Another call has taken the new one: the old one is held no more.
            val second = e.service.unparseFromRelNode(unparse("note"))
            second.sql() shouldContain "\"new\".\"note\""
            shouldThrow<StatusRuntimeException> { e.service.unparseFromRelNode(unparse("note", first.modelName)) }
                .status.code shouldBe Status.Code.UNAVAILABLE
        }
    })
