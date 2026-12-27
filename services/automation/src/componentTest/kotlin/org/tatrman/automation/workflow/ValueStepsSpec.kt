// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.bundle.WorkflowBundles
import java.nio.file.Path
import java.util.UUID

/** Compiled workflows of nothing but values, carried out by what the service itself has. */
class ValueStepsSpec :
    StringSpec({
        lateinit var dir: Path
        beforeEach {
            WorkflowRig.reset()
            dir = WorkflowBundles.compiled()
        }
        afterEach { dir.toFile().deleteRecursively() }

        fun served(
            start: Boolean = true,
            block: (BundleReplica) -> Unit,
        ) = BundleReplica("r0", { WorkflowBundles.checkout(dir) }, ValuePerformers).use {
            it.refresh()
            if (start) it.rig.engine.start()
            block(it)
        }

        fun BundleReplica.ask(
            workflow: String,
            key: String,
            id: String = "one",
        ): UUID =
            rig.runs
                // As a client writes it: a serializer would pass the numbers through Double.
                .request(WorkflowRig.CALLER, """{"workflow": "$workflow", "requestId": "$id", "key": $key}""")
                .id

        fun BundleReplica.sealed(
            workflow: String,
            key: String,
            id: String = "one",
        ): JsonObject = rig.sealed(ask(workflow, key, id))

        fun BundleReplica.paths(run: UUID) = steps(run).map { it.substringBefore(' ') }

        fun BundleReplica.output(
            run: UUID,
            step: String,
        ): JsonObject =
            rig
                .rows("SELECT output::text FROM automation.effects WHERE run_id = ? AND step_path = ?", run, step) {
                    json(it.getString(1))
                }.single()

        "each branch leads to the right end with the mapped result; a value of a branch not taken is null" {
            val cases =
                listOf(
                    """{"weight": 1, "country": "CZ", "pieces": 2, "express": true, "declared": 12.5}""" to
                        """{"price": 7.65, "zone": "home", "declared": 12.50}""",
                    """{"weight": 1, "country": "SK", "pieces": 3, "express": false, "declared": 0}""" to
                        """{"price": 8.05, "zone": "near", "declared": 0.00}""",
                    // A text that is no case, and a number that is none where the text has no "else".
                    """{"weight": 1, "country": "AT", "pieces": 9, "express": false, "declared": 1}""" to
                        """{"price": 19.80, "zone": "far", "declared": 1.00}""",
                    // The text gives nothing for "declared" at this end.
                    """{"weight": 0, "country": "CZ"}""" to """{"price": 0, "zone": "none"}""",
                )
            served { r ->
                for ((i, case) in cases.withIndex()) {
                    val (key, returned) = case
                    val result = r.sealed("quote_parcel", key, "case-$i")
                    withClue("$key: $result") {
                        result.text("status") shouldBe "done"
                        result.getValue("failure") shouldBe JsonNull
                        result.getValue("returned") shouldBe json(returned)
                    }
                }
            }
        }

        "a value that is missing takes the else of an if, and no case of a switch" {
            served { r ->
                val run = r.ask("quote_parcel", """{"weight": 1, "country": null}""")
                r.rig.sealed(run).getValue("returned") shouldBe
                    json("""{"price": 19.80, "zone": "far", "declared": null}""")
                r.paths(run) shouldContainExactly
                    listOf(
                        "if_1",
                        "if_2",
                        "if_3",
                        "discount",
                        "by_country",
                        "far",
                        "by_pieces",
                        "zone",
                        "price",
                        "declared",
                    )
                r.output(run, "if_3") shouldBe json("""{"value": null, "branch": "else"}""")
                r.output(run, "by_country") shouldBe json("""{"value": null, "branch": "else"}""")
                r.output(run, "declared") shouldBe json("""{"declared": null}""")
            }
        }

        "a fail ends the run failed, with the message of the text" {
            served { r ->
                val run = r.ask("quote_parcel", """{"weight": 30.01, "country": "CZ"}""")
                val result = r.rig.sealed(run)
                result.text("status") shouldBe "failed"
                result.getValue("failure") shouldBe
                    json("""{"step": "ttr_fail_1", "kind": "fail", "message": "a parcel weighs 30 kg at the most"}""")
                ("returned" in result) shouldBe false
                r.paths(run) shouldContainExactly listOf("if_1")
            }
        }

        "a value of each type goes through a run unchanged, also a number that a floating one would change" {
            served { r ->
                r.sealed("pass_values", given()).getValue("returned") shouldBe
                    json(
                        """{"whole": 9007199254740993, "amount": 12345678901234567.89, "yes": false,
                            "day": "2026-02-28", "at": "2026-02-28T22:30:00.123456Z", "remark": "it's :here ?",
                            "given_amount": 12345678901234567.89, "given_at": "2026-03-01T00:30:00.123456+02:00"}""",
                    )
            }
        }

        "a number is rounded by the type the text gives it, and only there" {
            served { r ->
                val returned = r.sealed("pass_values", given(amount = "1.005")).getValue("returned").jsonObject
                returned.text("amount") shouldBe "1.01"
                returned.text("given_amount") shouldBe "1.005"
            }
        }

        "a number that the type cannot hold fails its step, and is never taken for a missing one" {
            // The last has more digits than the database has for any number.
            val numbers = listOf("99999999999999999999", "1000000000000000000000000000000000000000000001", "1e-45")
            served { r ->
                for (number in numbers) {
                    val result = r.sealed("pass_values", given(amount = number), "n$number")
                    withClue("$number: $result") {
                        result.text("status") shouldBe "failed"
                        val failure = result.getValue("failure").jsonObject
                        failure.text("step") to failure.text("kind") shouldBe ("amount" to "step")
                    }
                }
                val thousand = r.sealed("pass_values", given(amount = "1E+3"), "thousand")
                thousand.getValue("returned").jsonObject.text("amount") shouldBe "1000.00"
            }
        }

        "a value that is missing where the result requires one fails the run at its return" {
            served { r ->
                val result = r.sealed("pass_values", given(remark = "null"))
                result.text("status") shouldBe "failed"
                val failure = result.getValue("failure").jsonObject
                failure.text("step") to failure.text("kind") shouldBe ("ttr_return_1" to "step")
                failure.text("message") shouldContain "remark"
                ("returned" in result) shouldBe false
            }
        }

        "a workflow without a step returns the request's values in the transaction that starts it" {
            served(start = false) { r ->
                val run = r.ask("answer_only", """{"outcome": "a", "message": "b"}""")
                r.rig.result(run)?.getValue("returned") shouldBe json("""{"outcome": "a", "message": "b"}""")
            }
        }

        "the engine loses its commit after the journal has the answer: the same branch is taken, and nothing twice" {
            served { r ->
                // Raises once, when the engine writes the variable; a sequence is not rolled back.
                r.rig.execute("CREATE SEQUENCE automation.lost")
                r.rig.execute(
                    "CREATE FUNCTION automation.lose() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN " +
                        "IF nextval(''automation.lost'') = 1 THEN RAISE EXCEPTION ''lost''; END IF; RETURN NEW; END'",
                )
                r.rig.execute(
                    "CREATE TRIGGER lose BEFORE INSERT ON engine.act_ru_variable FOR EACH ROW " +
                        "WHEN (NEW.name_ = 'ttr_by_country_branch') EXECUTE FUNCTION automation.lose()",
                )
                try {
                    val run = r.ask("quote_parcel", """{"weight": 1, "country": "SK"}""")
                    val before =
                        await("the journal has the answer") {
                            r.rig
                                .rows("SELECT output::text FROM automation.effects WHERE step_path = 'by_country'") {
                                    it.getString(1)
                                }.firstOrNull()
                        }
                    await("the commit was lost") {
                        r.rig
                            .rows("SELECT last_value FROM automation.lost WHERE is_called") { it.getInt(1) }
                            .firstOrNull()
                    }
                    await("the engine takes the step up again") {
                        r.rig.execute(
                            "UPDATE engine.act_ru_job SET duedate_ = NULL, lock_exp_time_ = NULL, lock_owner_ = NULL " +
                                "WHERE type_ <> 'timer' AND retries_ > 0",
                        )
                        r.rig.result(run)
                    }.getValue("returned").jsonObject.text("zone") shouldBe "near"
                    r.output(run, "by_country") shouldBe json(before)
                    r.rig.journal(run).first { it.startsWith("by_country") } shouldBe "by_country finished ok - 1"
                } finally {
                    r.rig.execute("DROP FUNCTION automation.lose() CASCADE")
                    r.rig.execute("DROP SEQUENCE automation.lost")
                }
            }
        }

        "no value of the request or of a step is a variable of the engine" {
            served { r ->
                r.rig.execute("CREATE TABLE automation.seen AS SELECT * FROM engine.act_ru_variable WITH NO DATA")
                r.rig.execute(
                    "CREATE FUNCTION automation.see() RETURNS trigger LANGUAGE plpgsql AS " +
                        "'BEGIN INSERT INTO automation.seen SELECT NEW.*; RETURN NEW; END'",
                )
                r.rig.execute(
                    "CREATE TRIGGER see BEFORE INSERT OR UPDATE ON engine.act_ru_variable FOR EACH ROW " +
                        "EXECUTE FUNCTION automation.see()",
                )
                try {
                    val key = """{"weight": 1.2345, "country": "SK", "pieces": 2, "express": true, "declared": 77.77}"""
                    val run = r.ask("quote_parcel", key)
                    r.rig.sealed(run).text("status") shouldBe "done"
                    val seen =
                        r.rig.rows("SELECT name_, to_jsonb(s)::text FROM automation.seen s") {
                            it.getString(1) to it.getString(2)
                        }
                    val allowed = Regex("ttr_deadline|ttr_[a-z_0-9]+_(outcome|branch)")
                    seen.map { it.first }.distinct().filterNot(allowed::matches) shouldBe emptyList()
                    seen.map { it.first } shouldContain "ttr_by_country_branch"
                    for (value in listOf("1.2345", "\"SK\"", "77.77", "\"near\"", "9.75", "2.50")) {
                        seen.joinToString { it.second } shouldNotContain value
                    }
                } finally {
                    r.rig.execute("DROP FUNCTION automation.see() CASCADE")
                    r.rig.execute("DROP TABLE automation.seen")
                }
            }
        }

        "the protocol has the inputs and the value of each step" {
            served { r ->
                val run = r.ask("quote_parcel", """{"weight": 1.50, "country": "CZ"}""")
                r.rig.sealed(run)
                val steps =
                    r.rig
                        .rows(
                            "SELECT payload::text FROM automation.run_protocol WHERE run = ? AND section = 'step'",
                            run,
                        ) { json(it.getString(1)) }
                        .associateBy { it.text("step") }
                val first = steps.getValue("if_1")
                first.getValue("inputs") shouldBe json("""{"request_weight": 1.50}""")
                first.getValue("value").toString() shouldBe "false"
                first.text("branch") shouldBe "else"
                val zone = steps.getValue("zone")
                zone.getValue("inputs") shouldBe json("""{"home": 4.10, "near": null}""")
                zone.text("value") shouldBe "home"
            }
        }
    })

private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

private fun given(
    amount: String = "12345678901234567.89",
    remark: String = "\"it's :here ?\"",
) = """{"whole": 9007199254740993, "amount": $amount, "yes": false, "day": "2026-02-28",
        "at": "2026-03-01T00:30:00.123456+02:00", "remark": $remark}"""
