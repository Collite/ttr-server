// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.TestRealm
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.sql.ResultSet
import java.time.Duration
import java.util.UUID

const val PROCESS_KEY = "wf_demo_orders_release_order_0a1b2c3d4e5f"
const val WORKFLOW = "demo.orders.release_order"

/** One workflow whose steps are what the spec says; a step runs its lambda, or answers at once. */
class StandIns(
    private val steps: Map<String, Step>,
    deadline: Duration = Duration.ofMinutes(2),
) : Workflows {
    private val workflow = Workflow(WORKFLOW, PROCESS_KEY, bpmn(PROCESS_KEY, steps.keys.toList()), deadline)

    override fun all() = listOf(workflow)

    override fun step(
        processKey: String,
        activity: String,
    ) = steps[activity].takeIf { processKey == PROCESS_KEY }
}

fun read(perform: (StepCall) -> StepAnswer = { StepAnswer.Done() }) = Step("query", write = false, perform = perform)

fun write(
    retryable: Boolean = false,
    perform: (StepCall) -> StepAnswer = { StepAnswer.Done() },
) = Step("procedure", write = true, retryable = retryable, operation = "demo.orders.release", perform = perform)

/** The service's own classes on the specs' PostgreSQL, with a clean ledger and an empty engine. */
class WorkflowRig(
    val workflows: Workflows,
    replica: String = "replica-0",
    threads: Int = 4,
) : AutoCloseable {
    val db = LedgerTestDb.ready().getDataSource()
    val engine = WorkflowEngine(LedgerTestDb.config, db, workflows, WorkflowConfig(replica, threads = threads))
    val runs = WorkflowRuns(workflows, engine, db, Duration.ofMinutes(2))

    fun request(
        id: String,
        order: Int = 1,
    ): UUID = runs.request(CALLER, RunRequest(WORKFLOW, key = key(order), requestId = id)).id

    fun result(run: UUID): JsonObject? = runs.read(CALLER, run.toString()).result

    fun sealed(
        run: UUID,
        within: Duration = Duration.ofSeconds(20),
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

    /** Moves the run's deadline into the past; the engine's timer still stands where it was. */
    fun expire(run: UUID) =
        execute("UPDATE automation.runs SET deadline = clock_timestamp() - interval '1 second' WHERE id = ?", run)

    override fun close() = engine.close()

    companion object {
        /** A client's own token, unsigned here: only the routes verify it. */
        val CALLER: Caller by lazy { TestRealm().use { requireNotNull(Caller.of(it.service("demo-client"))) } }

        fun key(order: Int) = JsonObject(mapOf("order" to JsonPrimitive(order)))

        /** Nothing of an earlier spec is left in the ledger or in the engine. */
        fun reset() {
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
): String {
    val body =
        steps.withIndex().joinToString("\n") { (i, step) ->
            val next = steps.getOrNull(i + 1) ?: "done"
            """
            <serviceTask id="$step" camunda:asyncBefore="true" camunda:delegateExpression="${'$'}{ttrStep}"/>
            <sequenceFlow id="${step}__gate_in" sourceRef="$step" targetRef="${step}__gate"/>
            <exclusiveGateway id="${step}__gate" default="${step}__gate_ok"/>
            ${on(step, "failed", "${step}__failed")}
            ${on(step, "end", "done")}
            <sequenceFlow id="${step}__gate_ok" sourceRef="${step}__gate" targetRef="$next"/>
            ${end("${step}__failed", "end(execution, 'step', '$step')")}
            """.trimIndent()
        }
    return """<?xml version="1.0" encoding="UTF-8"?>
<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
             xmlns:camunda="http://camunda.org/schema/1.0/bpmn" targetNamespace="http://tatrman.org/ttr-w">
  <process id="$process" isExecutable="true" camunda:historyTimeToLive="P30D">
    <startEvent id="begin"/>
    <sequenceFlow id="g1" sourceRef="begin" targetRef="ttr_steps"/>
    <subProcess id="ttr_steps">
      <startEvent id="start"/>
      <sequenceFlow id="f_start" sourceRef="start" targetRef="${steps.first()}"/>
$body
      ${end("done", "done(execution)")}
    </subProcess>
    <sequenceFlow id="g2" sourceRef="ttr_steps" targetRef="finish"/>
    <endEvent id="finish"/>
    <boundaryEvent id="expired" attachedToRef="ttr_steps" cancelActivity="true">
      <timerEventDefinition id="deadline_timer" camunda:exclusive="false"><timeDuration xsi:type="tFormalExpression">${'$'}{ttr_deadline}</timeDuration></timerEventDefinition>
    </boundaryEvent>
    <sequenceFlow id="g3" sourceRef="expired" targetRef="too_late"/>
    ${end("too_late", "end(execution, 'deadline', '')")}
  </process>
</definitions>
"""
}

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
