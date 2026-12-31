// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.automation.toldAsLackOfMemory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.Bundles
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.journal.query
import org.tatrman.automation.ledger.RUN_KIND_CHECK
import org.tatrman.automation.staging.StagingStore
import java.sql.Connection
import java.util.UUID

/** Carries out one step. What it throws is no answer: the step is entered again. */
fun interface Performer {
    /** [place] is the workflow the step belongs to, and where that one stands in the run. */
    fun perform(
        place: Place,
        step: WorkflowStep,
        call: StepCall,
    ): StepAnswer
}

/** Who carries out the steps of a workflow. */
interface Performers {
    /** These, for the workflows of [bundle]. */
    fun within(bundle: Bundle): Performers = this

    /**
     * What [step] of [run] evaluates, known before it is entered; null when it decides nothing. Asked in a transaction of
     * the engine. [piece] is the workflow it belongs to.
     */
    fun evaluates(
        run: UUID,
        piece: LoadedPiece,
        step: WorkflowStep,
    ): Evaluated? = null

    /** Where the sets are that the steps of a run answered; null when no step answers one. */
    val sets: StagingStore? get() = null

    /** Whether a step of a [kind][WorkflowStep.kind] counts its sends itself. */
    fun counts(kind: String): Boolean = false

    /** For the steps of a [kind][WorkflowStep.kind]. */
    fun of(kind: String): Performer

    /**
     * What is missing to carry out this one step; null when nothing is. Asked before a run is started, also for a `do`
     * and for a `return` or `fail`. [piece] is the workflow it belongs to: what a step reads is said at another step.
     */
    fun lacks(
        piece: LoadedPiece,
        step: WorkflowStep,
    ): String?

    /** The most rounds that a loop may bring its run to when it begins. */
    val maxRounds: Int get() = WorkflowConfig.MAX_ROUNDS

    /** Calls a procedure that no model names, as [asked] of the raw route. */
    fun raw(
        asked: JsonObject,
        call: StepCall,
    ): StepAnswer = StepAnswer.Failed("a raw call cannot be made here", FailureCode.OWN)
}

/** For the kinds that nothing carries out yet. */
object NotBuilt : Performers {
    override fun of(kind: String) = Performer { _, _, _ -> StepAnswer.Failed(notYet(kind), FailureCode.OWN) }

    override fun lacks(
        piece: LoadedPiece,
        step: WorkflowStep,
    ) = notYet(step.kind)

    private fun notYet(kind: String) = "a step of the kind $kind cannot be performed yet"
}

