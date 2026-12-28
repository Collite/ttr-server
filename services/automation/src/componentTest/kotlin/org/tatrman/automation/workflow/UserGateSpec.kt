// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.grpc.Status.Code.UNAVAILABLE
import io.grpc.Status.Code.PERMISSION_DENIED
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.workflow.ProcedureRuns.Companion.DESK
import org.tatrman.automation.workflow.ProcedureRuns.Companion.IDENTITY
import org.tatrman.automation.workflow.ProcedureStandIn.Companion.YES
import org.tatrman.automation.workflow.ProcedureStandIn.Companion.denied
import org.tatrman.automation.workflow.ProcedureStandIn.Companion.no
import org.tatrman.automation.workflow.ProcedureStandIn.Companion.row
import org.tatrman.automation.workflow.ProcedureStandIn.Companion.status

/** A user gates the writes of a run: the policy is asked for them before the run's identity writes. */
class UserGateSpec :
    StringSpec({
        lateinit var runs: ProcedureRuns
        beforeEach {
            WorkflowRig.reset()
            runs = ProcedureRuns()
        }
        afterEach { runs.close() }

        val confirmed = mapOf("effect" to "done_confirmed", "code" to "0")

        fun refused(whose: String) =
            mapOf(
                "effect" to "refused",
                "refusedBy" to "policy",
                "whose" to whose,
                "reason" to "PERMISSION_DENIED: the policy does not allow it",
            )

        "both say yes: the check comes first and executes nothing, and each is asked with its own roles" {
            runs.query.answers(row(0))
            runs.served { r ->
                val run = runs.ask(r, user = runs.person(roles = listOf(DESK, "clerk")))
                r.sealed(run).effects() shouldBe listOf(confirmed)
                val (check, write) = runs.query.asked
                "$check, $write" shouldBe "check maya, run $IDENTITY"
                check.roles shouldBe listOf("clerk", DESK)
                write.roles shouldBe listOf("writer")
                check.node shouldBe write.node
                r.rig.journal(run) shouldContainExactly listOf("release finished ok done_confirmed 1")
            }
        }

        "the user's no fails the step, and the identity does not write" {
            runs.query.checks(denied("maya may not at db1.internal"))
            runs.served { r ->
                val run = runs.ask(r, user = runs.person())
                val result = r.sealed(run)
                result.text("status") shouldBe "failed"
                result.effects() shouldBe listOf(refused("user"))
                "$result" shouldNotContain "db1.internal"
                runs.query.asked.map { "$it" } shouldBe listOf("check maya")
            }
        }

        "the identity's no is the identity's, also after the user's yes" {
            runs.query.answers(status(PERMISSION_DENIED))
            runs.served { r ->
                r.sealed(runs.ask(r, user = runs.person())).effects() shouldBe listOf(refused("identity"))
                runs.query.asked.map { "$it" } shouldBe listOf("check maya", "run $IDENTITY")
            }
        }

        "without a user the write goes by the identity's rule alone" {
            runs.query.answers(row(0))
            runs.served { r ->
                r.sealed(runs.ask(r)).effects() shouldBe listOf(confirmed)
                runs.query.asked.map { "$it" } shouldBe listOf("run $IDENTITY")
            }
        }

        "a run on behalf of a user is not checked twice, and a no is the user's" {
            runs.query.answers(status(PERMISSION_DENIED))
            runs.served { r ->
                val run = runs.ask(r, user = runs.person(), deployment = "release_for_user")
                r.sealed(run).effects() shouldBe listOf(refused("user"))
                runs.query.asked.map { "$it" } shouldBe listOf("run maya")
            }
        }

        "a check that cannot be made is tried again with a key, and each later send asks again" {
            runs.query.checks(no("validator_unavailable"), YES)
            runs.query.answers(status(UNAVAILABLE), row(0))
            runs.served { r ->
                val run = runs.ask(r, user = runs.person())
                r.sealed(run).effects() shouldBe listOf(confirmed)
                runs.query.asked.map { "$it" } shouldBe
                    listOf("check maya", "check maya", "run $IDENTITY", "check maya", "run $IDENTITY")
                r.rig.journal(run) shouldContainExactly listOf("release finished ok done_confirmed 3")
            }
        }

        "what the user's check takes is not left for the write behind it" {
            runs.query.checks({
                Thread.sleep(3_000)
                YES(it)
            })
            runs.query.answers(row(0))
            runs.served { r ->
                r.sealed(runs.ask(r, user = runs.person())).effects() shouldBe listOf(confirmed)
                val (check, write) = runs.query.asked.map { it.request.executionOptions.timeoutSeconds }
                (check - write) shouldBeInRange 2L..10L
            }
        }

        "a check that cannot be made fails a write without a key, which has no effect" {
            runs.query.checks({
                throw io.grpc.Status.UNAVAILABLE
                    .asException()
            })
            runs.served { r ->
                val run = runs.ask(r, "write_note", user = runs.person())
                val result = r.sealed(run)
                result.effects() shouldBe emptyList()
                result.getValue("failure").jsonObject.text("message") shouldBe
                    "UNAVAILABLE: the query service could not be reached"
                runs.query.asked.map { "$it" } shouldBe listOf("check maya")
                r.rig.journal(run) shouldContainExactly listOf("release not_sent failed - 1")
            }
        }

        "the user's no after a lost answer leaves the write not confirmed" {
            runs.query.checks(YES, denied())
            runs.query.answers(status(UNAVAILABLE))
            runs.served { r ->
                val run = runs.ask(r, user = runs.person())
                r.sealed(run).effects() shouldBe
                    listOf(mapOf("effect" to "done_not_confirmed", "why" to "no_answer"))
                runs.query.asked.map { "$it" } shouldBe listOf("check maya", "run $IDENTITY", "check maya")
            }
        }

        "the user's groups are kept, and never sent among the roles; a run without them is asked for by its roles" {
            runs.query.answers(row(0))
            runs.served { r ->
                val run = runs.ask(r, user = runs.person(groups = listOf("/crew", "/accounts")))
                r.sealed(run).effects() shouldBe listOf(confirmed)
                r.rig.rows("SELECT user_groups::text FROM automation.runs") { it.getString(1) } shouldBe
                    listOf("""["accounts", "crew"]""")
                runs.query.asked
                    .first()
                    .roles shouldBe listOf(DESK)
            }
            WorkflowRig.reset()
            ProcedureRuns().use { one ->
                one.query.answers(row(0))
                one.served(start = false) { r ->
                    val run = one.ask(r, user = one.person(groups = listOf("/crew")))
                    // As an older version left it.
                    r.rig.execute("UPDATE automation.runs SET user_groups = NULL")
                    r.rig.engine.start()
                    r.sealed(run).effects() shouldBe listOf(confirmed)
                    one.query.asked
                        .first()
                        .roles shouldBe listOf(DESK)
                }
            }
        }

        "a run without a user has no groups" {
            runs.query.answers(row(0))
            runs.served { r ->
                r.sealed(runs.ask(r))
                r.rig.rows("SELECT user_groups FROM automation.runs") { it.getString(1) } shouldBe listOf(null)
            }
        }
    })
