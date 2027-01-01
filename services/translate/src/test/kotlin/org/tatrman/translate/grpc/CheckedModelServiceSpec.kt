// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.grpc

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.slf4j.LoggerFactory
import org.tatrman.meta.v1.DbColumnSummary
import org.tatrman.meta.v1.DbTableDetail
import org.tatrman.meta.v1.GetSnapshotRequest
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
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.RowWrite
import org.tatrman.plan.v1.RowWriteOp
import org.tatrman.plan.v1.RowWrites
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.translate.model.MetadataServiceModelHandleProvider
import org.tatrman.translate.snapshot.ModelName
import org.tatrman.translate.v1.DetectSchemaRequest
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translate.v1.ParseResponse
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translate.v1.UnparseRequest
import org.tatrman.translate.v1.UnparseResponse

/** SQL is written from the model that its plan was checked with, and the parses of one question from one model. */
class CheckedModelServiceSpec :
    StringSpec({
        fun db(table: String): QualifiedName =
            QualifiedName
                .newBuilder()
                .setSchemaCode(SchemaCode.DB)
                .setNamespace("dbo")
                .setName(table)
                .build()

        fun table(
            name: String,
            dbSchema: String,
            pack: String = "",
        ): ObjectEntry =
            ObjectEntry
                .newBuilder()
                .setObjectDescriptor(
                    ObjectDescriptor
                        .newBuilder()
                        .setQualifiedName(db(name).toBuilder().setPackage(pack))
                        .setLocalName(name),
                ).setTable(
                    DbTableDetail
                        .newBuilder()
                        .setDbSchema(dbSchema)
                        .addColumns(DbColumnSummary.newBuilder().setName("id").setDataType("int")),
                ).build()

        val unread: ObjectEntry =
            ObjectEntry
                .newBuilder()
                .setObjectDescriptor(
                    ObjectDescriptor.newBuilder().setQualifiedName(
                        QualifiedName
                            .newBuilder()
                            .setSchemaCode(SchemaCode.ER)
                            .setNamespace("query")
                            .setName("unread"),
                    ),
                ).setQuery(QueryDetail.newBuilder().setParseStatus(ParseStatus.PARSE_STATUS_PENDING))
                .build()

        /** Metadata, and how often it was asked. */
        class Metadata(
            vararg first: ObjectEntry,
        ) {
            private var version = 1
            private var loaded = 1
            var asked = 0
            var away = false
            var entries = first.toList()
                set(value) {
                    field = value
                    version++
                    loaded++
                }

            /** The same version, read with other settings. */
            fun readAgain(vararg entries: ObjectEntry) {
                val same = version
                this.entries = entries.toList()
                version = same
            }

            val snapshot: ModelSnapshot
                get() =
                    ModelSnapshot
                        .newBuilder()
                        .setModel(ModelDescriptor.newBuilder().setVersion("v$version").setVersionSwappedAt("$loaded"))
                        .addAllObjects(entries)
                        .build()

            /** As validate names the model that it checks a plan with now. */
            val checked: String get() = ModelName.checked(snapshot)

            fun answer(request: GetSnapshotRequest): GetSnapshotResponse {
                asked++
                if (away) throw Status.UNAVAILABLE.withDescription("connection refused").asRuntimeException()
                val etag = "e$loaded"
                val answer = GetSnapshotResponse.newBuilder().setEtag(etag)
                return if (request.ifNoneMatch == etag) {
                    answer.setNotModified(true).build()
                } else {
                    answer.setSnapshot(snapshot).build()
                }
            }
        }

        fun translate(metadata: () -> Metadata) =
            TranslatorServiceImpl(MetadataServiceModelHandleProvider(getSnapshot = { metadata().answer(it) }))

        fun scan(table: String): PlanNode =
            PlanNode
                .newBuilder()
                .setTableScan(
                    TableScanNode
                        .newBuilder()
                        .setTable(db(table))
                        .addOutputColumns(ColumnRef.newBuilder().setName("id").setType("int")),
                ).build()

        fun row(table: String): PlanNode =
            PlanNode
                .newBuilder()
                .setRowWrites(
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
                ).build()

        suspend fun TranslatorServiceImpl.write(
            plan: PlanNode,
            checked: String = "",
            model: String = "",
            context: PipelineContext = PipelineContext.getDefaultInstance(),
        ): UnparseResponse =
            unparseFromRelNode(
                UnparseRequest
                    .newBuilder()
                    .setPlan(plan)
                    .setTargetLanguage(Language.SQL)
                    .setTargetDialect(SqlDialect.POSTGRESQL)
                    .setCheckedModel(checked)
                    .setModelName(model)
                    .setContext(context)
                    .build(),
            )

        fun UnparseResponse.sql(): String {
            messagesList.shouldBeEmpty()
            return output
        }

        suspend fun refused(
            why: String = "a new model is being taken in",
            call: suspend () -> Any,
        ) {
            val refusal = shouldThrow<StatusRuntimeException> { call() }.status
            refusal.code shouldBe Status.Code.UNAVAILABLE
            refusal.description!! shouldContain why
            refusal.description!! shouldContain "the call may come again"
        }

        suspend fun TranslatorServiceImpl.parse(
            table: String,
            identity: String = "",
        ): ParseResponse =
            parseToRelNode(
                ParseRequest
                    .newBuilder()
                    .setSource("SELECT id FROM $table")
                    .setSourceLanguage(Language.SQL)
                    .setSourceSchema(SchemaCode.DB)
                    .setTargetSchema(SchemaCode.DB)
                    .setModelIdentity(identity)
                    .build(),
            )

        val kinds = mapOf("a read" to ::scan, "a write" to ::row)

        "the plan was checked with the model that translate has: metadata is not asked" {
            for ((kind, plan) in kinds) {
                withClue(kind) {
                    val m = Metadata(table("note", "old"))
                    val t = translate { m }
                    t.write(plan("note")).sql() shouldContain "\"old\".\"note\""
                    val asked = m.asked
                    m.away = true
                    repeat(3) { t.write(plan("note"), m.checked).sql() shouldContain "\"old\".\"note\"" }
                    m.asked shouldBe asked
                }
            }
        }

        "translate has a later model than the plan was checked with: refused, and no SQL" {
            for ((kind, plan) in kinds) {
                withClue(kind) {
                    val m = Metadata(table("note", "old"))
                    val t = translate { m }
                    val checked = m.checked
                    m.entries = listOf(table("note", "ruled"))
                    // Another question has brought translate the new one.
                    t.write(plan("note")).sql() shouldContain "\"ruled\".\"note\""
                    refused { t.write(plan("note"), checked) }
                    // The caller comes again, and the plan is checked again.
                    t.write(plan("note"), m.checked).sql() shouldContain "\"ruled\".\"note\""
                }
            }
        }

        "the model changes between the check and the SQL, and translate has seen neither: refused" {
            val m = Metadata(table("note", "old"))
            val t = translate { m }
            val checked = m.checked
            m.entries = listOf(table("note", "ruled"))
            refused { t.write(scan("note"), checked) }
        }

        "translate has an earlier model than the plan was checked with: it takes the new one and goes on" {
            for ((kind, plan) in kinds) {
                withClue(kind) {
                    val m = Metadata(table("note", "old"))
                    val t = translate { m }
                    t.write(plan("note")).sql()
                    m.entries = listOf(table("note", "new"))
                    val asked = m.asked
                    t.write(plan("note"), m.checked).sql() shouldContain "\"new\".\"note\""
                    m.asked shouldBe asked + 1
                    // From here on it has that model.
                    t.write(plan("note"), m.checked).sql() shouldContain "\"new\".\"note\""
                    m.asked shouldBe asked + 1
                }
            }
        }

        "the plan was checked with a model that is not finished: a table that it moves is refused, another goes on" {
            for ((kind, plan) in kinds) {
                withClue(kind) {
                    val m = Metadata(table("note", "old"), table("task", "old"))
                    val t = translate { m }
                    t.write(plan("note")).sql()
                    m.entries = listOf(table("note", "new"), table("task", "old"), unread)
                    refused("'db.dbo.note'") { t.write(plan("note"), m.checked) }
                    t.write(plan("task"), m.checked).sql() shouldContain "\"old\".\"task\""
                }
            }
        }

        "the plan was checked with the held model, and an unfinished one is known: it decides here too" {
            for ((kind, plan) in kinds) {
                withClue(kind) {
                    val m = Metadata(table("note", "old"), table("task", "old"))
                    val t = translate { m }
                    val checked = m.checked
                    t.write(plan("note")).sql()
                    m.entries = listOf(table("note", "new"), table("task", "old"), unread)
                    t.write(plan("task")).sql()
                    val asked = m.asked
                    refused("'db.dbo.note'") { t.write(plan("note"), checked) }
                    t.write(plan("task"), checked).sql() shouldContain "\"old\".\"task\""
                    m.asked shouldBe asked
                }
            }
        }

        "the same version, read with another setting, is another model" {
            val m = Metadata(table("note", "old"))
            val t = translate { m }
            val checked = m.checked
            t.write(scan("note"), checked).sql()
            m.readAgain(table("note", "ruled"))
            m.checked.substringBeforeLast(';') shouldBe checked.substringBeforeLast(';')
            m.checked shouldNotBe checked
            t.write(scan("note"), m.checked).sql() shouldContain "\"ruled\".\"note\""
            refused { t.write(scan("note"), checked) }
        }

        "two metadata at once, as while it is updated: nothing is written from the older one, and then it goes on" {
            val old = Metadata(table("note", "ruled"))
            val new = Metadata(table("note", "ruled")).apply { entries = listOf(table("note", "free")) }
            var connected = old
            val t = translate { connected }
            t.write(scan("note")).sql()
            // Validate has asked the new one, and translate is still connected to the old one.
            refused { t.write(scan("note"), new.checked) }
            connected = new
            t.write(scan("note"), new.checked).sql() shouldContain "\"free\".\"note\""
        }

        "metadata is away: the held model goes on under its name, and no other call does" {
            val m = Metadata(table("note", "old"))
            val t = translate { m }
            val held = m.checked
            t.write(scan("note")).sql()
            m.entries = listOf(table("note", "new"))
            val next = m.checked
            m.away = true
            t.write(scan("note"), held).sql() shouldContain "\"old\".\"note\""
            refused("metadata service unavailable") { t.write(scan("note"), next) }
            refused("metadata service unavailable") { t.write(scan("note")) }
        }

        "without a name, or with one of another form, each call asks and gets the current model" {
            for (checked in listOf("", "2;v1;0011223344556677", "nothing")) {
                withClue("'$checked'") {
                    val m = Metadata(table("note", "old"))
                    val t = translate { m }
                    t.write(scan("note"), checked).sql() shouldContain "\"old\".\"note\""
                    m.entries = listOf(table("note", "new"))
                    t.write(scan("note"), checked).sql() shouldContain "\"new\".\"note\""
                    m.asked shouldBe 2
                }
            }
        }

        "each other form is logged once, with both forms; a missing name and the own form are not" {
            val logger = LoggerFactory.getLogger(MetadataServiceModelHandleProvider::class.java) as Logger
            val lines = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(lines)
            try {
                val m = Metadata(table("note", "old"))
                val t = translate { m }
                val names = listOf("", m.checked, "2;v1;00", "2;v2;11", "", "3;v2;11", "2;v1;00", "3;v1;00")
                for (name in names) t.write(scan("note"), name).sql()
                // Whatever a caller sends as a form, the log does not grow with it.
                repeat(1_000) { t.write(scan("note"), "x$it;v1;00").sql() }
                t.write(scan("note"), "y".repeat(100_000)).sql()
            } finally {
                logger.detachAppender(lines)
            }
            val warnings = lines.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
            warnings.count { "'2'" in it } shouldBe 1
            warnings.count { "'3'" in it } shouldBe 1
            for (line in warnings) line shouldContain "'${ModelName.CHECKED_FORM}'"
            (warnings.size <= 10) shouldBe true
            (warnings.maxOf { it.length } < 500) shouldBe true
        }

        "the version that a caller writes into its context names no model" {
            val m = Metadata(table("note", "old"))
            val t = translate { m }
            t.write(scan("note")).sql()
            val checked = m.checked
            m.entries = listOf(table("note", "new"))
            for (version in listOf(checked, "v1", "")) {
                val context = PipelineContext.newBuilder().setModelVersion(version).build()
                t.write(scan("note"), context = context).sql() shouldContain "\"new\".\"note\""
            }
        }

        // The other rows of a write carry translate's own name of the first answer.
        "a write that meets two translates: the second one refuses the name that it does not have" {
            val m = Metadata(table("note", "old"))
            val first = translate { m }
            val model = first.write(row("note"), m.checked).modelName
            m.entries = listOf(table("note", "new"))
            val second = translate { m }
            refused { second.write(row("note"), model = model) }
            refused { second.write(row("note"), model = "2;$model") }
            // The first one still has it.
            first.write(row("note"), model = model).sql() shouldContain "\"old\".\"note\""
        }

        "both names are given: both have to hold" {
            val m = Metadata(table("note", "old"))
            val t = translate { m }
            val checked = m.checked
            val model = t.write(scan("note"), checked).modelName
            t.write(scan("note"), checked, model).sql()
            m.entries = listOf(table("note", "new"))
            val next = m.checked
            t.write(scan("note"), next).sql()
            refused { t.write(scan("note"), next, model) }
            refused { t.write(scan("note"), checked, t.write(scan("note")).modelName) }
        }

        // The table is declared three times, and in the unfinished model the one without a package is bound elsewhere.
        // To a read the two models look alike: the last declaration leads it.
        "an unfinished model moves only what is written to a table: the write is refused, and a read goes on" {
            fun note(vararg schemas: String) =
                schemas.zip(listOf("", "a", "b")).map { (dbSchema, pack) -> table("note", dbSchema, pack) }
            val m = Metadata(*note("s1", "s2", "s1").toTypedArray())
            val t = translate { m }
            t.write(row("note")).sql() shouldContain "\"s1\".\"note\""
            m.entries = note("s2", "s2", "s1") + unread
            refused("'db.dbo.note'") { t.write(row("note")) }
            refused("'db.dbo.note'") { t.write(row("note"), m.checked) }
            t.write(scan("note")).sql() shouldContain "\"s1\".\"note\""
            m.entries = note("s2", "s2", "s1")
            t.write(row("note"), m.checked).sql() shouldContain "\"s2\".\"note\""
        }

        "a parse with the mark of an earlier answer: metadata is not asked while that model is held" {
            val m = Metadata(table("note", "old"))
            val t = translate { m }
            val mark = t.parse("note").modelIdentity
            mark shouldNotBe ""
            val asked = m.asked
            m.away = true
            t.parse("note", mark).let {
                it.messagesList.shouldBeEmpty()
                it.modelIdentity shouldBe mark
            }
            m.asked shouldBe asked
        }

        "a parse with a mark that is not the held one's asks, and answers from the current model by its own mark" {
            val m = Metadata(table("note", "old"))
            val t = translate { m }
            val mark = t.parse("note").modelIdentity
            m.entries = listOf(table("note", "old"), table("task", "old"))
            t.parse("task").modelIdentity shouldNotBe mark
            for (other in listOf(mark, "e77", "fixture")) {
                val asked = m.asked
                t.parse("task", other).let {
                    it.messagesList.shouldBeEmpty()
                    it.modelIdentity shouldBe t.parse("task").modelIdentity
                }
                m.asked shouldBe asked + 2
            }
        }

        "before the first model no mark is the held one's" {
            val m = Metadata(table("note", "old")).apply { away = true }
            val t = translate { m }
            for (mark in listOf("", "fixture", "e1")) {
                refused("metadata service unavailable") { t.parse("note", mark) }
            }
            refused("metadata service unavailable") { t.write(scan("note"), m.checked) }
        }

        "a parse with a mark is refused like any other when an unfinished model moves its table" {
            val m = Metadata(table("note", "old"), table("task", "old"))
            val t = translate { m }
            val mark = t.parse("note").modelIdentity
            m.entries = listOf(table("note", "new"), table("task", "old"), unread)
            t.parse("task").modelIdentity shouldBe mark
            val asked = m.asked
            refused("'db.dbo.note'") { t.parse("note", mark) }
            t.parse("task", mark).messagesList.shouldBeEmpty()
            m.asked shouldBe asked
        }

        "the first call of a question always asks" {
            val m = Metadata(table("note", "old"))
            val t = translate { m }
            val detect =
                DetectSchemaRequest
                    .newBuilder()
                    .setSource("SELECT id FROM note")
                    .setSourceLanguage(Language.SQL)
                    .build()
            repeat(3) { t.detectSourceSchema(detect) }
            m.asked shouldBe 3
        }
    })