/** The workflows of the served bundle, and the steps of the bundle each run is pinned to. */
class ServedWorkflows(
    private val bundles: Bundles,
    private val performers: Performers,
    /** For the runs of a check, which a golden case answers: they reach nothing outside. */
    private val checking: Performers = NotBuilt,
) : Workflows {
    /** What a run is performed from. */
    private class Pinned(
        val bundle: Bundle,
        val performers: Performers,
    )

    /** With the service's own processes, which are there before any bundle is. */
    override fun all(): List<Workflow> =
        listOf(SingleRecipe.workflow(null), DirectProcess.workflow(null)) + bundles.served?.workflows().orEmpty()

    /** Nobody asks for it by its name: a recipe is asked for by its own. */
    override fun named(name: String): Workflow? = bundles.served?.workflows()?.firstOrNull { it.name == name }

    override fun step(
        run: UUID,
        processKey: String,
        activity: String,
    ): Step? {
        val direct = if (processKey == DirectProcess.PROCESS) direct(run) else null
        // It is of no bundle, and is pinned to none.
        direct?.raw?.let { return if (activity == DirectProcess.STEP) raw(it) else null }
        val pinned = pinned(run)
        val bundle = pinned.bundle
        val (piece, step) =
            when {
                direct != null -> call(bundle, direct, activity)
                processKey == SingleRecipe.PROCESS -> recipe(run, bundle, activity)
                else -> bundle.stepAt(processKey, activity)
            } ?: return null
        val bound = pinned.performers.within(bundle)
        val performer = bound.of(step.kind)
        // The load refuses a call that does not say it; should one come here, it is not repeated.
        val write = step.writes ?: (step.kind == WorkflowStep.CALL)
        return Step(
            kind = step.kind,
            write = write,
            retryable = !write || step.retryable == true,
            operation = step.operation,
            counted = bound.counts(step.kind),
            evaluates = bound.evaluates(run, piece, step),
            awaitsApproval = write && step.needsApproval,
            name = step.name,
        ) { performer.perform(place(run, pinned, piece, it.path), step, it) }
    }

    override fun end(
        run: UUID,
        processKey: String,
        event: String,
        path: String,
    ): WorkflowEnd? {
        // A direct call returns nothing.
        if (processKey == DirectProcess.PROCESS) return null
        val pinned = pinned(run)
        val (piece, end) =
            pinned.bundle.pieces.values.firstNotNullOfOrNull { piece ->
                piece.endAt(processKey, event)?.let { piece to it }
            } ?: return null
        if (end.kind != WorkflowStep.RETURN) return WorkflowEnd.Fail(end.message.orEmpty())
        val place = place(run, pinned, piece, path)
        return WorkflowEnd.Return { c -> returned(c, run, place, end, path) }
    }

    /** When the memory runs out here, that is the end's failure: no step is performed that could have it. */
    private fun returned(
        c: Connection,
        run: UUID,
        place: Place,
        end: WorkflowStep,
        path: String,
    ): JsonObject =
        try {
            Returns.of(c, run, place, end)
        } catch (e: Throwable) {
            if (!e.toldAsLackOfMemory()) throw e
            log.error("run {}: the memory ran out in the return {}", run, path, e)
            throw ValueException(FailureTexts.OUT_OF_MEMORY, FailureCode.OWN)
        }

    override fun given(
        run: UUID,
        path: String,
    ): JsonObject {
        val inside = place(run, pinned(run), null, "$path/")
        val given = RunValues.given(EngineInternals.connection(), run, checkNotNull(inside.caller))
        return buildJsonObject {
            put("inputs", given.inputs)
            if (given.unread.isNotEmpty()) put("unread", given.unread)
        }
    }

    override fun item(
        run: UUID,
        path: String,
    ): RoundItem {
        val inside = place(run, pinned(run), null, "$path/")
        val item = RunValues.item(EngineInternals.connection(), run, inside)
        val named = Loops.named(checkNotNull(inside.round).loop)
        return RoundItem(
            buildJsonObject {
                put("item", item.inputs)
                if (item.unread.isNotEmpty()) put("unread", item.unread)
            },
            JsonObject(item.inputs.filterKeys { it in named }),
            whole = item.unread.isEmpty(),
        )
    }

    override fun rounds(
        run: UUID,
        processKey: String,
        activity: String,
        path: String,
    ): Int {
        val pinned = pinned(run)
        val (piece, loop) =
            checkNotNull(pinned.bundle.stepAt(processKey, activity)) { "process $processKey has no loop at $activity" }
        val place = place(run, pinned, piece, path)
        val most = pinned.performers.within(pinned.bundle).maxRounds
        return Loops.rounds(EngineInternals.connection(), run, place, loop, most)
    }

    /** Of the step or the end at [path] of [piece]; that one need not be of the bundle when it is the run's own. */
    private fun place(
        run: UUID,
        pinned: Pinned,
        piece: LoadedPiece?,
        path: String,
    ): Place {
        val sets = pinned.performers.sets
        if ('/' !in path) return Place(checkNotNull(piece), sets)
        val root =
            EngineInternals
                .connection()
                .query("SELECT workflow FROM automation.runs WHERE id = ?", run) { it.getString(1) }
                .single()
        return Place.of(pinned.bundle, root, path, sets)
    }

    override fun called(
        run: UUID,
        processKey: String,
        activity: String,
    ): String? =
        pinned(run)
            .bundle
            .stepAt(processKey, activity)
            ?.second
            ?.workflow
            ?.processKey

    /** What the row of a direct call says of it. */
    private class Direct(
        val name: String,
        val args: JsonObject,
        /** The body of a raw call; null for one of a modeled operation. */
        val raw: JsonObject?,
    )

    private fun direct(run: UUID): Direct =
        EngineInternals
            .connection()
            .query("SELECT recipe, key::text, raw_call::text FROM automation.runs WHERE id = ?", run) { row ->
                Direct(row.getString(1), json(row.getString(2)), row.getString(3)?.let(::json))
            }.single()

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun raw(asked: JsonObject) =
        Step(
            kind = WorkflowStep.CALL,
            write = true,
            retryable = RawRequest.stored(asked).idempotency != null,
            counted = true,
        ) { performers.raw(asked, it) }

    private fun call(
        bundle: Bundle,
        direct: Direct,
        activity: String,
    ): Pair<LoadedPiece, WorkflowStep>? {
        val operation = checkNotNull(bundle.operation(direct.name)) { "the bundle has no operation ${direct.name}" }
        val piece = DirectProcess.of(bundle, direct.name, operation, direct.args)
        return piece.stepAt(DirectProcess.PROCESS, activity)?.let { piece to it }
    }

    /** The one step of a run of a single recipe; the run's row says which recipe, and whether it has a key. */
    private fun recipe(
        run: UUID,
        bundle: Bundle,
        activity: String,
    ): Pair<LoadedPiece, WorkflowStep>? {
        val (name, keyed) =
            EngineInternals
                .connection()
                .query("SELECT recipe, key <> '{}'::jsonb FROM automation.runs WHERE id = ?", run) {
                    it.getString(1) to it.getBoolean(2)
                }.single()
        val recipe = checkNotNull(bundle.pieces[name]) { "the bundle ${bundle.id} has no recipe $name" }
        val piece = SingleRecipe.of(recipe, keyed)
        return piece.stepAt(SingleRecipe.PROCESS, activity)?.let { piece to it }
    }

    /** Read on the engine's connection: the run's row may not have been committed yet. */
    private fun pinned(run: UUID): Pinned {
        val (id, kind) =
            EngineInternals
                .connection()
                .query("SELECT bundle_id, kind FROM automation.runs WHERE id = ?", run) {
                    it.getString(1) to it.getString(2)
                }.single()
        checkNotNull(id) { "the run $run is pinned to no bundle" }
        val bundle = checkNotNull(bundles.bundle(id)) { "the bundle $id has no stored files" }
        return Pinned(bundle, if (kind == RUN_KIND_CHECK) checking else performers)
    }

    private fun Bundle.stepAt(
        processKey: String,
        activity: String,
    ): Pair<LoadedPiece, WorkflowStep>? =
        pieces.values.firstNotNullOfOrNull { piece -> piece.stepAt(processKey, activity)?.let { piece to it } }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(ServedWorkflows::class.java)
    }
}

/** What the engine is given of a bundle. */
fun Bundle.workflows(): List<Workflow> = pieces.values.mapNotNull { it.workflow(id) }

/** Null for a piece that is no workflow. */
internal fun LoadedPiece.workflow(bundle: String): Workflow? {
    val file = bpmn ?: return null
    val key = manifest.workflow?.bpmn?.processKey ?: return null
    return Workflow(name, key, file, bundle = bundle)
}
