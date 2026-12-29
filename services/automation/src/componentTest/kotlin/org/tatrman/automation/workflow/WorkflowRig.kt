// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.mcp.identity.Verification
import org.tatrman.automation.identity.CallerVerifier
import com.typesafe.config.Config
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.journal.Pause
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** Its digits are replaced by those that belong to the file. */
const val PROCESS_KEY = "wf_demo_orders_release_order_000000000000"
const val WORKFLOW = "demo.orders.release_order"

/** One workflow whose steps are what the spec says; a step runs its lambda, or answers at once. */
class StandIns(
    private val steps: Map<String, Step>,
    deadline: Duration = Duration.ofMinutes(2),
    name: String = WORKFLOW,
    key: String = PROCESS_KEY,
) : Workflows {
    val workflow =
        bpmn(key, steps.keys.toList(), steps.filterValues { it === DO }.keys).let { file ->
            val own = WorkflowBundles.keyOf(key, file)
            Workflow(name, own, file.replace(key, own), deadline)
        }

    override fun all() = listOf(workflow)

    override fun step(
        run: UUID,
        processKey: String,
        activity: String,
    ) = steps[activity].takeIf { processKey == workflow.processKey }

    override fun called(
        run: UUID,
        processKey: String,
        activity: String,
    ): String? = null

    companion object {
        /** Stands for a step that runs another workflow; the journal has no row of its own for it yet. */
        val DO = read()
    }
}

/** Several workflows. One served later under the same name is what the next request gets. */
class Served(
    vararg files: StandIns,
    private val called: (UUID) -> String? = { null },
) : Workflows {
    private val files = CopyOnWriteArrayList(files)

    fun serve(file: StandIns) = files.add(0, file)

    override fun all() = files.map { it.workflow }

    override fun step(
        run: UUID,
        processKey: String,
        activity: String,
    ) = files.firstNotNullOfOrNull { it.step(run, processKey, activity) }

    override fun called(
        run: UUID,
        processKey: String,
        activity: String,
    ) = called(run)
}

fun read(perform: (StepCall) -> StepAnswer = { StepAnswer.Done() }) = Step("query", write = false, perform = perform)

fun write(
    retryable: Boolean = false,
    perform: (StepCall) -> StepAnswer = { StepAnswer.Done() },
) = Step("procedure", write = true, retryable = retryable, operation = "demo.orders.release", perform = perform)

/** Stands for admission: every client may ask for every workflow there is, and nobody asks on behalf of a user. */
class EveryClient(
    private val workflows: Workflows,
) : Admission {
    override fun client(caller: Caller) =
        object : ClientAdmission {
            override val client = caller.requireClient()

            override fun user(token: String?): Caller? = null

            override fun admit(
                request: RunRequest,
                user: Caller?,
            ) = Admitted(
                request.workflow?.let(workflows::named)
                    ?: throw RequestRefused(RequestErrorCode.WORKFLOW_UNKNOWN, "no such workflow"),
                dryRun = request.dryRun,
            )
        }
}

fun RunRequest.body(): String = Json.encodeToString(RunRequest.serializer(), this)

/** Knows no token. */
val NO_REALM = CallerVerifier { Verification.Invalid("unknown") }

