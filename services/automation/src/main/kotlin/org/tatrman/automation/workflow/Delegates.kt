// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.automation.EndOfMemory
import kotlinx.serialization.json.JsonPrimitive
import org.cibseven.bpm.engine.OptimisticLockingException
import org.cibseven.bpm.engine.delegate.DelegateExecution
import org.cibseven.bpm.engine.delegate.DelegateVariableMapping
import org.cibseven.bpm.engine.delegate.JavaDelegate
import org.cibseven.bpm.engine.delegate.VariableScope
import org.cibseven.bpm.engine.impl.context.Context
import org.cibseven.bpm.engine.impl.persistence.entity.ExecutionEntity
import org.cibseven.bpm.engine.variable.VariableMap
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.tatrman.automation.byLackOfMemory
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.databaseError
import org.tatrman.automation.delivery.Sealing
import org.tatrman.automation.journal.CalledEnd
import org.tatrman.automation.journal.CalledRows
import org.tatrman.automation.journal.Entry
import org.tatrman.automation.journal.Journal
import org.tatrman.automation.sqlState
import java.time.Duration
import java.util.UUID

/** The run an execution belongs to: every process of a run carries the run's id as its business key. */
private fun runOf(execution: DelegateExecution): UUID = UUID.fromString(execution.processBusinessKey)

/** Not cut out of the definition's id: with a long key that id carries no key. */
private fun processOf(execution: DelegateExecution): String = (execution as ExecutionEntity).processDefinition.key

/** The activity that called this process; null in the run's own process. */
private fun callerOf(execution: DelegateExecution): ExecutionEntity? =
    (execution as ExecutionEntity).processInstance.superExecution

/** Where a step stands in its run: `fetch/write` is the step `write` of the workflow that the step `fetch` runs. */
private fun pathOf(
    execution: DelegateExecution,
    step: String,
): String =
    generateSequence(callerOf(execution), ::callerOf)
        .fold(step) { path, caller -> "${caller.currentActivityId}/$path" }

/** `${ttrStep}` in the BPMN: the one delegate behind every step; the activity's id is the step's name. */
internal class TtrStep(
    private val workflows: Workflows,
    private val journal: Journal,
    private val internals: EngineInternals,
    private val place: LargePlace,
) : JavaDelegate {
    override fun execute(execution: DelegateExecution) {
        val name = execution.currentActivityId
        val process = processOf(execution)
        val run = runOf(execution)
        val step = checkNotNull(workflows.step(run, process, name)) { "process $process has no step $name" }
        val job = Context.getCommandContext().currentJob?.id
        val path = pathOf(execution, name)
        val answer =
            try {
                internals.hold(job) {
                    // Before the entry: a step that waits for its turn has no row, and none of its time is used.
                    val turn =
                        step.evaluates?.let {
                            // A run that has ended meanwhile is told so now, and not when its turn comes.
                            place.enter(
                                checkNotNull(job) { "a decision without a job" },
                                run,
                                it,
                            ) { journal.isOver(run, path) }
                        }
                    try {
                        perform(run, path, step, execution.processInstanceId, turn)
                    } finally {
                        turn?.end()
                    }
                }
            } catch (e: Exception) {
                // The engine reports every failure; the database's code stands only here.
                if (e.sqlState() != null) log.warn("run {}: the step {} broke{}", run, path, e.databaseError())
                throw e
            }
                ?: throw OptimisticLockingException(
                    "another entry into the step $name of the run $run sent last, and ends it",
                )
        execution.setVariable("ttr_${name}_outcome", answer.outcome)
        // Always there, or the gateway's condition could not be read; empty when no branch was taken.
        if (step.kind in WorkflowStep.BRANCHING) {
            val branch = answer.output?.get(ValuePerformers.BRANCH) as? JsonPrimitive
            execution.setVariable("ttr_${name}_branch", branch?.content.orEmpty())
        }
    }

    private fun perform(
        run: UUID,
        path: String,
        step: Step,
        instance: String,
        turn: LargePlace.Turn?,
    ): Entry.Answered? =
        when (val entry = journal.enter(run, path, step, instance)) {
            is Entry.Answered -> entry
            is Entry.Perform -> {
                // What was over stays over, so this is never seen; without it a large one could go beside another.
                check(turn?.over != true) { "the step $path was over, and is to be performed" }
                var sends: Journal.EntrySends? = null
                var came = false
                try {
                    val call =
                        StepCall(
                            run,
                            path,
                            entry.attempt,
                            turn?.large == true,
                            { bytes, all -> turn?.sized(bytes, all) },
                        ) { key ->
                            journal.sends(run, path, step, key).also { sends = it }
                        }
                    val answer = step.perform(call)
                    came = true
                    val outcome = journal.finish(run, path, step, entry.attempt, answer)
                    outcome?.let { Entry.Answered(it, (answer as? StepAnswer.Done)?.output) }
                } catch (e: OutOfMemoryError) {
                    outOfMemory(run, path, step, entry.attempt, sends, came, e)
                } catch (e: Exception) {
                    if (e.byLackOfMemory()) return outOfMemory(run, path, step, entry.attempt, sends, came, e)
                    val lost = lost(step, entry.attempt, sends)
                    runCatching { journal.broke(run, path, e, lost) }.exceptionOrNull()?.let {
                        EndOfMemory.tell(it)
                        e.addSuppressed(it)
                    }
                    throw e
                }
            }
        }

    /** The send whose answer is lost with the entry. A step that does not count its sends has made one with its entry. */
    private fun lost(
        step: Step,
        attempt: Int,
        sends: Journal.EntrySends?,
    ): Int? = if (step.counted) sends?.open else attempt

    /**
     * The step has failed, or keeps the end that it has already, and the engine does not enter it again. When there is no
     * memory for that either, [error] goes to the engine as any other does. [came]: the entry had its answer.
     */
    private fun outOfMemory(
        run: UUID,
        path: String,
        step: Step,
        attempt: Int,
        sends: Journal.EntrySends?,
        came: Boolean,
        error: Throwable,
    ): Entry.Answered? {
        val answered =
            try {
                val own = sends?.last ?: attempt
                journal.outOfMemory(run, path, step, attempt, own, lost(step, attempt, sends), came)
            } catch (e: Throwable) {
                EndOfMemory.tell(error)
                error.addSuppressed(e)
                throw error
            }
        // After the journal: the process ends by it.
        EndOfMemory.tell(error)
        val end = answered?.outcome ?: "left to another entry"
        log.error("run {}: the memory ran out in the step {}, whose outcome is {}", run, path, end, error)
        return answered
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(TtrStep::class.java)
    }
}

