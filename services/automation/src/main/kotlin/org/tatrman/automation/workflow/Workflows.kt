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
class StepCall(
    val run: UUID,
    val path: String,
    val attempt: Int,
    /** Of a step that [evaluates][Step.evaluates]: it may be large, and has this process's one place for such a one. */
    val large: Boolean = false,
    /** Of a step that [evaluates][Step.evaluates]: told the bytes of what it has read, null when they are not known. */
    val sized: (bytes: Long, all: Boolean) -> Unit = { _, _ -> },
    /** What the ledger keeps of the sends that leave with this key; for a step that is [counted][Step.counted]. */
    val sends: (key: String?) -> Counting = { error("this step's sends are not counted") },
)

/** A step's answer. A step that throws has no answer: the engine enters it again. */
sealed interface StepAnswer {
    /** What the step's entry of the protocol says beside its outcome. */
    val evaluation: JsonObject?

    data class Done(
        val output: JsonObject? = null,
        override val evaluation: JsonObject? = null,
        /** Of a `decide`. */
        val verdicts: Verdicts? = null,
    ) : StepAnswer

    /** The caller reads the message only when its [code] says that it is this service's own ([FailureTexts]). */
    data class Failed(
        val message: String,
        val code: FailureCode,
        override val evaluation: JsonObject? = null,
        /** The `kind` of the run's failure, where it is another than `step`. */
        val kind: String? = null,
        /** Of a `decide` that refused every candidate. */
        val verdicts: Verdicts? = null,
    ) : StepAnswer

    /**
     * A write reached its end with an [effect]. With a [failure] the step fails nevertheless. [own] is the number of the last
     * send of the entry that answers, when it can speak only of its own sends; null when the target said what became of the
     * write, whoever sent it.
     */
    data class Wrote(
        val effect: String,
        val detail: JsonObject = JsonObject(emptyMap()),
        val output: JsonObject? = null,
        val failure: Failed? = null,
        override val evaluation: JsonObject? = null,
        val own: Int? = null,
    ) : StepAnswer

    /** A write that a person has to approve: it is not sent, and its workflow ends here. [values] are what it would be sent with. */
    data class NeedsApproval(
        val values: JsonObject,
        override val evaluation: JsonObject? = null,
    ) : StepAnswer

    /** Nothing of a write was started: the step fails, and there is no effect. [own] as at [Wrote], [code] as at [Failed]. */
    data class NotSent(
        val message: String,
        val code: FailureCode,
        override val evaluation: JsonObject? = null,
        val own: Int? = null,
    ) : StepAnswer

    /** The ledger has given the step its end meanwhile, by the run's seal or the gate; nothing is left to write. */
    data class Settled(
        val outcome: String,
    ) : StepAnswer {
        override val evaluation: JsonObject? get() = null
    }
}

/** What is kept of a round's row: [record], for the protocol, has all of it, and [named] what the steps of the round name. */
class RoundItem(
    val record: JsonObject,
    val named: JsonObject,
    /** Whether every column could be read. */
    val whole: Boolean = true,
)

/** What the text says of an end: the `return` or the `fail` behind it. */
sealed interface WorkflowEnd {
    data class Fail(
        val message: String,
    ) : WorkflowEnd

    /** [values] reads them on the connection it is given: at the run's own end that is the one which seals the run. */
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
    /** The step counts each of its sends before it leaves. Otherwise every entry into it counts as one. */
    val counted: Boolean = false,
    /** For a decision and an expression over whole sets, which may be too large to be made beside another one. */
    val evaluates: Evaluated? = null,
    /** A write that a person has to approve. Nothing of it leaves, in a dry run or in any other. */
    val awaitsApproval: Boolean = false,
    /** The step's name where its activity has another id, as the task after a loop has. */
    val name: String? = null,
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
        /** Where the end stands in the run: `answer/ttr_return_1` is an end of the workflow that the step `answer` runs. */
        path: String,
    ): WorkflowEnd? = null

    /** For the protocol: what the step at [path] gives the workflow it runs. */
    fun given(
        run: UUID,
        path: String,
    ): JsonObject = JsonObject(emptyMap())

    /** The row of a loop's set that the round at [path] has. */
    fun item(
        run: UUID,
        path: String,
    ): RoundItem = RoundItem(JsonObject(emptyMap()), JsonObject(emptyMap()))

    /**
     * How many rounds the loop behind an activity has, which stands at [path] in the run. The engine asks before each round,
     * and the answer stays the same.
     */
    fun rounds(
        run: UUID,
        processKey: String,
        activity: String,
        path: String,
    ): Int = 0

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