/** The service's own classes on the specs' PostgreSQL, with the settings that ship unless a spec says otherwise. */
class WorkflowRig(
    val workflows: Workflows,
    config: WorkflowConfig = WorkflowConfig("replica-0"),
    val db: DataSource = LedgerTestDb.ready().getDataSource(),
    /** What the engine uses, when that is not what the spec looks at the database with. */
    engineDb: Config = LedgerTestDb.config,
    val service: DataSource = db,
    admission: Admission = EveryClient(workflows),
    val pause: Pause = Pause(service),
    callers: CallerVerifier = NO_REALM,
) : AutoCloseable {
    val engine = WorkflowEngine(engineDb, service, workflows, config, pause)
    val runs = WorkflowRuns(admission, engine, db, Duration.ofMinutes(2), callers)

    fun request(
        id: String,
        order: Int = 1,
        workflow: String = WORKFLOW,
        dry: Boolean = false,
    ): UUID = runs.request(CALLER, RunRequest(workflow, key = key(order), requestId = id, dryRun = dry).body()).id

    fun result(run: UUID): JsonObject? = runs.read(CALLER, RunRef.ByRun(run.toString())).result

    /** As long as [BundleReplica.sealed] waits, for the same reason. */
    fun sealed(
        run: UUID,
        within: Duration = Duration.ofSeconds(60),
    ): JsonObject = await("run $run is sealed", within) { result(run) }

    fun <T> rows(
        sql: String,
        vararg args: Any?,
        read: (ResultSet) -> T,
    ): List<T> = db.readCommitted { it.query(sql, *args, read = read) }

    fun execute(
        sql: String,
        vararg args: Any?,
    ): Int = db.readCommitted { it.exec(sql, *args) }

    /** The journal: `step state outcome effect attempt` per row, in the order of the steps. */
    fun journal(run: UUID): List<String> =
        rows(
            "SELECT concat_ws(' ', step_path, state, outcome, coalesce(effect, '-'), attempt) " +
                "FROM automation.effects WHERE run_id = ? ORDER BY started_at",
            run,
        ) { it.getString(1) }

    fun cancel(run: UUID): RunView = runs.cancel(CALLER, RunRef.ByRun(run.toString()))

    /** Lets [ask] wait for the run's row, which another transaction holds; [meanwhile] happens in that wait. */
    fun <T> waiting(
        run: UUID,
        meanwhile: (Connection) -> Unit,
        ask: () -> T,
    ): T =
        LedgerTestDb.dataSource("automation", "automation", "automation").connection.use { holder ->
            holder.autoCommit = false
            holder.query("SELECT 1 FROM automation.runs WHERE id = ? FOR UPDATE", run) {}
            val asked = CompletableFuture.supplyAsync(ask)
            await("it waits for the run's row") {
                rows("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'") { it.getInt(1) }
                    .single()
                    .takeIf { it > 0 }
            }
            meanwhile(holder)
            holder.commit()
            asked.get(20, TimeUnit.SECONDS)
        }

    /** The run's own records in the protocol, oldest first. */
    fun protocol(
        run: UUID,
        section: String = "step",
    ): List<JsonObject> =
        rows(
            "SELECT payload::text FROM automation.run_protocol WHERE run = ? AND section = ? ORDER BY seq",
            run,
            section,
        ) {
            Json.parseToJsonElement(it.getString(1)).jsonObject
        }

    /** Moves the run's deadline into the past; the engine's timer still stands where it was. */
    fun expire(run: UUID) =
        execute("UPDATE automation.runs SET deadline = clock_timestamp() - interval '1 second' WHERE id = ?", run)

    /** Moves the deadline of these runs, for the ledger and for the engine's timers: now, or [after] a while. */
    fun due(
        vararg runs: UUID,
        after: Duration = Duration.ZERO,
    ) = db.readCommitted { c ->
        runs.forEach {
            c.exec(
                "UPDATE automation.runs SET deadline = clock_timestamp() + ? * interval '1 second' WHERE id = ?",
                after.seconds,
                it,
            )
            c.timerDue(it, after)
        }
    }

    /** Holds the run's row with its deadline passed: whoever seals the run waits in the middle of firing its timer. */
    fun <T> holding(
        run: UUID,
        block: (pid: Int, release: () -> Unit) -> T,
    ): T =
        LedgerTestDb.dataSource("automation", "automation", "automation").connection.use { c ->
            c.autoCommit = false
            c.exec("UPDATE automation.runs SET deadline = clock_timestamp() WHERE id = ?", run)
            db.readCommitted { it.timerDue(run) }
            await("a deadline thread waits for the run's row") {
                rows("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'") { it.getInt(1) }
                    .single()
                    .takeIf { it > 0 }
            }
            block(c.query("SELECT pg_backend_pid()") { it.getInt(1) }.single()) { c.commit() }
        }

    private fun Connection.timerDue(
        run: UUID,
        after: Duration = Duration.ZERO,
    ) = exec(
        "UPDATE engine.act_ru_job j SET duedate_ = ? FROM engine.act_ru_execution e " +
            "WHERE j.type_ = 'timer' AND e.id_ = j.process_instance_id_ AND e.business_key_ = ?",
        Timestamp(System.currentTimeMillis() + after.toMillis()),
        run.toString(),
    )

    /** Seconds from each run's deadline to its seal. */
    fun lateness(): List<Double> =
        rows("SELECT extract(epoch FROM sealed_at - deadline) FROM automation.runs WHERE sealed_at IS NOT NULL") {
            it.getDouble(1)
        }

    fun engineIsEmpty() =
        await("nothing is left in the engine", Duration.ofSeconds(60)) {
            rows("SELECT (SELECT count(*) FROM engine.act_ru_execution) + (SELECT count(*) FROM engine.act_ru_job)") {
                it.getInt(1)
            }.single().takeIf { it == 0 }
        }

    override fun close() = engine.close()

    companion object {
        /** A client's own token, unsigned here: only the routes verify it. */
        val CALLER: Caller by lazy { TestRealm().use { requireNotNull(Caller.of(it.service("demo-client"))) } }

        fun key(order: Int) = JsonObject(mapOf("order" to JsonPrimitive(order)))

        /** The first database of a process loads a native library, for up to a minute on some machines. */
        private val decisionsLoaded: Unit by lazy { DriverManager.getConnection("jdbc:duckdb:").close() }

        /** Nothing of an earlier spec is left in the ledger or in the engine, and no run waits for that library. */
        fun reset() {
            decisionsLoaded
            LedgerTestDb.reset()
            LedgerTestDb.ready().getDataSource().readCommitted {
                it.exec(
                    "TRUNCATE engine.act_ru_job, engine.act_ru_variable, engine.act_ru_execution, " +
                        "engine.act_ru_incident, engine.act_ru_event_subscr, engine.act_ru_jobdef, " +
                        "engine.act_re_procdef, engine.act_re_deployment, engine.act_ge_bytearray CASCADE",
                )
            }
        }

        inline fun rig(
            workflows: Workflows,
            start: Boolean = true,
            block: (WorkflowRig) -> Unit,
        ) {
            reset()
            WorkflowRig(workflows).use {
                if (start) it.engine.start()
                block(it)
            }
        }

        /** Two replicas on one database, each with its own pools and its own name. */
        inline fun replicas(
            workflows: Workflows,
            first: WorkflowConfig = WorkflowConfig("replica-0"),
            start: Boolean = true,
            block: (WorkflowRig, WorkflowRig) -> Unit,
        ) {
            reset()
            servicePool().use { own ->
                WorkflowRig(workflows, first).use { a ->
                    WorkflowRig(workflows, WorkflowConfig("replica-1"), own).use { b ->
                        if (start) {
                            a.engine.start()
                            b.engine.start()
                        }
                        block(a, b)
                    }
                }
            }
        }

        /** As the service makes its own; a second one of its class would take over Exposed's default database. */
        fun servicePool(): HikariDataSource {
            val db = LedgerTestDb.config
            return HikariDataSource(
                HikariConfig().apply {
                    jdbcUrl =
                        "jdbc:postgresql://${db.getString("host")}:${db.getString("port")}/${db.getString("database")}"
                    username = db.getString("user")
                    password = db.getString("password")
                    maximumPoolSize = 3
                    isAutoCommit = false
                    transactionIsolation = "TRANSACTION_REPEATABLE_READ"
                },
            )
        }
    }
}