/** The engine's own variable, on every round of a loop and on nothing the round calls. */
private const val ROUND = "loopCounter"

/**
 * `${ttrRuns}` in the BPMN: the ends of a workflow, and the process a `do` runs. An end of the run's own process seals the
 * run. One of a called process ends the `do` that runs it, and the caller goes on by that; only the deadline seals the
 * run from there, as nothing goes on after it.
 */
class TtrRuns(
    private val workflows: Workflows,
    private val sealing: Sealing,
    private val rows: CalledRows,
) {
    fun done(execution: DelegateExecution) {
        val caller = callerOf(execution)
        if (caller == null) {
            val end = endOf(execution) as? WorkflowEnd.Return
            sealing.seal(runOf(execution), null, execution.currentActivityId, returned = end?.values)
            return
        }
        if (caller.hasVariable(ROUND)) return
        endCalled(execution, caller) {
            when (val end = endOf(execution)) {
                is WorkflowEnd.Return -> returned(execution, end)
                else -> CalledEnd.Plain
            }
        }
    }

    fun end(
        execution: DelegateExecution,
        kind: String,
        step: String,
    ) {
        val at = step.ifEmpty { null }?.let { pathOf(execution, it) }
        val caller = callerOf(execution)?.takeUnless { it.hasVariable(ROUND) }
        if (caller != null && at != null) {
            endCalled(execution, caller) { CalledEnd.Failed(at, kind, message(execution, kind)) }
        } else {
            sealing.seal(runOf(execution), kind, at, message(execution, kind))
        }
    }

    private fun message(
        execution: DelegateExecution,
        kind: String,
    ) = if (kind == "fail") (endOf(execution) as? WorkflowEnd.Fail)?.message else null

    private fun endCalled(
        execution: DelegateExecution,
        caller: ExecutionEntity,
        end: () -> CalledEnd,
    ) {
        val run = runOf(execution)
        val path = pathOf(caller, caller.currentActivityId)
        rows.end(run, path, caller.processInstanceId, end) { workflows.given(run, path) }
    }

    /** Values that cannot be returned fail the `do`. That is not thrown: the engine would come back to this end. */
    private fun returned(
        execution: DelegateExecution,
        end: WorkflowEnd.Return,
    ): CalledEnd =
        try {
            CalledEnd.Returned(end.values(EngineInternals.connection()))
        } catch (e: ValueException) {
            CalledEnd.Failed(pathOf(execution, execution.currentActivityId), "step", e.message.orEmpty(), e.code)
        }

    private fun endOf(execution: DelegateExecution): WorkflowEnd? {
        val event = execution.currentActivityId
        return workflows.end(runOf(execution), processOf(execution), event, pathOf(execution, event))
    }

    /** Evaluated in the transaction of the step before the `do`; an exception here sends the run back to that step. */
    fun called(execution: DelegateExecution): String {
        val process = processOf(execution)
        val activity = execution.currentActivityId
        return checkNotNull(workflows.called(runOf(execution), process, activity)) {
            "process $process has no workflow to run at $activity"
        }
    }
}

/**
 * `${ttrRound}` in the BPMN: what a called process is given, and what the caller takes from it. Its file has a deadline
 * timer of its own, which must not fire together with the run's: which of the two sealed the run would be chance.
 */
internal class TtrRound(
    private val sealing: Sealing,
    private val rows: CalledRows,
) : DelegateVariableMapping {
    /** An exception here sends the run back to the step before, so what cannot be read of the inputs is not asked here. */
    override fun mapInputVariables(
        execution: DelegateExecution,
        variables: VariableMap,
    ) {
        val run = runOf(execution)
        variables["ttr_deadline"] = (sealing.rest(run) + MARGIN).toString()
        if (execution.hasVariable(ROUND)) return
        rows.begin(run, pathOf(execution, execution.currentActivityId), execution.processInstanceId)
    }

    override fun mapOutputVariables(
        execution: DelegateExecution,
        called: VariableScope,
    ) {
        // A round of a loop has no outcome of its own here: the task after the loop takes them all from the journal.
        if (execution.hasVariable(ROUND)) return
        val step = execution.currentActivityId
        execution.setVariable("ttr_${step}_outcome", rows.outcome(runOf(execution), pathOf(execution, step)))
    }

    private companion object {
        val MARGIN: Duration = Duration.ofSeconds(60)
    }
}
