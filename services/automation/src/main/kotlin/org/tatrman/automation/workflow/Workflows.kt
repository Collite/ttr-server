// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonObject
import java.sql.Connection
import java.time.Duration
import java.util.UUID

/** A workflow as the engine runs it: the BPMN of one process, and the process's key. */
data class Workflow(
    val name: String,
    val processKey: String,
    val bpmn: String,
    /** How long a run may take; null takes the service's default. */
    val deadline: Duration? = null,
    /** The bundle it is from. Every run is pinned to its own: its steps are looked up there until it ends. */
    val bundle: String? = null,
)

/** One entry of a step: which run, where in it, and how often it was sent. */
data class StepCall(
    val run: UUID,
    val path: String,
    val attempt: Int,
)

/** A step's answer. A step that throws has no answer: the engine enters it again. */
sealed interface StepAnswer {
    /** What the step's entry of the protocol says beside its outcome. */
    val evaluation: JsonObject?

    data class Done(
        val output: JsonObject? = null,
        override val evaluation: JsonObject? = null,
    ) : StepAnswer

    data class Failed(
        val message: String,
        override val evaluation: JsonObject? = null,
    ) : StepAnswer
}

/** What the text says of an end: the `return` or the `fail` behind it. */
sealed interface WorkflowEnd {
    data class Fail(
        val message: String,
    ) : WorkflowEnd

    /** [values] reads them on the connection that seals the run. */
    class Return(
        val values: (Connection) -> JsonObject,
    ) : WorkflowEnd
}

/**
 * What the delegate knows about a step. [retryable]: a second send does no harm. That holds for every read; a write says
 * it of itself.
 */
class Step(
    val kind: String,
    val write: Boolean,
    val retryable: Boolean = !write,
    val operation: String? = null,
    val perform: (StepCall) -> StepAnswer,
) {
    init {
        require(write || retryable) { "a step that writes nothing can be repeated" }
    }
}

/** Where workflows and their steps come from. */
interface Workflows {
    /** Every workflow the engine must know, deployed at start. */
    fun all(): List<Workflow>

    /** The workflow a new run may be asked for by [name]; null when there is none. */
    fun named(name: String): Workflow? = all().firstOrNull { it.name == name }

    /**
     * The step behind an activity of a process, for this run; null when there is none. Called in a transaction of the
     * engine, as [called] is.
     */
    fun step(
        run: UUID,
        processKey: String,
        activity: String,
    ): Step?

    /** The end behind an end event of a process, for this run; null for an end that the text does not write. */
    fun end(
        run: UUID,
        processKey: String,
        event: String,
    ): WorkflowEnd? = null

    /**
     * The process that the `do` behind an activity runs, for this run: two runs of one file may be pinned to different
     * versions of the workflow it calls. Null when there is none.
     */
    fun called(
        run: UUID,
        processKey: String,
        activity: String,
    ): String?
}