fun JsonObject.text(name: String): String = getValue(name).jsonPrimitive.content

fun <T : Any> await(
    what: String,
    within: Duration = Duration.ofSeconds(20),
    read: () -> T?,
): T {
    val end = System.nanoTime() + within.toNanos()
    while (System.nanoTime() < end) {
        read()?.let { return it }
        Thread.sleep(50)
    }
    error("not within ${within.toSeconds()} s: $what")
}

/** Steps in a row, in the shape the compiler emits: a gateway after each, all under one deadline. */
fun bpmn(
    process: String,
    steps: List<String>,
    calls: Set<String> = emptySet(),
): String {
    val body =
        steps.withIndex().joinToString("\n") { (i, step) ->
            val next = steps.getOrNull(i + 1) ?: "ttr_end"
            """
            ${if (step in calls) call(step) else service(step)}
            <sequenceFlow id="${step}__gate_in" sourceRef="$step" targetRef="${step}__gate"/>
            <exclusiveGateway id="${step}__gate" default="${step}__gate_ok"/>
            ${on(step, "failed", "${step}__failed")}
            ${on(step, "end", "ttr_end")}
            <sequenceFlow id="${step}__gate_ok" sourceRef="${step}__gate" targetRef="$next"/>
            ${end("${step}__failed", "end(execution, 'step', '$step')")}
            """.trimIndent()
        }
    return """<?xml version="1.0" encoding="UTF-8"?>
<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
             xmlns:camunda="http://camunda.org/schema/1.0/bpmn" targetNamespace="http://tatrman.org/ttr-w">
  <process id="$process" isExecutable="true" camunda:historyTimeToLive="P30D">
    <startEvent id="ttr_begin"/>
    <sequenceFlow id="ttr_f_begin" sourceRef="ttr_begin" targetRef="ttr_steps"/>
    <subProcess id="ttr_steps">
      <startEvent id="ttr_start"/>
      <sequenceFlow id="ttr_f_start" sourceRef="ttr_start" targetRef="${steps.first()}"/>
$body
      ${end("ttr_end", "done(execution)")}
    </subProcess>
    <sequenceFlow id="ttr_f_finish" sourceRef="ttr_steps" targetRef="ttr_finish"/>
    <endEvent id="ttr_finish"/>
    <boundaryEvent id="ttr_expired" attachedToRef="ttr_steps" cancelActivity="true">
      <timerEventDefinition id="ttr_timer" camunda:exclusive="false"><timeDuration xsi:type="tFormalExpression">${'$'}{ttr_deadline}</timeDuration></timerEventDefinition>
    </boundaryEvent>
    <sequenceFlow id="ttr_f_too_late" sourceRef="ttr_expired" targetRef="ttr_too_late"/>
    ${end("ttr_too_late", "end(execution, 'deadline', '')")}
  </process>
</definitions>
"""
}

private fun service(step: String) =
    "<serviceTask id=\"$step\" camunda:asyncBefore=\"true\" camunda:delegateExpression=\"\${ttrStep}\"/>"

private fun call(step: String) =
    "<callActivity id=\"$step\" calledElement=\"\${ttrRuns.called(execution)}\" " +
        "camunda:variableMappingDelegateExpression=\"\${ttrRound}\"><extensionElements>" +
        "<camunda:in businessKey=\"\${execution.processBusinessKey}\"/></extensionElements></callActivity>"

private fun on(
    step: String,
    outcome: String,
    target: String,
) = "<sequenceFlow id=\"${step}__gate_$outcome\" sourceRef=\"${step}__gate\" targetRef=\"$target\">" +
    "<conditionExpression xsi:type=\"tFormalExpression\">\${ttr_${step}_outcome == '$outcome'}</conditionExpression>" +
    "</sequenceFlow>"

private fun end(
    id: String,
    call: String,
) = "<endEvent id=\"$id\"><extensionElements><camunda:executionListener event=\"start\" " +
    "expression=\"\${ttrRuns.$call}\"/></extensionElements></endEvent>"
