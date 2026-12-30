// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.serialization.json.JsonObject
import org.cibseven.bpm.engine.impl.context.Context
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.RunIdentity
import org.tatrman.automation.identity.TokenKind
import java.sql.Connection
import java.sql.ResultSet
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

/** What a step hands on to its decision. */
class DecideStepSpec :
    StringSpec({
        beforeEach {
            val row =
                mockk<ResultSet>(relaxed = true) {
                    every { next() } returnsMany listOf(true, false, true, false)
                    every { getObject(1, OffsetDateTime::class.java) } returns
                        OffsetDateTime.parse("2026-01-02T03:04:05Z")
                    every { getLong(2) } returns 60_000
                }
            val connection =
                mockk<Connection> {
                    every { prepareStatement(any()) } returns
                        mockk(relaxed = true) { every { executeQuery() } returns row }
                }
            Context.setCommandContext(
                mockk(relaxed = true) { every { dbSqlSession.sqlSession.connection } returns connection },
            )
            mockkObject(RunScopes)
            every { RunScopes.read(any(), any(), any()) } returns mockk()
        }
        afterEach {
            unmockkObject(RunScopes)
            Context.removeCommandContext()
        }

        "a decision is told whether it is large, and what it holds is told to who asked" {
            val bundle = WorkflowBundles.load(WorkflowBundles.compiledNow())
            val (piece, step) =
                bundle.pieces.values.firstNotNullOf { piece ->
                    piece.steps.firstOrNull { it.kind == WorkflowStep.DECIDE && it.key.isNullOrEmpty() }?.let {
                        piece to
                            it
                    }
                }
            for (large in listOf(true, false)) {
                val asked = mutableListOf<Boolean>()
                val sizes = mutableListOf<Long>()
                val decisions =
                    mockk<Decisions> {
                        every { decide(any(), any(), any()) } answers {
                            asked += secondArg<Boolean>()
                            thirdArg<(Long, Boolean) -> Unit>()(7, true)
                            throw NotDecided("enough", FailureCode.OWN, JsonObject(emptyMap()))
                        }
                    }
                val call = StepCall(UUID.randomUUID(), "decide", 1, large, { bytes, _ -> sizes += bytes })
                DecideStep(decisions, mockk(), Duration.ofSeconds(20))
                    .perform(bundle, Place(piece), step, call)
                    .shouldBeInstanceOf<StepAnswer.Failed>()
                asked shouldBe listOf(large)
                sizes shouldBe listOf(7L)
            }
        }

        "what a step evaluates is told with the set it is given, by the workflow and the step that answers it" {
            val bundle = WorkflowBundles.load(WorkflowBundles.compiledNow())
            val run = UUID.randomUUID()
            val caller = Caller("ada", "ada", emptySet(), TokenKind.SERVICE, "")
            every { RunScopes.read(any(), run, bundle) } returns
                CallScope(run, "hero", RunIdentity(caller, RunAsRef.Caller, "ada", credential = null))
            val performers = ServicePerformers(mockk(), CallDefaults()).within(bundle)

            fun evaluated(workflow: String): Evaluated {
                val piece = bundle.pieces.getValue(workflow)
                return performers.evaluates(run, piece, piece.steps.first { it.kind == WorkflowStep.DECIDE })!!
            }
            evaluated("decide_given").let {
                it.recipe shouldBe "missing_given"
                it.given shouldBe listOf("missing=decide_given/lines")
                it.reader shouldBe Evaluated.Reader("hero", "ada")
            }
            evaluated("decide_typed").given shouldBe emptyList()
        }
    })
