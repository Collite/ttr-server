// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.delivery

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.workflow.DrawnRuns
import org.tatrman.automation.workflow.DrawnRuns.Companion.hash
import org.tatrman.automation.workflow.DrawnRuns.Decision
import org.tatrman.automation.workflow.await
import java.sql.SQLException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Which decisions of a run a person looks at, and that a run gets them with its seal and only then. */
class ReviewDrawSpec :
    StringSpec({
        val runs = DrawnRuns()
        beforeEach { LedgerTestDb.reset() }

        fun sealing() = Sealing(runs.db)

        "the number of a decision is computed as it is written down, to the last of its four digits" {
            // From another program, over the text `<run>\n<step>\n<candidate hash>`.
            val numbers =
                mapOf(
                    ("decide" to FIRST) to 3467,
                    ("again" to FIRST) to 9456,
                    ("decide" to SECOND) to 9496,
                    ("again" to SECOND) to 8870,
                    ("decide" to THIRD) to 999,
                    ("again" to THIRD) to 2578,
                )
            // Each has a route of its own, so that one seal asks for all six numbers.
            val decisions = numbers.keys.map { (step, hash) -> Decision(hash, "$step-${hash.take(6)}", step) }

            fun drawnAt(rate: (Int) -> Int): List<String> {
                LedgerTestDb.reset()
                val review =
                    numbers.entries.associate { (of, number) ->
                        val share = rate(number).toBigDecimal().movePointLeft(4)
                        "${of.first}-${of.second.take(6)}" to share.toPlainString()
                    }
                return runs.items(runs.sealed(review, decisions, RUN)).map { it.split(' ')[2] }
            }
            drawnAt { it }.shouldBeEmpty()
            drawnAt { it + 1 } shouldContainExactly decisions.map { it.route!! }.sorted()
        }

        "of ten thousand decisions each rate draws exactly these, and the rate is never a floating-point number" {
            val all = (1..10_000).map { Decision(hash("$it"), "release") }
            // 0.0079 * 10,000 is more than 79 in floating point, and the decision `1023` has the number 79.
            for ((rate, count) in mapOf("0" to 0, "0.1" to 1_020, "0.5" to 5_003, "1" to 10_000)) {
                LedgerTestDb.reset()
                withClue(rate) { runs.items(runs.sealed(mapOf("release" to rate), all, RUN)).size shouldBe count }
            }
            for ((rate, drawn) in mapOf("0.0079" to 0, "0.008" to 1)) {
                LedgerTestDb.reset()
                val one = listOf(Decision(hash("1023"), "release"))
                withClue(rate) { runs.items(runs.sealed(mapOf("release" to rate), one, RUN)).size shouldBe drawn }
            }
        }

        "a candidate is one item of its step: by the highest rate of its routes, and the first of two equal ones" {
            fun of(vararg routes: String?) = routes.mapIndexed { i, route -> Decision(FIRST, route, ordinal = i) }
            val review = mapOf("low" to "0.5", "high" to "1", "same" to "1", "never" to "0")

            fun drawn(vararg routes: String?) = runs.items(runs.sealed(review, of(*routes)))
            drawn("low", "high") shouldContainExactly listOf("decide $FIRST high 1.0000 because 1")
            drawn("same", "high") shouldContainExactly listOf("decide $FIRST same 1.0000 because 0")
            drawn("other", "high", "other") shouldContainExactly listOf("decide $FIRST high 1.0000 because 1")
            drawn("other").shouldBeEmpty()
            drawn("never").shouldBeEmpty()
            drawn(null).shouldBeEmpty()
            withClue("in two steps it is two items") {
                val twice = listOf("decide", "again").map { Decision(FIRST, "high", it) }
                runs.items(runs.sealed(review, twice)).map { it.substringBefore(' ') } shouldContainExactly
                    listOf("again", "decide")
            }
        }

        "however a run ended, its decisions are drawn" {
            val one = listOf(Decision(FIRST, "release"))
            val ends =
                mapOf<String, (UUID) -> Unit>(
                    "the normal end" to { sealing().seal(it, null, null) },
                    "a fail of the text" to { sealing().seal(it, "fail", "ttr_fail_1", "no") },
                    "a cancel" to {
                        runs.execute("UPDATE automation.runs SET cancel_requested_at = now() WHERE id = ?", it)
                        sealing().seal(it, null, null)
                    },
                    "the deadline" to {
                        runs.execute("UPDATE automation.runs SET deadline = now() - interval '1 s' WHERE id = ?", it)
                        sealing().seal(it, "deadline", null)
                    },
                )
            for ((how, end) in ends) {
                withClue(how) {
                    val run = runs.open(ALL, one)
                    end(run)
                    runs.items(run).size shouldBe 1
                }
            }
        }

        "nothing is drawn from a dry run, a trial, a call without a workflow, and a run of an earlier version" {
            val one = listOf(Decision(FIRST, "release"))
            val none =
                mapOf(
                    "dry" to runs.open(ALL, one, dryRun = true),
                    "trial" to runs.open(ALL, one, dryRun = true, slot = "model/maya/1"),
                    "call" to runs.open(ALL, one, kind = "call"),
                    "raw" to runs.open(ALL, one, kind = "raw"),
                    "earlier" to runs.open(null, one),
                    "a route that nothing decides" to runs.open(mapOf("released" to "1"), one),
                )
            for ((what, run) in none) {
                withClue(what) {
                    sealing().seal(run, null, null)
                    runs.entries(run, "result") shouldBe 1
                    runs.items(run).shouldBeEmpty()
                }
            }
        }

        "an item is shown for as long as the run's protocol is kept, from the seal on" {
            fun kept(sealing: Sealing): List<String> {
                val run = runs.open(ALL, listOf(Decision(FIRST, "release")))
                sealing.seal(run, null, null)
                return runs.db.readCommitted { c ->
                    c.query(
                        "SELECT concat_ws(' ', i.drawn_at = r.sealed_at, " +
                            "extract(epoch FROM i.kept_until - r.sealed_at)::bigint) " +
                            "FROM automation.review_items i JOIN automation.runs r ON r.id = i.run_id WHERE r.id = ?",
                        run,
                    ) { it.getString(1) }
                }
            }
            val day = Duration.ofDays(1).toSeconds()
            kept(sealing()) shouldBe listOf("t ${400 * day}")
            kept(Sealing(runs.db, reviewKept = Duration.ofDays(3))) shouldBe listOf("t ${3 * day}")
        }

        "a seal that comes again draws nothing more, not from a decision that came after the first one either" {
            val run = runs.sealed(ALL, listOf(Decision(FIRST, "release")))
            val before = runs.items(run)
            before.size shouldBe 1
            runs.execute(
                "INSERT INTO automation.verdict_rows (run_id, step_path, candidate_hash, ordinal, candidate, route) " +
                    "VALUES (?, 'late', ?, 0, '{}', 'release')",
                run,
                SECOND,
            )
            sealing().seal(run, null, null)
            sealing().seal(run, "deadline", null)
            runs.items(run) shouldBe before
            runs.entries(run, "result") shouldBe 1
        }

        "two replicas that seal one run at once leave one result and one set of items" {
            val run = runs.open(ALL, listOf(Decision(FIRST, "release"), Decision(SECOND, "release")))
            LedgerTestDb.dataSource("automation", "automation", "automation").connection.use { holder ->
                holder.autoCommit = false
                holder.query("SELECT 1 FROM automation.runs WHERE id = ? FOR UPDATE", run) {}
                val both =
                    listOf<() -> Unit>({ sealing().seal(run, null, null) }, { sealing().seal(run, "deadline", null) })
                        .map { CompletableFuture.runAsync(it) }
                await("both wait for the run's row") {
                    runs.db
                        .readCommitted { c ->
                            c.query("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'") {
                                it.getInt(1)
                            }
                        }.single()
                        .takeIf { it == 2 }
                }
                holder.commit()
                both.forEach { it.get(20, TimeUnit.SECONDS) }
            }
            runs.entries(run, "result") shouldBe 1
            runs.items(run).size shouldBe 2
        }

        "a run and its items are one: an error after the draw leaves neither, and the next seal has both" {
            val run = runs.open(ALL, listOf(Decision(FIRST, "release")))
            runs.execute(
                "CREATE FUNCTION automation.refuse_item() RETURNS trigger LANGUAGE plpgsql AS " +
                    "'BEGIN RAISE EXCEPTION ''refused''; END'",
            )
            try {
                // It is asked at the commit, when everything of the seal is written.
                runs.execute(
                    "CREATE CONSTRAINT TRIGGER refuse_item AFTER INSERT ON automation.review_items " +
                        "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION automation.refuse_item()",
                )
                shouldThrow<SQLException> { sealing().seal(run, null, null) }
                sealing().sealed(run) shouldBe false
                runs.items(run).shouldBeEmpty()
                runs.entries(run, "result") shouldBe 0
            } finally {
                runs.execute("DROP FUNCTION automation.refuse_item() CASCADE")
            }
            sealing().seal(run, null, null)
            sealing().sealed(run) shouldBe true
            runs.items(run).size shouldBe 1
        }
    })

private val RUN = UUID.fromString("5d0f3c62-6a5e-4a0f-9d6b-2f4f0a7c1b11")
private val ALL = mapOf("release" to "1")

/** The hashes of three candidates, `{"order":1001}` to `{"order":1003}`. */
private const val FIRST = "94e8453a56545d1816f66a529b4f00d604b4837aa51a2fb22c2a94dfa3e4d1d1"
private const val SECOND = "e82934c99f3229d50be0063aa96a9e62c00eef2c70d90abf0775834354325231"
private const val THIRD = "ffeb2a19da7e58763964cca2f49967ccc3b0d9c58eb2c01b565554dd40460f9e"
