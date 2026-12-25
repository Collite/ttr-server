// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import com.google.protobuf.ByteString
import com.typesafe.config.ConfigFactory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import kotlin.io.path.readText
import kotlin.io.path.writeText
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.*
import org.tatrman.automation.config.AutomationConfig
import org.tatrman.automation.identity.*
import org.tatrman.automation.ledger.*
import org.tatrman.automation.staging.LocalStagingStore
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ValuesNode
import org.tatrman.query.v1.CompileResponse
import org.tatrman.query.v1.ErReadScope
import org.tatrman.query.v1.RunRequest
import org.tatrman.worker.v1.ResultBatch
import org.tatrman.ttr.metadata.model.AutomationColumn
import org.tatrman.ttr.metadata.model.ErSchema
import org.tatrman.ttr.metadata.model.WorldSchema
import org.tatrman.ttr.parser.model.AutoValue
import org.tatrman.ttr.parser.model.AutoEntry
import org.tatrman.ttr.parser.model.Reference
import org.tatrman.ttr.parser.model.SourceLocation
import org.tatrman.ttr.parser.model.PropertyValue
import java.sql.DriverManager
import java.time.OffsetDateTime
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.tatrman.ttr.metadata.model.RunAsRef as ModelRunAs

/** The real ledger and executor, driven by [RecipeRuns]; only Query is a canned governed dependency. */
class RunRuntimeComponentSpec :
    StringSpec({
        LedgerTestDb.ready()
        beforeEach {
            LedgerTestDb.reset()
        }

        "dry H-1 journals exactly plan() in one preview batch stable across repeated close" {
            val root = ApprovalFixture.copyTo(tempdir().toPath().resolve("ddl-catalog"))
            val loaded =
                BundleLoader(AuthorMap(emptyMap())).load(
                    Checkout(root, "master", "0123456789abcdef", "po", "po@example.org"),
                    BundleKind.SERVED,
                )
            org.tatrman.automation.writer
                .Ddl(LedgerTestDb.db.getDataSource(), { listOf("dry_fixture") })
                .refresh(loaded.copy(recipes = loaded.recipes.filterKeys { it == "release_order" }))
            val f = DurableRuntimeFixture()
            val runtime = f.start()
            try {
                val opened = runtime.sessions.open("release_order", f.request, f.caller)
                val id = UUID.fromString(opened.response.runId)
                runtime.sessions.evaluate(id, f.caller)
                val planner =
                    org.tatrman.automation.apply
                        .ApplyPlanner(f.clock)
                val expected =
                    runtime.sessions.read(id, f.caller, { Unit }) { runner, _ ->
                        planner.plan(planner.preview(runner))
                    }
                val batch = runtime.status.batch(id, f.caller)
                batch.rows shouldBe expected.rows
                batch.mode shouldBe "preview"
                transaction { Batches.selectAll().where { Batches.run eq id }.count() } shouldBe 1L
                runtime.closer.close(id, f.caller)
                runtime.closer.close(id, f.caller)
                runtime.status.batch(id, f.caller) shouldBe batch
                LedgerTestDb.db.getDataSource().connection.use { connection ->
                    connection.createStatement().use { sql ->
                        for (table in listOf(
                            "release_order_verdict",
                            "release_order_verdict_detail",
                            "release_order_verdict_current",
                            "obligation",
                            "state_history",
                        )) {
                            sql.executeQuery("SELECT count(*) FROM dry_fixture.$table").use { rows ->
                                rows.next() shouldBe true
                                rows.getLong(1) shouldBe 0L
                            }
                        }
                    }
                }
            } finally {
                runtime.shutdown()
                f.close()
                LedgerTestDb.db.getDataSource().connection.use { connection ->
                    connection.autoCommit = true
                    connection.createStatement().use { it.execute("DROP SCHEMA IF EXISTS dry_fixture CASCADE") }
                }
            }
        }

        "an evaluated candidate with no selected route journals only its current delete" {
            val f =
                DurableRuntimeFixture(queryTable = { request ->
                    Table(
                        listOf(ManifestColumn("order_number", "text"), ManifestColumn("verdict_reason", "text")),
                        if ("candidates" in request.source) listOf(listOf("4711", "candidate")) else emptyList(),
                    )
                })
            val runtime = f.start()
            try {
                val id =
                    UUID.fromString(
                        runtime.sessions
                            .open("release_order", f.request, f.caller)
                            .response.runId,
                    )
                requireNotNull(runtime.sessions.evaluate(id, f.caller)).verdict.none shouldBe 1L
                val batch = runtime.status.batch(id, f.caller)
                batch.rows.size shouldBe 1
                batch.rows.single().entity shouldBe "er.entity.release_order_verdict_current"
                batch.rows.single().op shouldBe "delete"
                batch.rows.single().key shouldBe buildJsonObject { put("order_number", "4711") }
            } finally {
                runtime.shutdown()
                f.close()
            }
        }

        fun calendarFixture(
            difference: Boolean = false,
            warnings: Set<String> = emptySet(),
            readsScope: List<String> = listOf("er.entity.date_dim"),
            transform: (Bundle) -> Bundle = { it },
        ): DurableRuntimeFixture {
            val root =
                CalendarFixture.copyTo(
                    tempdir(prefix = "calendar-runtime-").toPath().resolve("arbitrary-branch"),
                    difference = difference,
                )
            val loaded =
                BundleLoader(
                    AuthorMap(emptyMap()),
                ).load(Checkout(root, "master", "0123456789abcdef", "po", "po@example.org"), BundleKind.SERVED)
            return DurableRuntimeFixture(
                lookupReads = readsScope,
                queryWarnings = { if ("FROM er.entity.date_dim cal" in it.source) warnings else emptySet() },
                transformBundle = {
                    transform(
                        loaded.copy(
                            deployments =
                                loaded.deployments +
                                    (
                                        "release_native_event" to
                                            loaded.deployments
                                                .getValue(
                                                    "release_native_event",
                                                ).copy(runAs = ModelRunAs.Caller)
                                    ),
                        ),
                    )
                },
                queryTable = { request ->
                    request.world shouldBe "us-erp"
                    request.context.modelVersion shouldBe loaded.modelFp
                    request.context.userId shouldBe "maya"
                    when {
                        "FROM er.entity.date_dim cal" in request.source -> {
                            request.allowedErReads.objectsList.contains("er.entity.date_dim") shouldBe true
                            request.context.parametersCount shouldBe 0
                            Table(
                                listOf(ManifestColumn("cal_date", "date"), ManifestColumn("working_day", "bool")),
                                (23..28).map { day ->
                                    listOf(
                                        java.time.LocalDate.of(2040, 10, day),
                                        day !in setOf(24, 25, 27),
                                    )
                                },
                            )
                        }
                        "verdict_reason" in request.source ->
                            Table(
                                listOf(
                                    ManifestColumn("order_number", "text"),
                                    ManifestColumn("placed", "date"),
                                    ManifestColumn("route", "text"),
                                    ManifestColumn("verdict_reason", "text"),
                                ),
                                listOf(
                                    listOf("4711", java.time.LocalDate.of(2040, 10, 23), "release", "calendar fixture"),
                                ),
                            )
                        else ->
                            Table(
                                listOf(ManifestColumn("order_number", "text"), ManifestColumn("placed", "date")),
                                listOf(listOf("4711", java.time.LocalDate.of(2040, 10, 23))),
                            )
                    }
                },
            )
        }

        for (difference in listOf(false, true)) {
            val label = if (difference) "bound-date-difference" else "calendar"
            "published $label preview with an engine action (⚑AU-D3-1)" {
                val f = calendarFixture(difference = difference)
                val runtime = f.start()
                try {
                    val opened =
                        runtime.sessions.open(
                            "release_order",
                            f.request.copy(asOf = "2040-10-28T12:00:00Z"),
                            f.caller,
                        )
                    opened.httpStatus shouldBe 201
                    val id = UUID.fromString(opened.response.runId)
                    val result = runtime.sessions.evaluate(id, f.caller)
                    val actions = runtime.status.read(id, f.caller).actions
                    actions.single().arguments["template"] shouldBe JsonPrimitive(if (difference) "5" else "2")
                    f.reads.get() shouldBe 3
                    transaction { RunOutputs.selectAll().count() } shouldBe 3L
                    runtime.sessions.evaluate(id, f.caller) shouldBe result
                    f.reads.get() shouldBe 3
                    val protocol = runtime.protocol.read(id, f.caller)
                    val openedEvidence =
                        protocol.sections.values
                            .flatten()
                            .map { it.payload }
                            .filterIsInstance<JsonObject>()
                            .single { it["event"] == JsonPrimitive("opened") }
                    openedEvidence["calendar"]!!.jsonObject["entity"] shouldBe JsonPrimitive("er.entity.date_dim")
                    openedEvidence["calendar"]!!.jsonObject["storage"] shouldBe JsonPrimitive("erp_db")
                    val read =
                        protocol.sections.values
                            .flatten()
                            .map { it.payload }
                            .filterIsInstance<JsonObject>()
                            .single { it["statement"] == JsonPrimitive("runtime:calendar-snapshot/v1") }
                    read["storage"] shouldBe JsonPrimitive("erp_db")
                    read["rows"] shouldBe JsonPrimitive(6)
                    runtime.closer.close(id, f.caller)
                    val sealed = runtime.protocol.read(id, f.caller)
                    runtime.shutdown()
                    val restarted = f.start()
                    try {
                        restarted.status.read(id, f.caller).actions shouldBe actions
                        restarted.protocol.read(id, f.caller) shouldBe sealed
                        f.reads.get() shouldBe 3
                    } finally {
                        restarted.shutdown()
                    }
                } finally {
                    runtime.shutdown()
                    f.close()
                }
            }
        }

        "calendar scope and placement refuse before claim and preserve idempotency" {
            for (missingScope in listOf(true, false)) {
                val f =
                    calendarFixture(transform = { bundle ->
                        if (missingScope) {
                            val loaded = bundle.recipes.getValue("release_order")
                            val metadata =
                                loaded.recipe.copy(
                                    objectsRead = loaded.recipe.objectsRead - "er.entity.date_dim",
                                )
                            bundle.copy(
                                recipes =
                                    bundle.recipes +
                                        (
                                            "release_order" to
                                                loaded.copy(
                                                    recipe = metadata,
                                                    manifest = loaded.manifest.copy(recipe = metadata),
                                                )
                                        ),
                            )
                        } else {
                            val schema = bundle.model.schemas.getValue("world") as WorldSchema
                            val world = schema.worlds.values.single { it.qname.name == "demo" }
                            val changed = world.copy(storages = world.storages.filterNot { it.qname.name == "erp_db" })
                            bundle.copy(
                                model =
                                    bundle.model.copy(
                                        schemas =
                                            bundle.model.schemas +
                                                (
                                                    "world" to
                                                        schema.copy(worlds = schema.worlds + (world.qname to changed))
                                                ),
                                    ),
                            )
                        }
                    })
                val runtime = f.start()
                try {
                    repeat(2) {
                        shouldThrow<AutomationException> {
                            runtime.sessions.open(
                                "release_order",
                                f.request.copy(idempotencyKey = "missing-calendar"),
                                f.caller,
                            )
                        }.code shouldBe if (missingScope) ErrorCode.OUT_OF_SCOPE_READ else ErrorCode.PREVIEW_UNSUPPORTED
                    }
                    transaction { Runs.selectAll().count() } shouldBe 0L
                    f.reads.get() shouldBe 0
                } finally {
                    runtime.shutdown()
                    f.close()
                }
            }
        }

        "calendar read refusals with an engine action (⚑AU-D3-1)" {
            for ((warning, scope, expected) in listOf(
                Triple(setOf("security_predicate_applied"), listOf("er.entity.date_dim"), ErrorCode.RESTRICTED_VIEW),
                Triple(setOf("top_n_applied"), listOf("er.entity.date_dim"), ErrorCode.CANDIDATES_TRUNCATED),
                Triple(emptySet<String>(), listOf("er.entity.customer"), ErrorCode.OUT_OF_SCOPE_READ),
            )) {
                val f =
                    calendarFixture(warnings = warning, readsScope = scope, transform = { bundle ->
                        val deployment = bundle.deployments.getValue("release_native_event")
                        bundle.copy(
                            deployments =
                                bundle.deployments +
                                    ("release_native_event" to deployment.copy(allowRestrictedView = true)),
                        )
                    })
                val runtime = f.start()
                try {
                    val opened = runtime.sessions.open("release_order", f.request, f.caller)
                    val id = UUID.fromString(opened.response.runId)
                    shouldThrow<AutomationException> { runtime.sessions.evaluate(id, f.caller) }.code shouldBe expected
                    transaction { Batches.selectAll().count() } shouldBe 0L
                    runtime.status.read(id, f.caller).actions shouldBe emptyList()
                } finally {
                    runtime.shutdown()
                    f.close()
                }
            }
        }

        for (unqualified in listOf(false, true)) {
            "governed ${if (unqualified) "unqualified" else "qualified"} effects evaluate and stale metadata refuses" {
                val root =
                    ApprovalFixture.copyTo(
                        tempdir(prefix = "automation-bundles-").toPath().resolve("branch"),
                        unqualified,
                    )
                val source =
                    BundleLoader(AuthorMap(emptyMap())).load(
                        Checkout(root, "master", "0123456789abcdef", "po", "po@example.org"),
                        BundleKind.SERVED,
                    )

                fun selected(bundle: Bundle) =
                    bundle.copy(
                        deployments =
                            bundle.deployments + (
                                "release_native_event" to
                                    bundle.deployments
                                        .getValue(
                                            "release_native_event",
                                        ).copy(runAs = ModelRunAs.Caller)
                            ),
                    )
                val f =
                    DurableRuntimeFixture(transformBundle = { selected(source) }, queryTable = { request ->
                        if ("approved writer fixture" in request.source) {
                            Table(
                                listOf(
                                    ManifestColumn("order_number", "text"),
                                    ManifestColumn("route", "text"),
                                    ManifestColumn("verdict_reason", "text"),
                                ),
                                listOf(listOf("4711", "release", "approved writer fixture")),
                            )
                        } else {
                            Table(listOf(ManifestColumn("order_number", "text")), listOf(listOf("4711")))
                        }
                    })
                val runtime = f.start()
                try {
                    val opened = runtime.sessions.open("release_order", f.request, f.caller)
                    opened.httpStatus shouldBe 201
                    transaction { Runs.selectAll().count() } shouldBe 1L
                    val id = UUID.fromString(opened.response.runId)
                    runtime.sessions.evaluate(id, f.caller)
                    val batch = runtime.status.batch(id, f.caller)
                    val effect = batch.rows.single { it.entity == "er.entity.order" && it.op == "insert" }
                    val transition = batch.rows.single { it.entity == "er.entity.order" && it.op == "transition" }
                    transition.key shouldBe buildJsonObject { put("order_number", "4711") }
                    transition.to shouldBe JsonPrimitive("held")
                    val update = batch.rows.single { it.entity == "er.entity.order" && it.op == "update" }
                    update.key shouldBe transition.key
                    update.set shouldBe buildJsonObject { put("held_for", "Sales") }
                    effect.row!!.getValue("state") shouldBe JsonPrimitive("released")
                    effect.row!!.keys shouldBe setOf("order_number", "state", "customer", "value", "held_for")
                    runtime.status
                        .read(id, f.caller)
                        .actions
                        .single { it.action == "release" }
                        .would shouldBe
                        "would release order 4711 as released"
                    transaction { Batches.selectAll().count() } shouldBe 1L
                    f.reads.get() shouldBe 2
                } finally {
                    runtime.shutdown()
                    f.close()
                }
                val actions = root.resolve("automation/automation.ttrm")
                actions.writeText(actions.readText().replace("'released'", "'held'"))
                val changed =
                    BundleLoader(AuthorMap(emptyMap())).load(
                        Checkout(root, "master", "fedcba9876543210", "po", "po@example.org"),
                        BundleKind.SERVED,
                    )
                changed.recipes
                    .getValue("release_order")
                    .recipe.fingerprints shouldBe
                    source.recipes
                        .getValue("release_order")
                        .recipe.fingerprints
                val stale = DurableRuntimeFixture(transformBundle = { selected(changed) })
                val refused = stale.start()
                try {
                    shouldThrow<AutomationException> {
                        refused.sessions.open("release_order", stale.request, stale.caller)
                    }.code shouldBe ErrorCode.RECIPE_STALE
                    transaction { Runs.selectAll().count() } shouldBe 1L
                    transaction { RunOutputs.selectAll().count() } shouldBe 2L
                    transaction { Batches.selectAll().count() } shouldBe 1L
                    stale.reads.get() shouldBe 0
                } finally {
                    refused.shutdown()
                    stale.close()
                }
            }
        }

        fun obligationFixture(
            conflict: Boolean = false,
            workingDue: Boolean = false,
        ): DurableRuntimeFixture {
            val root =
                ApprovalFixture.copyTo(
                    tempdir(prefix = "automation-bundles-").toPath().resolve("branch"),
                    obligations = true,
                    obligationConflict = conflict,
                )
            if (workingDue) CalendarFixture.add(root)
            val loaded =
                BundleLoader(AuthorMap(emptyMap())).load(
                    Checkout(root, "master", "0123456789abcdef", "po", "po@example.org"),
                    BundleKind.SERVED,
                )
            val source =
                if (workingDue) {
                    val original = loaded.recipes.getValue("release_order")
                    val recipe =
                        original.recipe.copy(
                            objectsRead = original.recipe.objectsRead + "er.entity.date_dim",
                            wiring =
                                original.recipe.wiring.map { wiring ->
                                    if (wiring.action ==
                                        "expect"
                                    ) {
                                        wiring.copy(columns = wiring.columns + ("due" to "working_days(5)"))
                                    } else {
                                        wiring
                                    }
                                },
                        )
                    loaded.copy(
                        recipes =
                            loaded.recipes +
                                (
                                    "release_order" to
                                        original.copy(
                                            recipe = recipe,
                                            manifest = original.manifest.copy(recipe = recipe),
                                        )
                                ),
                    )
                } else {
                    loaded
                }
            return DurableRuntimeFixture(
                calendarReads = listOf("er.entity.date_dim"),
                transformBundle = {
                    source.copy(
                        deployments =
                            source.deployments + (
                                "release_native_event" to
                                    source.deployments.getValue("release_native_event").copy(runAs = ModelRunAs.Caller)
                            ),
                    )
                },
                queryTable = { request ->
                    if (workingDue && "FROM er.entity.date_dim cal" in request.source) {
                        Table(
                            listOf(ManifestColumn("cal_date", "date"), ManifestColumn("working_day", "bool")),
                            (16..30).map { day ->
                                val date = java.time.LocalDate.of(2026, 11, day)
                                listOf(date, date.dayOfWeek.value <= 5 && day != 17)
                            },
                        )
                    } else if ("approved writer fixture" in request.source) {
                        Table(
                            listOf(
                                ManifestColumn("order_number", "text"),
                                ManifestColumn("route", "text"),
                                ManifestColumn("verdict_reason", "text"),
                            ),
                            listOf(listOf("4711", "release", "approved writer fixture")),
                        )
                    } else {
                        Table(listOf(ManifestColumn("order_number", "text")), listOf(listOf("4711")))
                    }
                },
            )
        }

        fun fulfilmentFixture(
            ambiguous: Boolean = false,
            missing: Boolean = false,
            oldApproval: Boolean = false,
            lookupReads: List<String> = listOf("er.entity.obligation"),
            lookupWarnings: Set<String> = emptySet(),
            transform: (Bundle) -> Bundle = { it },
        ): DurableRuntimeFixture {
            val root =
                ApprovalFixture.copyTo(
                    tempdir(prefix = "automation-bundles-").toPath().resolve("no-package-in-path"),
                    fulfilment = true,
                )
            val source =
                transform(
                    BundleLoader(
                        AuthorMap(emptyMap()),
                    ).load(Checkout(root, "master", "0123456789abcdef", "po", "po@example.org"), BundleKind.SERVED),
                )
            val approvals =
                Json
                    .parseToJsonElement(
                        Path.of("src/test/resources/approval-evidence/fulfilment/approvals.json").readText(),
                    ).jsonObject
            val approvedText = approvals.getValue(if (oldApproval) "supersededText" else "text").jsonPrimitive.content
            return DurableRuntimeFixture(
                lookupReads = lookupReads,
                approvalReader =
                    ApprovalReader { kind, obj, fp ->
                        when (kind) {
                            "recipe" -> obj == "release_order" && fp == approvedText
                            "values" ->
                                obj == "release_order" &&
                                    fp == approvals.getValue("values").jsonPrimitive.content
                            "program" -> fp == source.programFps[obj]
                            "deployment" -> fp == source.deploymentFps[obj]
                            else -> false
                        }
                    },
                queryWarnings = { request ->
                    if ("_au_obligation_entity_" in request.source) lookupWarnings else emptySet()
                },
                transformBundle = {
                    source.copy(
                        deployments =
                            source.deployments +
                                (
                                    "release_native_event" to
                                        source.deployments
                                            .getValue(
                                                "release_native_event",
                                            ).copy(runAs = ModelRunAs.Caller)
                                ),
                    )
                },
                queryTable = { request ->
                    when {
                        "_au_obligation_entity_" in request.source -> {
                            request.world shouldBe "us-automation"
                            request.allowedErReads.objectsList.contains("er.entity.obligation") shouldBe true
                            request.context.userId shouldBe "maya"
                            request.context.modelVersion shouldBe source.modelFp
                            request.context.parametersList
                                .map { it.value.stringValue }
                                .toSet() shouldBe
                                setOf("er.entity.return_request_line", "inbound", "{\"line_id\":9007199254740993}")
                            Table(
                                listOf("id", "entity", "key", "kind", "state").map { ManifestColumn(it, "text") },
                                (
                                    if (missing) {
                                        emptyList()
                                    } else if (ambiguous) {
                                        listOf("ob-1", "ob-2")
                                    } else {
                                        listOf("ob-1")
                                    }
                                ).map { id ->
                                    listOf(
                                        id,
                                        "er.entity.return_request_line",
                                        "{\"line_id\":9007199254740993}",
                                        "inbound",
                                        "overdue",
                                    )
                                },
                            )
                        }
                        else ->
                            DriverManager.getConnection("jdbc:duckdb:").use { db ->
                                db.createStatement().use {
                                    it.execute("CREATE TABLE \"order\" (order_number VARCHAR)")
                                    // A second order makes the keyed Open exercise the actual candidate predicate.
                                    it.execute("INSERT INTO \"order\" VALUES ('4711'), ('9999')")
                                }
                                request.source.contains("obligation", ignoreCase = true) shouldBe false
                                val bindings =
                                    request.context.parametersList.associate {
                                        it.name to BoundValue("text", it.value.stringValue)
                                    }
                                // Query's wire placeholders are {name}; the fixture JDBC adapter uses :name.
                                val sql =
                                    bindings.keys.fold(request.source) { text, name ->
                                        text.replace("{$name}", ":$name")
                                    }
                                JdbcTables.query(db, sql, bindings).also { result ->
                                    // Only candidates are wrapped at the door; other keyed outputs are
                                    // filtered by PartRunner before staging (the batch asserts this below).
                                    result.rows.map { it.first() }.toSet() shouldBe
                                        if ("_au_candidates" in
                                            request.source
                                        ) {
                                            setOf("4711")
                                        } else {
                                            setOf("4711", "9999")
                                        }
                                }
                            }
                    }
                },
            )
        }

        "invalid hosts or missing loader packages refuse governed fulfilment before a run is claimed" {
            for (missingPackages in listOf(false, true)) {
                val f =
                    fulfilmentFixture(transform = { bundle ->
                        if (missingPackages) {
                            bundle.copy(packages = emptyMap())
                        } else {
                            val schema = bundle.model.schemas.getValue("world") as WorldSchema
                            val worlds =
                                schema.worlds.mapValues { (_, world) ->
                                    world.copy(
                                        storages =
                                            world.storages.map {
                                                if (it.qname.name == "erp_db") it.copy(hosts = listOf("hart")) else it
                                            },
                                    )
                                }
                            bundle.copy(
                                model =
                                    bundle.model.copy(
                                        schemas =
                                            bundle.model.schemas +
                                                ("world" to schema.copy(worlds = worlds)),
                                    ),
                            )
                        }
                    })
                val runtime = f.start()
                try {
                    // Missing packages already invalidate approval coverage; invalid hosts reach placement.
                    repeat(2) {
                        shouldThrow<AutomationException> {
                            runtime.sessions.open(
                                "release_order",
                                f.request.copy(idempotencyKey = "invalid-scope"),
                                f.caller,
                            )
                        }.code shouldBe if (missingPackages) ErrorCode.RECIPE_STALE else ErrorCode.PREVIEW_UNSUPPORTED
                    }
                    transaction { Runs.selectAll().count() } shouldBe 0L
                    transaction { RunOutputs.selectAll().count() } shouldBe 0L
                    transaction { Batches.selectAll().count() } shouldBe 0L
                    f.reads.get() shouldBe 0
                } finally {
                    runtime.shutdown()
                    f.close()
                }
            }
        }

        "missing obligation read scope refuses repeated Open before claiming or reading" {
            val f =
                fulfilmentFixture(transform = { bundle ->
                    bundle.copy(
                        recipes =
                            bundle.recipes.mapValues { (_, loaded) ->
                                val recipe =
                                    loaded.recipe.copy(
                                        objectsRead =
                                            loaded.recipe.objectsRead - "er.entity.obligation",
                                    )
                                loaded.copy(recipe = recipe, manifest = loaded.manifest.copy(recipe = recipe))
                            },
                    )
                })
            val runtime = f.start()
            try {
                repeat(2) {
                    shouldThrow<AutomationException> {
                        runtime.sessions.open(
                            "release_order",
                            f.request.copy(idempotencyKey = "missing-obligation-scope"),
                            f.caller,
                        )
                    }.code shouldBe ErrorCode.OUT_OF_SCOPE_READ
                }
                transaction { Runs.selectAll().count() } shouldBe 0L
                transaction { RunOutputs.selectAll().count() } shouldBe 0L
                transaction { Batches.selectAll().count() } shouldBe 0L
                f.reads.get() shouldBe 0
            } finally {
                runtime.shutdown()
                f.close()
            }
        }

        "superseded fulfilment approval refuses before claim or ERP work" {
            val f = fulfilmentFixture(oldApproval = true)
            val runtime = f.start()
            try {
                shouldThrow<AutomationException> {
                    runtime.sessions.open("release_order", f.request, f.caller)
                }.code shouldBe ErrorCode.RECIPE_STALE
                transaction { Runs.selectAll().count() } shouldBe 0L
                f.reads.get() shouldBe 0
            } finally {
                runtime.shutdown()
                f.close()
            }
        }

        "join-free candidates still reach the scoped lookup when no obligation exists" {
            val f = fulfilmentFixture(missing = true)
            val runtime = f.start()
            try {
                val opened = runtime.sessions.open("release_order", f.request, f.caller)
                val id = UUID.fromString(opened.response.runId)
                // The ERP key remains selected; missing fulfilment targets still refuse as before.
                shouldThrow<AutomationException> {
                    runtime.sessions.evaluate(id, f.caller)
                }.code shouldBe ErrorCode.PREVIEW_UNSUPPORTED
                f.reads.get() shouldBe 3
                transaction { RunOutputs.selectAll().count() } shouldBe 3L
                transaction { Batches.selectAll().count() } shouldBe 0L
                runtime.status.read(id, f.caller).actions shouldBe emptyList()
            } finally {
                runtime.shutdown()
                f.close()
            }
        }

        "two governed Opens pin the same cached obligation storage" {
            val f = fulfilmentFixture()
            val runtime = f.start()
            try {
                val storage = mutableListOf<JsonElement?>()
                for (key in listOf("cache-first", "cache-second")) {
                    val opened = runtime.sessions.open("release_order", f.request.copy(idempotencyKey = key), f.caller)
                    opened.httpStatus shouldBe 201
                    val id = UUID.fromString(opened.response.runId)
                    runtime.sessions.evaluate(id, f.caller)
                    val lookup =
                        runtime.protocol
                            .read(id, f.caller)
                            .sections.values
                            .flatten()
                            .map { it.payload }
                            .filterIsInstance<JsonObject>()
                            .single { it["statement"] == JsonPrimitive("runtime:obligation-lookup/v2") }
                    storage += lookup["storage"]
                }
                storage shouldBe listOf(JsonPrimitive("automation_db"), JsonPrimitive("automation_db"))
                transaction { Runs.selectAll().count() } shouldBe 2L
                f.reads.get() shouldBe 6
            } finally {
                runtime.shutdown()
                f.close()
            }
        }

        "governed qualified fulfilment journals a scoped snapshot and persists transition through retry close restart" {
            val f = fulfilmentFixture()
            val runtime = f.start()
            try {
                val opened = runtime.sessions.open("release_order", f.request, f.caller)
                opened.httpStatus shouldBe 201
                val id = UUID.fromString(opened.response.runId)
                val result = runtime.sessions.evaluate(id, f.caller)
                val batch = runtime.status.batch(id, f.caller)
                batch.rows
                    .filter { it.entity == "er.entity.order" }
                    .map { it.key }
                    .toSet() shouldBe
                    setOf(buildJsonObject { put("order_number", "4711") })
                val row = batch.rows.single { it.entity == "er.entity.obligation" }
                row.op shouldBe "transition"
                row.key shouldBe buildJsonObject { put("id", "ob-1") }
                row.from shouldBe listOf("overdue")
                row.to shouldBe JsonPrimitive("fulfilled")
                row.history shouldBe true
                val actions = runtime.status.read(id, f.caller).actions
                actions.filter { it.action == "fulfil" }.size shouldBe 2
                actions.filter { it.action == "fulfil" }.forEach { it.batchRows shouldBe listOf(row.seq) }
                f.reads.get() shouldBe 3
                transaction { RunOutputs.selectAll().count() } shouldBe 3L
                runtime.sessions.evaluate(id, f.caller) shouldBe result
                runtime.status.batch(id, f.caller) shouldBe batch
                runtime.closer.close(id, f.caller)
                val protocol = runtime.protocol.read(id, f.caller)
                val lookup =
                    protocol.sections.values
                        .flatten()
                        .map { it.payload }
                        .filterIsInstance<JsonObject>()
                        .single { it["statement"] == JsonPrimitive("runtime:obligation-lookup/v2") }
                lookup["name"] shouldBe JsonPrimitive("_au_obligations")
                lookup["storage"] shouldBe JsonPrimitive("automation_db")
                lookup["rows"] shouldBe JsonPrimitive(1)
                lookup["params"]!!.jsonObject.keys shouldBe
                    setOf("_au_obligation_entity_0", "_au_obligation_kind_0", "_au_obligation_key_0")
                runtime.shutdown()
                val restarted = f.start()
                try {
                    restarted.status.batch(id, f.caller) shouldBe batch
                    restarted.status.read(id, f.caller).actions shouldBe actions
                    restarted.protocol.read(id, f.caller) shouldBe protocol
                    f.reads.get() shouldBe 3
                } finally {
                    restarted.shutdown()
                }
            } finally {
                runtime.shutdown()
                f.close()
            }
        }

        "restricted lookup refuses despite deployment opt in before decision completion" {
            val f =
                fulfilmentFixture(lookupWarnings = setOf("security_predicate_applied"), transform = { bundle ->
                    bundle.copy(
                        deployments =
                            bundle.deployments.mapValues { (_, d) ->
                                d.copy(allowRestrictedView = true)
                            },
                    )
                })
            val runtime = f.start()
            try {
                val opened = runtime.sessions.open("release_order", f.request, f.caller)
                val id = UUID.fromString(opened.response.runId)
                repeat(2) {
                    val error = shouldThrow<AutomationException> { runtime.sessions.evaluate(id, f.caller) }
                    error.code shouldBe ErrorCode.RESTRICTED_VIEW
                    error.message shouldBe "obligation lookup requires a complete snapshot"
                }
                transaction { Batches.selectAll().count() } shouldBe 0L
                runtime.status.read(id, f.caller).actions shouldBe emptyList()
                shouldThrow<AutomationException> { runtime.status.batch(id, f.caller) }.code shouldBe
                    ErrorCode.BATCH_NOT_READY
                runtime.status.read(id, f.caller).verdict shouldBe null
                f.reads.get() shouldBe 3
                // Earlier verified reads remain; the refused lookup never stages narrowed Arrow for matching.
                transaction { RunOutputs.selectAll().count() } shouldBe 2L
                runtime.protocol
                    .read(id, f.caller)
                    .sections.values
                    .flatten()
                    .isNotEmpty() shouldBe true
                runtime.status
                    .read(id, f.caller)
                    .error!!
                    .jsonObject["code"] shouldBe JsonPrimitive("restricted-view")
            } finally {
                runtime.shutdown()
                f.close()
            }
        }

        "ambiguous governed fulfilment retains read evidence without completing any batch or action" {
            val f = fulfilmentFixture(ambiguous = true)
            val runtime = f.start()
            try {
                val opened = runtime.sessions.open("release_order", f.request, f.caller)
                val id = UUID.fromString(opened.response.runId)
                repeat(2) {
                    shouldThrow<AutomationException> { runtime.sessions.evaluate(id, f.caller) }.code shouldBe
                        ErrorCode.PREVIEW_UNSUPPORTED
                }
                transaction { Batches.selectAll().count() } shouldBe 0L
                transaction { RunOutputs.selectAll().count() } shouldBe 3L
                runtime.status.read(id, f.caller).actions shouldBe emptyList()
                runtime.status.read(id, f.caller).status shouldBe "failed"
                f.reads.get() shouldBe 3
            } finally {
                runtime.shutdown()
                f.close()
            }
        }

        "undeclared auxiliary compiler footprint refuses before the lookup executes or a batch commits" {
            val f = fulfilmentFixture(lookupReads = listOf("er.entity.unapproved"))
            val runtime = f.start()
            try {
                val opened = runtime.sessions.open("release_order", f.request, f.caller)
                val id = UUID.fromString(opened.response.runId)
                repeat(2) {
                    shouldThrow<AutomationException> { runtime.sessions.evaluate(id, f.caller) }.code shouldBe
                        ErrorCode.OUT_OF_SCOPE_READ
                }
                f.reads.get() shouldBe 2
                transaction { RunOutputs.selectAll().count() } shouldBe 2L
                transaction { Batches.selectAll().count() } shouldBe 0L
                runtime.status.read(id, f.caller).actions shouldBe emptyList()
                runtime.status.read(id, f.caller).status shouldBe "failed"
            } finally {
                runtime.shutdown()
                f.close()
            }
        }

        "qualified obligation preview persists exact keys and pinned dates through evaluate retry close and restart" {
            val f = obligationFixture()
            f.base.now = Instant.parse("2000-01-01T12:00:00.123456Z")
            val runtime = f.start()
            try {
                val opened = runtime.sessions.open("release_order", f.request, f.caller)
                opened.httpStatus shouldBe 201
                val id = UUID.fromString(opened.response.runId)
                val startedAt = opened.context!!.startedAt
                f.base.now = f.base.now.plusSeconds(1)
                runtime.sessions.evaluate(id, f.caller)
                val batch = runtime.status.batch(id, f.caller)
                val row = batch.rows.single { it.entity == "er.entity.obligation" }
                val data = row.row!!
                data["due"] shouldBe JsonPrimitive("2000-01-15")
                data["run"] shouldBe JsonPrimitive(id.toString())
                data["state"] shouldBe JsonPrimitive("open")
                java.time.LocalDateTime
                    .parse(
                        data.getValue("created_at").jsonPrimitive.content,
                    ).toInstant(ZoneOffset.UTC) shouldBe
                    startedAt
                Json.parseToJsonElement(data.getValue("key").jsonPrimitive.content) shouldBe
                    buildJsonObject { put("line_id", 9007199254740993L) }
                val actions = runtime.status.read(id, f.caller).actions
                val expectations = actions.filter { it.sink == "obligation" }
                expectations.size shouldBe 2
                expectations.forEach { it.batchRows shouldBe listOf(row.seq) }
                runtime.sessions.evaluate(id, f.caller)
                runtime.status.batch(id, f.caller) shouldBe batch
                f.reads.get() shouldBe 2
                runtime.closer.close(id, f.caller)
                val protocol = runtime.protocol.read(id, f.caller)
                runtime.shutdown()
                val restarted = f.start()
                try {
                    restarted.status.batch(id, f.caller) shouldBe batch
                    restarted.status.read(id, f.caller).actions shouldBe actions
                    restarted.protocol.read(id, f.caller) shouldBe protocol
                    transaction { Batches.selectAll().count() } shouldBe 1L
                    f.reads.get() shouldBe 2
                } finally {
                    restarted.shutdown()
                }
            } finally {
                runtime.shutdown()
                f.close()
            }
        }

        "S2.9b T1f: the dated obligation survives in the batch and protocol linked evidence" {
            val f = obligationFixture(workingDue = true)
            f.base.now = Instant.parse("2026-11-16T12:00:00Z")
            val runtime = f.start()
            try {
                val opened = runtime.sessions.open("release_order", f.request, f.caller)
                opened.httpStatus shouldBe 201
                val id = UUID.fromString(opened.response.runId)
                runtime.sessions.evaluate(id, f.caller)
                val batch = runtime.status.batch(id, f.caller)
                val obligation = batch.rows.single { it.entity == "er.entity.obligation" }
                obligation.row!!["due"] shouldBe JsonPrimitive("2026-11-24")
                java.time.LocalDate
                    .parse(
                        obligation.row!!
                            .getValue("due")
                            .jsonPrimitive.content,
                    ).toString() shouldBe
                    "2026-11-24"
                val entries = runtime.protocol.read(id, f.caller).sections
                val writes =
                    entries
                        .getValue("writes")
                        .single()
                        .payload.jsonObject
                writes["batch"] shouldBe JsonPrimitive(batch.batch)
                writes.getValue("entities").jsonObject["er.entity.obligation"] shouldBe JsonPrimitive(1)
                val actions =
                    entries
                        .getValue("actions")
                        .map { it.payload.jsonObject }
                        .filter { it["sink"] == JsonPrimitive("obligation") }
                actions.size shouldBe 2
                actions.forEach { action ->
                    action.getValue("arguments").jsonObject["due"] shouldBe JsonPrimitive("2026-11-24")
                    action.getValue("batchRows").jsonArray shouldBe JsonArray(listOf(JsonPrimitive(obligation.seq)))
                }
                runtime.closer.close(id, f.caller)
                runtime.status
                    .batch(
                        id,
                        f.caller,
                    ).rows
                    .single { it.entity == "er.entity.obligation" }
                    .row!!["due"] shouldBe
                    JsonPrimitive("2026-11-24")
            } finally {
                runtime.shutdown()
                f.close()
            }
        }

        "conflicting obligation due dates leave no durable preview or action evidence" {
            val f = obligationFixture(conflict = true)
            val runtime = f.start()
            try {
                val opened = runtime.sessions.open("release_order", f.request, f.caller)
                val id = UUID.fromString(opened.response.runId)
                repeat(2) {
                    shouldThrow<AutomationException> { runtime.sessions.evaluate(id, f.caller) }.code shouldBe
                        ErrorCode.PREVIEW_UNSUPPORTED
                }
                transaction { Batches.selectAll().count() } shouldBe 0L
                runtime.status.read(id, f.caller).actions shouldBe emptyList()
                runtime.status.read(id, f.caller).status shouldBe "failed"
                f.reads.get() shouldBe 2
            } finally {
                runtime.shutdown()
                f.close()
            }
        }

        "governed generated bigint keys persist through retry close restart and reject stale declarations" {
            val root =
                ApprovalFixture.copyTo(
                    tempdir(prefix = "automation-bundles-").toPath().resolve("generated"),
                    generatedIds = true,
                )

            fun load() =
                BundleLoader(AuthorMap(emptyMap())).load(
                    Checkout(root, "master", "0123456789abcdef", "po", "po@example.org"),
                    BundleKind.SERVED,
                )

            fun selected(bundle: Bundle) =
                bundle.withWriterStorage("reorder_proposal").copy(
                    deployments =
                        bundle.deployments + (
                            "release_native_event" to
                                bundle.deployments.getValue("release_native_event").copy(runAs = ModelRunAs.Caller)
                        ),
                )
            val source = load()
            val f =
                DurableRuntimeFixture(transformBundle = { selected(source) }, queryTable = { request ->
                    if ("approved writer fixture" in request.source) {
                        Table(
                            listOf(
                                ManifestColumn("order_number", "text"),
                                ManifestColumn("route", "text"),
                                ManifestColumn("verdict_reason", "text"),
                            ),
                            listOf(listOf("4711", "release", "approved writer fixture")),
                        )
                    } else {
                        Table(listOf(ManifestColumn("order_number", "text")), listOf(listOf("4711")))
                    }
                })
            val runtime = f.start()
            val request = f.request.copy(idempotencyKey = "generated-writer-once")
            try {
                val opened = runtime.sessions.open("release_order", request, f.caller)
                opened.httpStatus shouldBe 201
                val id = UUID.fromString(opened.response.runId)
                runtime.sessions.evaluate(id, f.caller)
                val batch = runtime.status.batch(id, f.caller)
                val inserts = batch.rows.filter { it.entity == "er.entity.reorder_proposal" }
                inserts.size shouldBe 2
                val ids =
                    inserts.map {
                        it.key!!
                            .getValue("proposal_id")
                            .jsonPrimitive.long
                    }
                ids.distinct().size shouldBe 2
                ids.all { it < 0 } shouldBe true
                val actions = runtime.status.read(id, f.caller).actions
                actions.map {
                    it.arguments
                        .getValue("id")
                        .jsonPrimitive.long
                } shouldBe ids
                actions.map { it.batchRows } shouldBe inserts.map { listOf(it.seq) }
                for (row in inserts) {
                    row.row!!["proposal_id"] shouldBe row.key!!["proposal_id"]
                    row.row!!["run"] shouldBe JsonPrimitive(id.toString())
                    row.row!!["state"] shouldBe JsonPrimitive("proposed")
                    row.row!!["item"] shouldBe JsonPrimitive("4711")
                }
                actions.map { it.would } shouldBe ids.map { "would propose $it for 4711 as proposed" }
                runtime.sessions.evaluate(id, f.caller)
                runtime.sessions
                    .open("release_order", request, f.caller)
                    .response.runId shouldBe id.toString()
                f.reads.get() shouldBe 2
                transaction { Batches.selectAll().count() } shouldBe 1L
                runtime.closer.close(id, f.caller)
                val protocol = runtime.protocol.read(id, f.caller)
                runtime.shutdown()
                val restarted = f.start()
                try {
                    restarted.status.batch(id, f.caller) shouldBe batch
                    restarted.protocol.read(id, f.caller) shouldBe protocol
                    restarted.status.read(id, f.caller).actions shouldBe actions
                    restarted.sessions
                        .open("release_order", request, f.caller)
                        .response.runId shouldBe id.toString()
                    f.reads.get() shouldBe 2
                    transaction { Runs.selectAll().count() } shouldBe 1L
                    transaction { Batches.selectAll().count() } shouldBe 1L
                } finally {
                    restarted.shutdown()
                }
            } finally {
                runtime.shutdown()
                f.close()
            }
            val path = root.resolve("automation/automation.ttrm")
            path.writeText(path.readText().replace("generated: bigint_id_v1", "generated: bigint_id_v2"))
            val changed = load()
            changed.recipes
                .getValue("release_order")
                .coverage.refusal!!
                .contains("stale") shouldBe true
            val stale = DurableRuntimeFixture(transformBundle = { selected(changed) })
            val refused = stale.start()
            try {
                shouldThrow<AutomationException> {
                    refused.sessions.open("release_order", stale.request, stale.caller)
                }.code shouldBe ErrorCode.RECIPE_STALE
                transaction { Runs.selectAll().count() } shouldBe 1L
                transaction { Batches.selectAll().count() } shouldBe 1L
                stale.reads.get() shouldBe 0
            } finally {
                refused.shutdown()
                stale.close()
            }
        }

        /**
         * D-206 (F5) + D-210: two runs of one program over overlapping windows, evaluated by the real producers — the
         * second ([second], [advance] later) plans [entity] rows whose ids its own run seeded and whose [changed] value
         * differs from the first's; the ledger settles them on what the first applied all the same (an insert on a business
         * key: the first proposal stands).
         */
        suspend fun settlesAcrossRuns(
            first: DurableRuntimeFixture,
            second: DurableRuntimeFixture,
            entity: String,
            advance: java.time.Duration,
            changed: String,
            between: () -> Unit = {},
        ) {
            val runtimes = mutableListOf<RecipeRuns>()
            try {
                suspend fun evaluated(
                    f: DurableRuntimeFixture,
                    key: String,
                ): UUID {
                    val runtime = f.start().also { runtimes += it }
                    val opened = runtime.sessions.open("release_order", f.request.copy(idempotencyKey = key), f.caller)
                    val id = UUID.fromString(opened.response.runId)
                    runtime.sessions.evaluate(id, f.caller)
                    // A wet watermark run of program P over [epoch, now) (`prepare`-style: the open is a dry one).
                    val window = Watermark.port(Watermark.EPOCH, f.clock.instant(), listOf("day"), watermark = true)
                    transaction {
                        Runs.update({ Runs.id eq id }) {
                            it[Runs.dryRun] = false
                            it[Runs.program] = "P"
                            it[Runs.port] = window
                        }
                    }
                    runtime.shutdown()
                    return id
                }
                val one = evaluated(first, "f5-first")
                second.base.now = first.base.now.plus(advance)
                between()
                val two = evaluated(second, "f5-second")
                val theirs = first.ledger.readRunBatch(one, first.caller.sub)
                first.ledger.recordApply(
                    UUID.fromString(theirs.batch),
                    theirs.rows.filter { it.entity == entity }.map {
                        org.tatrman.automation.writer
                            .RowOutcome(it.seq, "applied")
                    },
                )

                val state = second.ledger.applyState(two, second.caller.sub)
                val mine = state.plan.rows.filter { it.entity == entity }
                val earlier = theirs.rows.filter { it.entity == entity }
                (mine.isNotEmpty() && mine.size == earlier.size) shouldBe true
                // The run seeds the ids: no key of the re-read's rows is one the first run wrote.
                (mine.map { it.key }.toSet() intersect earlier.map { it.key }.toSet()) shouldBe emptySet()
                // D-210: the planned value differs too (a window-relative `due`, a changed writer argument).
                mine.map { it.row!![changed] } shouldNotBe earlier.map { it.row!![changed] }
                mine
                    .map {
                        org.tatrman.automation.writer.RowIdentity
                            .of(it)
                    }.all { it in state.settled } shouldBe true
            } finally {
                runtimes.forEach { runCatching { it.shutdown() } }
                first.close()
                if (second !== first) second.close()
            }
        }

        "D-206 (F5) + D-210: an obligation settles on its business identity, its window-relative due not counted" {
            // `due = as_of + inbound_reminder`: two days later the re-read plans another due — not a second obligation.
            val f = obligationFixture()
            settlesAcrossRuns(f, f, "er.entity.obligation", java.time.Duration.ofDays(2), "due")
        }

        "D-206 (F5) + D-210: a writer-sink row settles on its route row's key, a changed argument not counted" {
            val root =
                ApprovalFixture.copyTo(
                    tempdir(prefix = "automation-bundles-").toPath().resolve("generated"),
                    generatedIds = true,
                )
            val source =
                BundleLoader(AuthorMap(emptyMap())).load(
                    Checkout(root, "master", "0123456789abcdef", "po", "po@example.org"),
                    BundleKind.SERVED,
                )
            // The proposal's `state` argument is wired to the route row's `verdict_reason` column, so the data decides it
            // (an action change would be a rebuild — its approval dependencies are pinned — not a re-read).
            val recipe = source.recipes.getValue("release_order")
            val wired =
                recipe.recipe.copy(
                    wiring =
                        recipe.recipe.wiring.map {
                            if (it.action ==
                                "release"
                            ) {
                                it.copy(columns = it.columns + ("state" to "verdict_reason"))
                            } else {
                                it
                            }
                        },
                )
            val selected =
                source.withWriterStorage("reorder_proposal").copy(
                    recipes =
                        source.recipes +
                            (
                                "release_order" to
                                    recipe.copy(recipe = wired, manifest = recipe.manifest.copy(recipe = wired))
                            ),
                    deployments =
                        source.deployments + (
                            "release_native_event" to
                                source.deployments.getValue("release_native_event").copy(runAs = ModelRunAs.Caller)
                        ),
                )
            var state = "proposed"
            val f =
                DurableRuntimeFixture(transformBundle = { selected }, queryTable = { request ->
                    if ("approved writer fixture" in request.source) {
                        Table(
                            listOf(
                                ManifestColumn("order_number", "text"),
                                ManifestColumn("route", "text"),
                                ManifestColumn("verdict_reason", "text"),
                            ),
                            listOf(listOf("4711", "release", state)),
                        )
                    } else {
                        Table(listOf(ManifestColumn("order_number", "text")), listOf(listOf("4711")))
                    }
                })
            // The first run proposes `proposed`; the re-read reads `approved` for the same route row.
            settlesAcrossRuns(
                f,
                f,
                "er.entity.reorder_proposal",
                java.time.Duration.ofSeconds(60),
                "state",
                between = { state = "approved" },
            )
        }

        "writer defaults persist across clock movement close and restart" {
            val loc = SourceLocation.UNKNOWN

            fun context(name: String) =
                AutoValue.Obj(
                    listOf(AutoEntry("context", AutoValue.Id(Reference(name), listOf(name), loc), loc)),
                    loc,
                )
            val f =
                DurableRuntimeFixture(transformBundle = { bundle ->
                    val er = bundle.model.schemas.getValue("er") as ErSchema
                    val order = er.entities.values.single { it.qname.name == "order" }
                    val key = order.attributes.single { it.isKey }
                    val target =
                        order.copy(
                            attributes =
                                listOf(
                                    key,
                                    key.copy(qname = key.qname.copy(name = "order.run"), isKey = false, type = "text"),
                                    key.copy(
                                        qname = key.qname.copy(name = "order.opened"),
                                        isKey = false,
                                        type = "datetime",
                                    ),
                                ),
                        )
                    val action =
                        bundle.actions.getValue("release").copy(
                            columns =
                                listOf(
                                    AutomationColumn("order", "order.order_number"),
                                    AutomationColumn("run", "order.run", optional = true),
                                    AutomationColumn("opened", "order.opened", optional = true),
                                ),
                            sinks = mapOf("native" to "writer"),
                            transition = null,
                            set = null,
                            properties =
                                listOf(
                                    "writer_defaults" to
                                        AutoValue.Obj(
                                            listOf(
                                                AutoEntry("run", context("run_id"), loc),
                                                AutoEntry("opened", context("started_at"), loc),
                                            ),
                                            loc,
                                        ),
                                ),
                        )
                    bundle
                        .copy(
                            model =
                                bundle.model.copy(
                                    schemas =
                                        bundle.model.schemas +
                                            ("er" to er.copy(entities = mapOf(target.qname to target))),
                                ),
                        ).withWriterStorage("order")
                        .withActions(bundle.actions + ("release" to action))
                }, afterPrepare = { b ->
                    // S2.3 removed the development bypass: stand in for evidence that covers these defaults.
                    b.copy(
                        recipes =
                            b.recipes.mapValues { (_, r) ->
                                r.copy(
                                    coverage =
                                        r.coverage.copy(
                                            refusal = null,
                                            coverage = null,
                                            defaultsWithoutEvidence = false,
                                        ),
                                )
                            },
                    )
                })
            f.base.now = Instant.parse("2000-01-01T12:00:00.123456Z")
            val runtime = f.start()
            try {
                val opened = runtime.sessions.open("release_order", f.request, f.caller)
                val id = UUID.fromString(opened.response.runId)
                val startedAt = opened.context!!.startedAt
                f.base.now = f.base.now.plusSeconds(1)
                runtime.sessions.evaluate(id, f.caller)
                val batch = runtime.status.batch(id, f.caller)
                val row = batch.rows.single { it.entity == "er.entity.order" }.row!!
                row["run"] shouldBe JsonPrimitive(id.toString())
                OffsetDateTime.parse(row.getValue("opened").jsonPrimitive.content).toInstant() shouldBe startedAt
                val progress = runtime.status.read(id, f.caller)
                progress.actions.single().arguments["run"] shouldBe row["run"]
                progress.actions.single().arguments["opened"] shouldBe row["opened"]
                runtime.closer.close(id, f.caller)
                val protocol = runtime.protocol.read(id, f.caller)
                runtime.shutdown()
                val restarted = f.start()
                try {
                    restarted.status.batch(id, f.caller) shouldBe batch
                    restarted.protocol.read(id, f.caller) shouldBe protocol
                    f.reads.get() shouldBe 2
                    transaction { Batches.selectAll().count() } shouldBe 1L
                } finally {
                    restarted.shutdown()
                }
            } finally {
                runtime.shutdown()
                f.close()
            }
        }

        // ---- a wet run, end to end (open → evaluate → close) ----

        fun wetFixture(
            protocol: String? = null,
            routed: Boolean = true,
            initial: String = "held",
            keys: List<String> = listOf("4711"),
            wire: String = "release",
        ) = wetRuntimeFixture(
            tempdir(prefix = "automation-bundles-").toPath(),
            protocol,
            routed,
            initial,
            keys,
            wire,
        )

        fun dropWet() = dropWetRuntime()

        "protocol: on_route omits the document when every route is none, and keeps it when a route fired" {
            for (routed in listOf(false, true)) {
                LedgerTestDb.reset()
                val (f, _, _) = wetFixture(protocol = "on_route", routed = routed)
                val runtime = f.start()
                try {
                    val id =
                        UUID.fromString(
                            runtime.sessions
                                .open("release_order", f.request, f.caller)
                                .response.runId,
                        )
                    runtime.sessions.evaluate(id, f.caller)
                    runtime.closer.close(id, f.caller)
                    val document = runtime.protocol.read(id, f.caller)
                    if (routed) {
                        document.sections.filterValues { it.isNotEmpty() }.keys.containsAll(
                            setOf("automation", "decision", "writes"),
                        ) shouldBe
                            true
                    } else {
                        document.sections.filterValues { it.isNotEmpty() }.keys shouldBe setOf("automation")
                        document.sections
                            .getValue("automation")
                            .single()
                            .payload shouldBe
                            buildJsonObject { put("sealed", true) }
                    }
                    runtime.closer.close(id, f.caller).status shouldBe "closed"
                    transaction { Runs.selectAll().where { Runs.id eq id }.single()[Runs.status] } shouldBe "closed"
                } finally {
                    runtime.shutdown()
                    f.close()
                    dropWet()
                }
            }
        }
    })

