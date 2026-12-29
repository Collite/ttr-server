// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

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
import org.tatrman.automation.delivery.Sealing
import org.tatrman.automation.journal.Entry
import org.tatrman.automation.journal.Journal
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
        val answer =
            internals.hold(job) {
                // Before the entry: a step that waits for its turn has no row, and none of its time is used.
                val path = pathOf(execution, name)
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
                            { bytes -> turn?.sized(bytes) },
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
                    runCatching { journal.broke(run, path, e, lost) }.exceptionOrNull()?.let(e::addSuppressed)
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
                error.addSuppressed(e)
                throw error
            }
        val end = answered?.outcome ?: "left to another entry"
        log.error("run {}: the memory ran out in the step {}, whose outcome is {}", run, path, end, error)
        return answered
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(TtrStep::class.java)
    }
}

/**
 * `${ttrRuns}` in the BPMN: the ends of a workflow, and the process a `do` runs. The normal end of a called process
 * ends no run; any other end does, because nothing in the caller can take a failure up yet.
 */
class TtrRuns(
    private val workflows: Workflows,
    private val sealing: Sealing,
) {
    fun done(execution: DelegateExecution) {
        if (callerOf(execution) != null) return
        val end = endOf(execution) as? WorkflowEnd.Return
        sealing.seal(runOf(execution), null, execution.currentActivityId, returned = end?.values)
    }

    fun end(
        execution: DelegateExecution,
        kind: String,
        step: String,
    ) = sealing.seal(
        runOf(execution),
        kind,
        step.ifEmpty { null }?.let { pathOf(execution, it) },
        message = if (kind == "fail") (endOf(execution) as? WorkflowEnd.Fail)?.message else null,
    )

    private fun endOf(execution: DelegateExecution): WorkflowEnd? =
        workflows.end(runOf(execution), processOf(execution), execution.currentActivityId)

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
 * `${ttrRound}` in the BPMN: what a called process is given. Its file has a deadline timer of its own, which must not
 * fire together with the run's: which of the two sealed the run would be chance.
 */
internal class TtrRound(
    private val sealing: Sealing,
) : DelegateVariableMapping {
    override fun mapInputVariables(
        execution: DelegateExecution,
        variables: VariableMap,
    ) {
        variables["ttr_deadline"] = (sealing.rest(runOf(execution)) + MARGIN).toString()
    }

    override fun mapOutputVariables(
        execution: DelegateExecution,
        called: VariableScope,
    ) {
        // A round of a loop has no outcome of its own here: the task after the loop takes them all from the journal.
        if (execution.hasVariable(ROUND)) return
        // Whatever ends the called workflow in another way than its normal end has ended the run as well.
        execution.setVariable("ttr_${execution.currentActivityId}_outcome", "ok")
    }

    private companion object {
        val MARGIN: Duration = Duration.ofSeconds(60)

        /** The engine's own variable, on every round and on nothing the round calls. */
        const val ROUND = "loopCounter"
    }
}
