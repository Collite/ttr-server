// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.cibseven.bpm.engine.delegate.DelegateExecution
import org.cibseven.bpm.engine.delegate.JavaDelegate
import org.cibseven.bpm.engine.impl.context.Context
import org.cibseven.bpm.engine.impl.persistence.entity.ExecutionEntity
import org.tatrman.automation.delivery.Sealing
import org.tatrman.automation.journal.Entry
import org.tatrman.automation.journal.Journal
import java.util.UUID

/** The run an execution belongs to: every process of a run carries the run's id as its business key. */
private fun runOf(execution: DelegateExecution): UUID = UUID.fromString(execution.processBusinessKey)

/** `${ttrStep}` in the BPMN: the one delegate behind every step; the activity's id is the step's name. */
internal class TtrStep(
    private val workflows: Workflows,
    private val journal: Journal,
    private val internals: EngineInternals,
) : JavaDelegate {
    override fun execute(execution: DelegateExecution) {
        val name = execution.currentActivityId
        // Not cut out of the definition's id: with a long key that id carries no key.
        val process = (execution as ExecutionEntity).processDefinition.key
        val step = checkNotNull(workflows.step(process, name)) { "process $process has no step $name" }
        val outcome =
            internals.hold(Context.getCommandContext().currentJob?.id) {
                perform(runOf(execution), name, step, execution.processInstanceId)
            }
        execution.setVariable("ttr_${name}_outcome", outcome)
    }

    private fun perform(
        run: UUID,
        path: String,
        step: Step,
        instance: String,
    ): String =
        when (val entry = journal.enter(run, path, step, instance)) {
            is Entry.Answered -> entry.outcome
            is Entry.Perform ->
                try {
                    val answer = step.perform(StepCall(run, path, entry.attempt))
                    journal.finish(run, path, step, entry.attempt, answer)
                } catch (e: Exception) {
                    runCatching { journal.broke(run, path, e) }.exceptionOrNull()?.let(e::addSuppressed)
                    throw e
                }
        }
}

/** `${ttrRuns}` in the BPMN: the ends of a workflow. */
class TtrRuns(
    private val sealing: Sealing,
) {
    fun done(execution: DelegateExecution) = sealing.seal(runOf(execution), null, null)

    fun end(
        execution: DelegateExecution,
        kind: String,
        step: String,
    ) = sealing.seal(runOf(execution), kind, step.ifEmpty { null })
}
