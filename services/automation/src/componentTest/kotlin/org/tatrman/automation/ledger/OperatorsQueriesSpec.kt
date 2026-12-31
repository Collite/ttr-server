// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.writer.modelSnapshot
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.Value
import org.tatrman.translate.snapshot.SnapshotModelHandle
import org.tatrman.translate.snapshot.withPlanNamespaces
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult
import org.tatrman.translator.params.SqlParam
import org.tatrman.ttr.metadata.model.DbSchema
import org.tatrman.ttr.metadata.model.ModelDescriptor
import org.tatrman.ttr.metadata.reconcile.ModelReconciler
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import kotlin.io.path.copyTo
import kotlin.io.path.createParentDirectories
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.writeText

/**
 * The operator's lists as the door answers them: the package is loaded as metadata loads it, the pinned translator
 * turns each query with its parameters into the SQL of the database, and the ledger answers it. Each list has rows that
 * belong in it and rows that do not; who may ask is the policies' matter and is not looked at here.
 */
class OperatorsQueriesSpec :
    StringSpec({
        val ds = LedgerTestDb.ready().getDataSource()

        // The package's files as the service's archive has them, beside a table of the estate's own.
        val root = Files.createTempDirectory("ops-model")
        Path.of("src/main/resources/ops").listDirectoryEntries("*.ttrm").forEach {
            it.copyTo(root.resolve("automation/ops/${it.name}").createParentDirectories())
        }
        root.resolve("shop/tables.ttrm").createParentDirectories().writeText(
            "package shop\nmodel db schema dbo\n\n" +
                "def table ops_runs { primaryKey: [\"id\"], columns: [def column id { type: text, isKey: true }] }\n",
        )
        val loaded =
            ModelReconciler(ModelDescriptor(id = "ops", name = "ops")).reconcile(
                listOf(FileBasedSource("ops", 100, LocalFsStorage("ops", root)).load()),
            )
        val queries =
            loaded.model.queries.values
                .associateBy { it.qname.name }
        val handle = SnapshotModelHandle.from(modelSnapshot(loaded.model))

        fun execute(sql: String) =
            ds.connection.use { c ->
                c.autoCommit = true
                c.createStatement().use { it.execute(sql) }
            }

        /** The rows of the query [name], each as its texts in the order of its columns. */
        fun ask(
            name: String,
            vararg given: Pair<String, String>,
        ): List<List<String?>> {
            val query = checkNotNull(queries[name]) { "no query $name" }
            query.parameters.map { it.name } shouldContainExactly given.map { it.first }
            val types = query.parameters.associate { it.name to it.type }
            val bound =
                given.map { (parameter, value) ->
                    val typed = Value.newBuilder()
                    if (types[parameter] == "timestamp") typed.datetimeValue = value else typed.stringValue = value
                    ParameterBinding
                        .newBuilder()
                        .setName(parameter)
                        .setType(types[parameter])
                        .setValue(typed)
                        .build()
                }
            val plan =
                Translator(handle)
                    .parseToRelNode(
                        source = query.sourceText,
                        sourceLanguage = Language.SQL,
                        targetSchema = SchemaCode.DB,
                        sourceSchema = SchemaCode.DB,
                        parameters = given.map { (name, value) -> SqlParam(name, types.getValue(name), value) },
                        strictLane = true,
                    ).let { it as? ParseResult.Success ?: error("$name: $it") }
                    .plan
            val physical =
                Translator(withPlanNamespaces(handle, plan))
                    .unparseFromRelNode(plan, Language.SQL, SqlDialect.POSTGRESQL, parameters = bound)
                    .let { it as? UnparseResult.Success ?: error("$name: $it") }
            return ds.connection.use { c ->
                // The search path of the connection, as worker-postgres sets it.
                c.autoCommit = false
                c.createStatement().use { it.execute("SET LOCAL search_path = automation, pg_catalog") }
                withClue(physical.output) {
                    c.prepareStatement(physical.output).use { s ->
                        physical.parameters.forEachIndexed { i, p ->
                            // As the worker binds them.
                            if (p.value.vCase == Value.VCase.DATETIME_VALUE) {
                                s.setTimestamp(i + 1, Timestamp.from(Instant.parse(p.value.datetimeValue)))
                            } else {
                                s.setString(i + 1, p.value.stringValue)
                            }
                        }
                        s.executeQuery().use { rs ->
                            buildList {
                                while (rs.next()) add((1..rs.metaData.columnCount).map { rs.getString(it) })
                            }
                        }
                    }
                }.also { c.rollback() }
            }
        }

        val since = "2026-03-01T10:00:00Z"
        val until = "2026-03-01T11:00:00Z"
        val period = arrayOf("since" to since, "until" to until)
        val names = mutableMapOf<String, String>()

        fun id(run: String) = names.entries.single { it.value == run }.key

        /** The names of the runs in the column [at], in their order. */
        fun List<List<String?>>.runs(at: Int = 0) = map { names[it[at]] ?: "another" }

        /**
         * One run of the workflow `lists`, begun on 1 March 2026 at [at], UTC. Without a [result] it has no end. With [check] it
         * is that of a golden case.
         */
        fun run(
            name: String,
            at: String,
            status: String,
            result: String? = "{}",
            partial: Boolean = false,
            origin: String = "mail",
            order: String = "SO-1",
            deadline: String = "2027-01-01T00:00:00Z",
            dry: Boolean = false,
            trial: Boolean = false,
            check: Boolean = false,
        ) {
            val id = UUID.randomUUID().toString()
            names[id] = name
            val end = if (result == null) "NULL, NULL" else "'2026-03-01T12:00:00Z', '$result'"
            val slot =
                when {
                    trial -> "'pr-7', 'issuer', 'ann', 'demo'"
                    check -> "NULL, NULL, NULL, 'checks'"
                    else -> "NULL, NULL, NULL, NULL"
                }
            val asOf = if (check) "'2026-01-01T00:00:00Z'" else "NULL"
            val asked = if (check) "'check', NULL, NULL, NULL" else "'workflow', 'lists', '$id', 'h'"
            execute(
                "INSERT INTO automation.runs (id, recipe, status, kind, client, request_id, content_hash, key, " +
                    "workflow, deadline, started_at, sealed_at, result, partial, origin, dry_run, slot, " +
                    "slot_issuer, slot_subject, world, as_of) VALUES ('$id', 'lists', '$status', $asked, " +
                    "'{\"order\": \"$order\"}', 'lists', '$deadline', '2026-03-01T${at}Z', $end, " +
                    "$partial, '$origin', ${dry || trial || check}, $slot, $asOf)",
            )
        }

        fun write(
            run: String,
            path: String,
            at: String,
            effect: String,
            state: String = "finished",
        ) = execute(
            "INSERT INTO automation.effects (run_id, step_path, kind, operation, write, retryable, state, replica, " +
                "effect, started_at) VALUES ('${id(run)}', '$path', 'call', 'release', true, false, '$state', 'r', " +
                "'$effect', '2026-03-01T${at}Z')",
        )

        fun verdict(
            run: String,
            candidate: Int,
            route: String?,
            reason: String = "no_row",
        ) = execute(
            "INSERT INTO automation.verdict_rows (run_id, step_path, candidate_hash, ordinal, candidate, route, " +
                "refused) VALUES ('${id(run)}', 'v', 'h$candidate', 0, '{\"line\": $candidate}', " +
                if (route == null) "NULL, '{\"reason\": \"$reason\"}')" else "'$route', NULL)",
        )

        val failed = """{"failure": {"step": "w", "kind": "step"}}"""

        beforeSpec {
            LedgerTestDb.reset()
            run("first", "10:00:00", "failed", failed)
            run("part", "10:30:00", "closed", partial = true, order = "SO-2")
            run("well", "10:40:00", "closed", origin = "portal")
            run("dry", "10:31:00", "failed", failed, dry = true)
            run("before", "09:59:59", "failed", failed, partial = true)
            run("after", "11:00:00", "failed", failed, partial = true)
            run("trial", "10:32:00", "failed", failed, partial = true, trial = true)
            run("open", "10:20:00", "running", null, origin = "x", order = "SO-9", deadline = "2026-03-01T10:50:00Z")
            run("open trial", "10:21:00", "running", null, deadline = "2026-03-01T10:50:00Z", trial = true)
            run("check", "10:33:00", "failed", failed, partial = true, check = true)
            run("open check", "10:22:00", "running", null, deadline = "2026-03-01T10:50:00Z", check = true)
            for (run in listOf("first", "trial", "check")) {
                write(run, "w", "10:05:00", "done_not_confirmed", "not_confirmed")
                write(run, "a", "10:06:00", "needs_approval", "needs_approval")
                write(run, "d", "10:07:00", "done_confirmed")
                verdict(run, 1, "release")
                verdict(run, 2, "release")
                verdict(run, 3, null)
                verdict(run, 4, null, "two_rows")
                // A route may have this name: it is a decision like any other.
                verdict(run, 5, "refused")
            }
            for ((run, at) in listOf("before" to "09:59:59", "after" to "11:00:00")) {
                write(run, "w", at, "done_not_confirmed", "not_confirmed")
                write(run, "a", at, "needs_approval", "needs_approval")
                verdict(run, 1, "release")
            }
            // A write that begins on the other side of the period's edge than its run.
            write("well", "late", "11:00:01", "done_confirmed")
            write("before", "early", "10:00:30", "refused")
        }

        "the package loads without an error, and every query of it is asked here" {
            loaded.errors.map { it.message } shouldBe emptyList()
            queries.keys shouldBe
                setOf(
                    "writes_not_confirmed",
                    "runs_failed",
                    "runs_partial",
                    "approvals_needed",
                    "callbacks_undelivered",
                    "runs_unsealed_old",
                    "runs_by_origin",
                    "runs_by_key",
                    "counts_by_route_and_effect",
                    "admission_refused",
                    "review_open",
                    "review_done",
                )
        }

        "each table of the package is a view with the same columns in the same order" {
            val views =
                ds.connection
                    .use { c ->
                        c.createStatement().use { s ->
                            s
                                .executeQuery(
                                    "SELECT table_name, column_name FROM information_schema.columns " +
                                        "WHERE table_schema = 'automation' AND table_name LIKE 'ops\\_%' " +
                                        "ORDER BY table_name, ordinal_position",
                                ).use { rs -> buildList { while (rs.next()) add(rs.getString(1) to rs.getString(2)) } }
                        }
                    }.groupBy({ it.first }, { it.second })
            val tables =
                (loaded.model.schemas["db"] as DbSchema)
                    .tables.values
                    .filter { it.qname.namespace == "automation" }
            tables.associate { table ->
                table.qname.name to table.columns.map { it.qname.name.substringAfterLast('.') }
            } shouldBe views
        }

        "a query of the estate's own finds no golden case: no view has its run" {
            fun count(
                relation: String,
                column: String,
                run: String,
            ) = ds.connection.use { c ->
                c.createStatement().use { s ->
                    s.executeQuery("SELECT count(*) FROM automation.$relation WHERE $column::text = '${id(run)}'").use {
                        it.next()
                        it.getInt(1)
                    }
                }
            }
            for ((view, table) in mapOf(
                "ops_runs" to "runs",
                "ops_run_keys" to "runs",
                "ops_steps" to "effects",
                "ops_effects" to "effects",
                "ops_decisions" to "verdict_rows",
            )) {
                withClue(view) {
                    val column = if (view == "ops_runs") "id" else "run_id"
                    count(table, if (table == "runs") "id" else "run_id", "check") shouldBeGreaterThan 0
                    count(view, column, "check") shouldBe 0
                    // A trial is there, and has its slot.
                    count(view, column, "trial") shouldBeGreaterThan 0
                }
            }
        }

        "a period holds its beginning and not its end, and no list has a trial or a golden case" {
            ask("runs_failed", *period).let {
                it.runs() shouldContainExactly listOf("dry", "first")
                it.last().subList(4, 8) shouldBe listOf("w", "step", "mail", """{"order": "SO-1"}""")
            }
            ask("runs_partial", *period).runs() shouldContainExactly listOf("part")
            ask("runs_by_origin", "origin" to "mail", *period).runs() shouldContainExactly
                listOf("dry", "part", "first")
        }

        "the runs of a value in the key" {
            val key = arrayOf("workflow" to "lists", "field" to "order", "content" to "SO-1")
            ask("runs_by_key", *key, *period).runs() shouldContainExactly listOf("well", "dry", "first")
        }

        "the writes that a person has to look at" {
            ask("writes_not_confirmed", *period).map { listOf(names[it[0]], it[2], it[3]) } shouldBe
                listOf(listOf("first", "w", "release"))
            ask("approvals_needed", *period).map { listOf(names[it[0]], it[2], it[3], it[4]) } shouldBe
                listOf(listOf("first", "a", "release", """{"order": "SO-1"}"""))
        }

        "a run without an end is listed once its deadline is over" {
            ask("runs_unsealed_old", "now" to "2026-03-01T10:50:00Z").runs() shouldBe emptyList()
            ask("runs_unsealed_old", "now" to until).runs() shouldBe listOf("open")
        }

        "the counts: routes, refused candidates, effects, ends and failures, without a dry run, by the run's start" {
            ask("counts_by_route_and_effect", *period).map { it.joinToString(" ") }.toSet() shouldBe
                setOf(
                    "lists decision release 2",
                    "lists decision refused 1",
                    "lists refused_candidate no_row 1",
                    "lists refused_candidate two_rows 1",
                    "lists write done_not_confirmed 1",
                    "lists write needs_approval 1",
                    // One of them began after the period, and its run in it.
                    "lists write done_confirmed 2",
                    "lists run failed 1",
                    "lists run partial 1",
                    "lists run closed 1",
                    "lists run running 1",
                    "lists failure step 1",
                )
        }

        "a callback that was given up is listed, and one that waits or arrived is not" {
            for ((run, state) in listOf("first" to "undelivered", "part" to "delivered", "well" to "pending")) {
                execute(
                    "INSERT INTO automation.outbox (run_id, client, address, state, attempts, next_at, last_error) " +
                        "VALUES ('${id(run)}', 'lists', 'https://shop.example/done?token=secret', '$state', 3, " +
                        "now(), 'gone')",
                )
            }
            ask("callbacks_undelivered").map { listOf(names[it[1]], it[4], it[6], it[7]) } shouldBe
                listOf(listOf("first", "https://shop.example/done", "3", "gone"))
        }

        "the decisions that wait for a person, and those that have their verdict, each by its own time" {
            fun item(
                hash: String,
                drawn: String,
                judged: String? = null,
                kept: String = "2100-06-01T00:00:00Z",
            ) {
                val own = UUID.randomUUID().toString()
                names[own] = "item $hash"
                val verdict = judged?.let { "'wrong', 'a private note', 'rita', 'i', 's', '2026-03-01T${it}Z'" }
                execute(
                    "INSERT INTO automation.review_items (id, run_id, step_path, candidate_hash, candidate, route, " +
                        "because, rate, drawn_at, kept_until, verdict, note, reviewer, reviewer_issuer, " +
                        "reviewer_subject, at) VALUES ('$own', '${id("first")}', 'v', '$hash', " +
                        "'{\"line\": 1}', 'release', 'in stock', 0.05, '2026-03-01T${drawn}Z', '$kept', " +
                        "${verdict ?: "NULL, NULL, NULL, NULL, NULL, NULL"})",
                )
            }
            item("early", "09:59:59")
            item("open", "10:00:00")
            item("open later", "10:30:00")
            item("next", "11:00:00")
            item("over", "10:10:00", kept = "2026-04-01T00:00:00Z")
            item("judged", "08:00:00", judged = "10:59:59")
            item("judged before", "08:30:00", judged = "10:00:00")
            item("judged next", "10:15:00", judged = "11:00:00")
            item("judged and over", "08:00:00", judged = "10:20:00", kept = "2026-04-01T00:00:00Z")
            val row = listOf("lists", "lists", "v", """{"line": 1}""", "release", "in stock")
            ask("review_open", *period).let { rows ->
                rows.runs() shouldBe listOf("item open later", "item open")
                rows.runs(at = 1) shouldBe listOf("first", "first")
                rows.map { it.subList(2, 8) } shouldBe listOf(row, row)
                rows.map { it[8]?.toBigDecimal()?.compareTo("0.05".toBigDecimal()) } shouldBe listOf(0, 0)
                // The texts have the time zone of the machine; the year is the same in each.
                rows.map { it.subList(9, 11).map { at -> at?.take(4) } } shouldBe List(2) { listOf("2026", "2100") }
            }
            ask("review_done", *period).let { rows ->
                rows.runs() shouldBe listOf("item judged", "item judged before")
                rows.map { it.subList(2, 10) } shouldBe List(2) { row + listOf("wrong", "rita") }
                withClue("$rows") { rows.flatten().none { "private" in it.orEmpty() } shouldBe true }
            }
        }

        "a refused request is listed with its key" {
            for ((request, at) in listOf("r1" to "09:59:59", "r2" to "10:00:00", "r3" to "11:00:00")) {
                execute(
                    "INSERT INTO automation.admission_refusals (at, client, principal, request_id, workflow, code, " +
                        "key) VALUES ('2026-03-01T${at}Z', 'lists', 'ann', '$request', 'lists', 'stale', " +
                        "'{\"order\": \"SO-1\"}')",
                )
            }
            ask("admission_refused", *period).map { it.drop(1) } shouldBe
                listOf(listOf("lists", "ann", "stale", "lists", "r2", """{"order": "SO-1"}"""))
        }
    })
