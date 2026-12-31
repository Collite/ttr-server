// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.journal.query
import org.tatrman.automation.runner.Door
import org.tatrman.automation.runner.DoorRead
import org.tatrman.automation.staging.StagingStore
import org.tatrman.automation.workflow.CallDefaults
import org.tatrman.automation.workflow.DecideStep
import org.tatrman.automation.workflow.Decisions
import org.tatrman.automation.workflow.EngineInternals
import org.tatrman.automation.workflow.Performer
import org.tatrman.automation.workflow.Performers
import org.tatrman.automation.workflow.ProcedureCall
import org.tatrman.automation.workflow.QueryCall
import org.tatrman.automation.workflow.ServicePerformers
import org.tatrman.automation.workflow.TypingSession
import org.tatrman.automation.workflow.Typists
import org.tatrman.automation.workflow.ValuePerformers
import org.tatrman.ttrp.cases.CaseFile
import org.tatrman.ttrp.cases.RunCase
import java.lang.ref.SoftReference
import java.sql.Connection
import java.time.Duration
import java.util.UUID

/**
 * Carries out the steps of a run of kind `check`: with the classes that perform every other run, but with a golden case
 * in the place of the door and of the LLM gateway ([CaseAnswers]). It has neither of the two, so nothing can reach them.
 */
class CasePerformers(
    private val staging: StagingStore,
    private val defaults: CallDefaults,
    private val config: ChecksConfig,
    private val rounds: Int = WorkflowConfig.MAX_ROUNDS,
    /** What the parts of one decision, and the sets that one expression reads, may hold in the heap. */
    private val maxHeldBytes: Long = Long.MAX_VALUE,
) : Performers by ValuePerformers {
    internal val files = CaseTexts()

    override val sets: StagingStore get() = staging

    override fun within(bundle: Bundle): Performers = InBundle(bundle, performers(Nobody, Nobody).within(bundle))

    private inner class InBundle(
        private val bundle: Bundle,
        /** For what is asked before a step is performed, and for the steps that ask nobody. */
        private val service: Performers,
    ) : Performers by service {
        override fun of(kind: String): Performer {
            if (kind != WorkflowStep.CALL && kind != WorkflowStep.DECIDE) return service.of(kind)
            return Performer { place, step, call ->
                val case = files.of(EngineInternals.connection(), call.run)
                val answers = CaseAnswers(case, bundle, step, call.path, place.piece.floats)
                answers.told(performers(answers, answers).within(bundle).of(kind).perform(place, step, call))
            }
        }
    }

    private fun performers(
        door: Door,
        typists: Typists,
    ) = ServicePerformers(
        QueryCall(door, setOf("$WORLD/case"), staging, Int.MAX_VALUE),
        defaults,
        // A case has a size of its own, so the service's bounds of what is read say nothing here.
        DecideStep(
            Decisions(door, Int.MAX_VALUE, config.maxCaseBytes, maxHeldBytes, typist = typists),
            staging,
            config.caseTimeout,
        ),
        ProcedureCall(door, emptyMap()),
        rounds,
        maxHeldBytes,
        typists,
    )

    /** For whoever is asked before the case is known. */
    private object Nobody : Typists(), Door {
        override suspend fun read(read: DoorRead) = error("the read ${read.island} is not performed here")

        override fun session(
            asker: String,
            path: String,
            run: UUID,
            holds: (List<Any?>) -> Unit,
            left: () -> Duration,
        ): TypingSession = error("the step $path is not performed here")
    }

    companion object {
        /** The world of a check. It is no name of a model's language, so no route and no other run can have it. */
        const val WORLD = "<check>"
    }
}

/** Where a case stands: in the file at [path] of a bundle. */
internal class CasePlace(
    val bundle: String,
    val path: String,
    val sha256: String,
    val case: String,
)

/** The cases of the runs under way. A file is read once for all its cases, and given up when the memory is short. */
internal class CaseTexts {
    private val files = LinkedHashMap<String, SoftReference<CaseFile.Runs>>()

    /** The case that [run] is a run of, on the connection [c] of its step. */
    fun of(
        c: Connection,
        run: UUID,
    ): RunCase =
        of(
            c,
            c
                .query(
                    "SELECT k.bundle_id, i.file, i.sha256, i.case_name FROM automation.check_items i " +
                        "JOIN automation.checks k ON k.id = i.check_id WHERE i.run_id = ?",
                    run,
                ) { CasePlace(it.getString(1), it.getString(2), it.getString(3), it.getString(4)) }
                .single(),
        )

    fun of(
        c: Connection,
        at: CasePlace,
    ): RunCase {
        val file = kept(at.sha256) ?: keep(at.sha256, read(c, at))
        return file.cases.single { it.name == at.case }
    }

    @Synchronized
    private fun kept(sha256: String): CaseFile.Runs? = files[sha256]?.get()

    @Synchronized
    private fun keep(
        sha256: String,
        file: CaseFile.Runs,
    ): CaseFile.Runs {
        files[sha256] = SoftReference(file)
        while (files.size > MOST) files.remove(files.keys.first())
        return file
    }

    private fun read(
        c: Connection,
        at: CasePlace,
    ): CaseFile.Runs {
        val text =
            c
                .query(
                    "SELECT content FROM automation.bundle_files WHERE bundle_id = ? AND path = ?",
                    at.bundle,
                    at.path,
                ) { it.getBytes(1) }
                .single()
        return CaseFile.parse(text.toString(Charsets.UTF_8)) as CaseFile.Runs
    }

    private companion object {
        const val MOST = 8
    }
}