private suspend fun eventually(predicate: () -> Boolean) {
    withTimeout(5000) { while (!withContext(Dispatchers.IO) { predicate() }) delay(10) }
}

internal class RuntimeClock(
    @Volatile var now: Instant,
) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this

    override fun instant(): Instant = now
}

internal class DurableRuntimeFixture(
    sync: String = "60s",
    private val beforeRead: suspend () -> Unit = {},
    transformBundle: (Bundle) -> Bundle = { it },
    /** Applied after the fixture prepares coverage (`withActions`). */
    afterPrepare: (Bundle) -> Bundle = { it },
    private val queryTable: ((RunRequest) -> Table)? = null,
    private val approvalReader: ApprovalReader? = null,
    private val lookupReads: List<String> = listOf("er.entity.obligation"),
    private val calendarReads: List<String> = lookupReads,
    private val queryWarnings: (RunRequest) -> Set<String> = { emptySet() },
    /** S2.2: AUTOMATION_DOOR_WRITE_ROUTES, and the row_writes seam (the component fake). */
    writeRoutes: String = "",
    private val writes: QueryRun? = null,
    /** S3.5: the service credentials (a deployment that runs as a declared identity needs its own). */
    private val tokens: ServiceTokens = ServiceTokens(emptyMap(), { error("unused") }),
    /** The specs run `release_native_event` as its caller; S3.5 keeps its declared `identity.automation_decider`. */
    runAsCaller: Boolean = true,
    terminalRun: (TerminalRun) -> Unit = {},
) {
    /** Every row_writes request that reached the door — a dry run must leave it at zero (R217-L5). */
    val rowWrites = AtomicInteger()

    // Far from the system clock: a queue/session accidentally using wall time would immediately refuse.
    val base = RuntimeClock(Instant.parse("2000-01-01T12:00:00Z"))
    val config =
        AutomationConfig.load(
            ConfigFactory
                .parseString(
                    """
                    automation.db.host = "unused"
                    automation.door.queryUrl = "unused"
                    automation.door.metadataUrl = "unused"
                    automation.door.routes = "demo/erp_db=us-erp,demo/automation_db=us-automation"
                    automation.door.writeRoutes = "$writeRoutes"
                    automation.auth.jwksUrl = "http://unused/certs"
                    automation.auth.issuer = "unused"
                    automation.clock.skew = 90s
                    automation.budgets.syncDefault = $sync
                    automation.budgets.batchDefault = 10s
                    """.trimIndent(),
                ).withFallback(ConfigFactory.parseResources("application.conf"))
                .resolve(),
            emptyMap(),
        )
    val clock = Clock.offset(base, config.clockSkew)
    val ledger = Ledger(config.budgets.batchDefault, clock, terminalRun = terminalRun)
    val stagingRoot = Files.createTempDirectory("au-runtime-pg")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val caller = Caller("sub-maya", "maya", setOf("hartland-sales-managers"), TokenKind.PERSON, "not-stored")

    // The P1/S2.1 runtime specs are previews: S2.2 makes an unflagged open of a wet deployment an auto run (§1.2).
    val request = OpenRequest("release_native_event", buildJsonObject { put("key", "4711") }, dryRun = true)
    val reads = AtomicInteger()
    private val columns = listOf(ManifestColumn("order_number", "text"), ManifestColumn("verdict_reason", "text"))
    private val source =
        BundleLoader(AuthorMap(emptyMap()), clock).load(
            Checkout(
                Path.of("src/test/resources/bundles/hartland"),
                "master",
                "0123456789abcdef0123456789abcdef01234567",
                "po",
                "po@example.org",
            ),
            BundleKind.SERVED,
        )
    private val recipe =
        source.recipes.getValue("release_order").let { r ->
            val metadata =
                r.recipe.copy(
                    parts = emptyList(),
                    wiring = listOf(ManifestWiring(listOf("way.release"), "release", mapOf("order" to "order_number"))),
                    roles =
                        ManifestRoles(
                            "placed",
                            emptyList(),
                            "way",
                            routes = listOf(ManifestRoute("release")),
                        ),
                )
            r.copy(
                recipe = metadata,
                manifest =
                    r.manifest.copy(
                        recipe = metadata,
                        waves = listOf(listOf("placed"), listOf("way")),
                        islands =
                            listOf(
                                ManifestIsland(
                                    "placed",
                                    outputs =
                                        listOf(
                                            ManifestOutput(
                                                "orders",
                                                "c.sql",
                                                columns = columns,
                                                keyed = true,
                                                storage = "erp_db",
                                            ),
                                        ),
                                ),
                                ManifestIsland(
                                    "way",
                                    outputs =
                                        listOf(
                                            ManifestOutput(
                                                "release",
                                                "r.sql",
                                                columns = columns,
                                                keyed = true,
                                                storage = "erp_db",
                                            ),
                                        ),
                                ),
                            ),
                    ),
                statements = mapOf("c.sql" to "candidates", "r.sql" to "route"),
            )
        }
    val served: Bundle get() = bundle

    /** S3.5: a refresh the runtime sees from now on (the D-99 check of an answer); null = the fixture's bundle. */
    @Volatile var refreshed: Bundle? = null

    private val bundle =
        transformBundle(
            source.copy(
                recipes = source.recipes + ("release_order" to recipe),
                // ⚑AU-S31-4: an on-event run lives by its sync budget; these specs drive the batch deadline (10 s).
                programs =
                    source.programs.mapValues { (name, p) ->
                        if (name == "release_on_placement") p.copy(mode = "batch") else p
                    },
                deployments =
                    if (runAsCaller) {
                        source.deployments +
                            (
                                "release_native_event" to
                                    source.deployments.getValue("release_native_event").copy(runAs = ModelRunAs.Caller)
                            )
                    } else {
                        source.deployments
                    },
            ),
        ).let { afterPrepare(it.withActions(it.actions)) }
    private val query =
        object : QueryRun {
            override suspend fun compile(request: RunRequest) =
                CompileResponse
                    .newBuilder()
                    .setPlan(PlanNode.newBuilder().setValues(ValuesNode.getDefaultInstance()))
                    .setErReads(
                        ErReadScope.newBuilder().addAllObjects(
                            when {
                                "_au_obligation_entity_" in request.source -> lookupReads
                                "FROM er.entity.date_dim cal" in request.source -> calendarReads
                                else -> emptyList()
                            },
                        ),
                    ).build()

            override fun run(request: RunRequest): kotlinx.coroutines.flow.Flow<ResultBatch> {
                if (request.sourceLanguage == org.tatrman.translate.v1.Language.REL_NODE) {
                    rowWrites.incrementAndGet()
                    return requireNotNull(
                        writes,
                    ) { "a row_writes request reached a door with no write seam" }.run(request)
                }
                return flow {
                    request.world shouldBe
                        if ("_au_obligation_entity_" in request.source ||
                            "FROM \"obligation\"" in request.source
                        ) {
                            "us-automation"
                        } else {
                            "us-erp"
                        }
                    reads.incrementAndGet()
                    beforeRead()
                    val table = queryTable?.invoke(request) ?: Table(columns, listOf(listOf("4711", "SQL reason")))
                    emit(
                        ResultBatch
                            .newBuilder()
                            .setContext(
                                request.context.toBuilder().addAllWarnings(
                                    queryWarnings(request).map {
                                        org.tatrman.plan.v1.Warning
                                            .newBuilder()
                                            .setCode(it)
                                            .build()
                                    },
                                ),
                            ).setBatchRowCount(
                                table.rows.size.toLong(),
                            ).setArrowIpc(ByteString.copyFrom(ArrowTables.encode(table)))
                            .build(),
                    )
                }
            }
        }

    fun start(
        previewBundle: ((String, Caller) -> PreviewAccess)? = null,
        foreignWorker: ForeignDryWorker? = null,
    ) = RecipeRuns(
        config,
        { refreshed ?: bundle },
        approvalReader ?: ApprovalReader {
            _,
            _,
            _,
            ->
            true
        },
        tokens,
        ledger,
        scope,
        clock,
        query,
        LocalStagingStore(stagingRoot),
        previewBundle = previewBundle,
        foreignWorker = foreignWorker,
    )

    fun close() {
        scope.cancel()
    }
}

/** These synthetic writer targets have no physical table binding; declare their test-only placement. */
private fun Bundle.withWriterStorage(entity: String): Bundle {
    val schema = model.schemas.getValue("world") as WorldSchema
    val worlds =
        schema.worlds.mapValues { (_, world) ->
            world.copy(
                storages =
                    world.storages.map { storage ->
                        if (storage.qname.name != "erp_db") {
                            storage
                        } else {
                            val writable = storage.writable + entity
                            val value =
                                PropertyValue.ListValue(
                                    writable.map { PropertyValue.StringValue(it, SourceLocation.UNKNOWN) },
                                    SourceLocation.UNKNOWN,
                                )
                            storage.copy(writable = writable, manifest = storage.manifest + ("writable" to value))
                        }
                    },
            )
        }
    return copy(model = model.copy(schemas = model.schemas + ("world" to schema.copy(worlds = worlds))))
}
