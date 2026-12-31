// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.tatrman.ttrp.cases.CaseFile

/** What a case expects of a run's result, and what came. What the case does not write is not compared. */
class CaseComparisonSpec :
    StringSpec({
        fun written(result: String) =
            (
                CaseFile.parse(
                    """
                    {"piece": {"kind": "workflow", "name": "w"}, "cases": [{"name": "it", "request": {}, "responses": {},
                     "asOf": "2026-03-04T05:06:07Z", "result": $result}]}
                    """.trimIndent(),
                ) as CaseFile.Runs
            ).cases.single().result

        fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

        /**
         * What differs between the result that is expected and the one that came, both `done` unless they say more. For
         * the writes at [returned] the case says that the operation gave a code.
         */
        fun differences(
            expected: String,
            came: String,
            returned: Set<String> = setOf("release"),
        ): JsonObject {
            fun whole(text: String) = if ("\"status\"" in text) "{$text}" else """{"status": "done", $text}"""
            return CaseComparison.differences(written(whole(expected)), json(whole(came)), returned)
        }

        fun same(
            expected: String,
            came: String,
            returned: Set<String> = setOf("release"),
        ) = withClue("$expected <-> $came") { differences(expected, came, returned) shouldBe json("{}") }

        fun differ(
            expected: String,
            came: String,
            differences: String,
        ) = withClue("$expected <-> $came") { differences(expected, came) shouldBe json(differences) }

        // Values, by the type of what came.

        "a number is compared as a number, and a text as a text" {
            for ((expected, came) in listOf("40.10" to "40.1", "40" to "40.00", "4e1" to "40", "-0" to "0")) {
                same(""""returned": {"v": $expected}""", """"returned": {"v": $came}""")
            }
            same(""""returned": {"v": 0.1}""", """"returned": {"v": 0.100}""")
            // As a double both would be the same number.
            differ(
                """"returned": {"v": 9007199254740993}""",
                """"returned": {"v": 9007199254740992}""",
                """{"returned": [{"field": "v", "expected": 9007199254740993, "came": 9007199254740992}]}""",
            )
            // In quotes it is a text, and no number.
            val differs = """{"returned": [{"field": "v", "differs": true}]}"""
            differ(""""returned": {"v": "40.10"}""", """"returned": {"v": 40.10}""", differs)
            differ(""""returned": {"v": "40.1"}""", """"returned": {"v": "40.10"}""", differs)
            same(""""returned": {"v": 007}""", """"returned": {"v": "007"}""")
        }

        "a time is the same time however it is written, and a date is a date" {
            val came = """"returned": {"at": "2026-03-04T05:06:07Z", "day": "2026-03-04"}"""
            same(""""returned": {"at": "2026-03-04T06:06:07.000+01:00", "day": 2026-03-04}""", came)
            differ(
                """"returned": {"at": "2026-03-04T06:06:07Z", "day": "2026-03-05"}""",
                came,
                """{"returned": [
                    {"field": "at", "expected": "2026-03-04T06:06:07Z", "came": "2026-03-04T05:06:07Z"},
                    {"field": "day", "expected": "2026-03-05", "came": "2026-03-04"}]}""",
            )
        }

        "a flag is no text, and nothing is the same as a null" {
            same(""""returned": {"ok": true, "no": null}""", """"returned": {"ok": true}""")
            same(""""returned": {"no": null}""", """"returned": {"no": null}""")
            differ(
                """"returned": {"ok": true}""",
                """"returned": {"ok": false}""",
                """{"returned": [{"field": "ok", "expected": true, "came": false}]}""",
            )
            differ(
                """"returned": {"ok": "true"}""",
                """"returned": {"ok": true}""",
                """{"returned": [{"field": "ok", "differs": true}]}""",
            )
            differ(
                """"returned": {"no": null}""",
                """"returned": {"no": 0}""",
                """{"returned": [{"field": "no", "expected": null, "came": 0}]}""",
            )
        }

        "of a text only that it differs is said, also where one of the two is no text or is not there" {
            val differs = """{"returned": [{"field": "said", "differs": true}]}"""
            for ((expected, came) in listOf(
                "\"zq-expected\"" to "\"zq-came\"",
                "\"zq-expected\"" to "null",
                "null" to "\"zq-came\"",
                "7" to "\"zq-came\"",
                "\"zq-expected\"" to "7",
                "\"zq-expected\"" to "{\"zq-came\": 1}",
            )) {
                val found = differences(""""returned": {"said": $expected}""", """"returned": {"said": $came}""")
                withClue("$expected <-> $came") {
                    found shouldBe json(differs)
                    "$found" shouldNotContain "zq-"
                }
            }
        }

        // Objects are partial, lists are whole.

        "of an object only the fields that the case writes are compared, to any depth" {
            val came = """"returned": {"order": 3, "block": {"id": 7, "kind": "credit"}, "more": [1]}"""
            same(""""returned": {}""", came)
            same(""""returned": {"block": {"id": 7}}""", came)
            differ(
                """"returned": {"block": {"id": 8, "gone": 1}}""",
                came,
                """{"returned": [{"field": "block.id", "expected": 8, "came": 7},
                                 {"field": "block.gone", "expected": 1, "came": null}]}""",
            )
        }

        "a list in a value is compared whole and in its order" {
            val came = """"returned": {"lines": [{"id": 1, "n": 5}, {"id": 2, "n": 6}]}"""
            same(""""returned": {"lines": [{"id": 1}, {"id": 2}]}""", came)
            differ(
                """"returned": {"lines": [{"id": 2}, {"id": 1}]}""",
                came,
                """{"returned": [{"field": "lines[0].id", "expected": 2, "came": 1},
                                 {"field": "lines[1].id", "expected": 1, "came": 2}]}""",
            )
            for ((expected, length) in listOf("[{\"id\": 1}]" to 1, "[]" to 0, "[{}, {}, {}]" to 3)) {
                differ(
                    """"returned": {"lines": $expected}""",
                    came,
                    """{"returned": [{"field": "lines.length", "expected": $length, "came": 2}]}""",
                )
            }
        }

        "a case that expects a return of a run that has none, and the end itself" {
            differ(
                """"status": "done", "returned": {"order": 3}""",
                """"status": "failed", "failure": {"step": "s", "kind": "step", "message": "m"}""",
                """{"status": [{"expected": "done", "came": "failed"}],
                    "returned": [{"field": "order", "expected": 3, "came": null}]}""",
            )
        }

        "how the run failed is compared, and its message only for a `fail`, whose words are the piece's own" {
            fun failed(
                kind: String,
                message: String,
                step: String = "s",
            ) = """"status": "failed", "failure": {"step": "$step", "kind": "$kind", "message": "$message"}"""
            same(failed("fail", "no such order"), failed("fail", "no such order"))
            differ(
                failed("fail", "no such order"),
                failed("fail", "no order"),
                """{"failure": [{"step": "s", "field": "message", "differs": true}]}""",
            )
            // The service's own words may be others in its next release.
            for (kind in listOf("step", "deadline", "refused_candidate", "no_candidate", "cancelled")) {
                same(failed(kind, "one text"), failed(kind, "another text"))
            }
            // An entry names its step where that is the same.
            differ(
                failed("fail", "m"),
                failed("step", "n", step = "t"),
                """{"failure": [{"field": "step", "expected": "s", "came": "t"},
                                {"field": "kind", "expected": "fail", "came": "step"}]}""",
            )
            same(""""status": "done", "failure": null""", """"status": "done"""")
            // What the case leaves out: how it failed. That it failed at all is the status.
            same(""""status": "failed"""", failed("step", "m"))
        }

        // The entries of a run: by step, key and round, in no order, and none more than expected.

        "the entries are found by step and key, in no order" {
            val one = """{"step": "a", "recipe": "r", "candidate": {"id": 1}, "route": "x", "because": "one"}"""
            val two = """{"step": "a", "recipe": "r", "candidate": {"id": 2}, "route": "y", "because": "two"}"""
            val other = """{"step": "b", "recipe": "r", "candidate": {"id": 1}, "route": "z"}"""
            val came = """"decisions": [$one, $two, $other]"""
            same(""""decisions": [$other, $two, $one]""", came)
            same(
                """"decisions": [{"step": "b", "route": "z"}, {"step": "a", "candidate": {"id": 1.0}, "route": "x"},
                    {"step": "a", "candidate": {"id": 2}}]""",
                came,
            )
            differ(
                """"decisions": [$one, {"step": "a", "candidate": {"id": 2}, "route": "x"}, $other]""",
                came,
                """{"decisions": [{"step": "a", "key": {"id": 2}, "field": "route", "expected": "x", "came": "y"}]}""",
            )
        }

        "an entry that names no key takes the only one there is of its step" {
            val came = """"decisions": [{"step": "decide", "candidate": {"id": 1}, "route": "x", "because": "one"}]"""
            same(""""decisions": [{"step": "decide", "route": "x"}]""", came)
            differ(
                """"decisions": [{"step": "decide", "route": "y"}]""",
                came,
                """{"decisions": [{"step": "decide", "key": {"id": 1}, "field": "route", "expected": "y", "came": "x"}]}""",
            )
        }

        "one entry too many is a difference, as one too few is" {
            val write = """{"step": "release", "operation": "o", "effect": "done_confirmed", "code": 0}"""
            differ(
                """"effects": []""",
                """"effects": [$write]""",
                """{"effects": [{"step": "release", "expected": null, "came": "done_confirmed"}]}""",
            )
            differ(
                """"effects": [$write]""",
                """"effects": []""",
                """{"effects": [{"step": "release", "expected": "done_confirmed", "came": null}]}""",
            )
            // The result of a run without a loop has no `rounds` at all.
            same(""""rounds": []""", """"returned": {}""")
            differ(
                """"refused": [{"step": "a", "candidate": {"id": 1}, "reason": "no_row", "names": ["t"]}]""",
                """"returned": {}""",
                """{"refused": [{"step": "a", "key": {"id": 1}, "expected": "no_row", "came": null}]}""",
            )
            // A case that says nothing of the effects does not look at them.
            same(""""returned": {}""", """"effects": [$write]""")
        }

        "a candidate that several rows of a table match has an entry for each, told apart by what they say" {
            fun entry(route: String) = """{"step": "a", "candidate": {"id": 1}, "route": "$route"}"""
            val came = """"decisions": [${entry("x")}, ${entry("y")}, ${entry("y")}]"""
            same(""""decisions": [${entry("y")}, ${entry("x")}, ${entry("y")}]""", came)
            // The two that are right stay right, whatever stands before them.
            differ(
                """"decisions": [${entry("z")}, ${entry("y")}, ${entry("x")}]""",
                came,
                """{"decisions": [{"step": "a", "key": {"id": 1}, "field": "route", "expected": "z", "came": "y"}]}""",
            )
            differ(
                """"decisions": [${entry("y")}, ${entry("x")}]""",
                came,
                """{"decisions": [{"step": "a", "key": {"id": 1}, "expected": null, "came": "y"}]}""",
            )
        }

        "a wide entry of a case does not take the place of a narrow one" {
            val came =
                """"decisions": [{"step": "a", "candidate": {"id": 1}, "route": "x"},
                    {"step": "a", "candidate": {"id": 2}, "route": "x"}]"""
            // The first fits both, the second only the first: there is a way in which all of them fit.
            same(
                """"decisions": [{"step": "a", "route": "x"}, {"step": "a", "candidate": {"id": 1}, "route": "x"}]""",
                came,
            )
        }

        "an effect is compared by all that the case writes of it" {
            val came =
                """"effects": [{"step": "release", "effect": "refused", "refusedBy": "target",
                    "reason": "zq-released"}]"""
            same(""""effects": [{"step": "release", "effect": "refused", "reason": "zq-released"}]""", came)
            val expected = """"effects": [{"step": "release", "refusedBy": "policy", "reason": "zq-no"}]"""
            val found = differences(expected, came)
            "$found" shouldNotContain "zq-"
            found shouldBe
                json(
                    """{"effects": [
                        {"step": "release", "field": "refusedBy", "expected": "policy", "came": "target"},
                        {"step": "release", "field": "reason", "differs": true}]}""",
                )
        }

        "why a write was refused is compared only where the operation's own words stand" {
            fun refused(
                by: String,
                reason: String,
                more: String = "",
            ) =
                """"effects": [{"step": "release", "effect": "refused",
                    "refusedBy": "$by", "reason": "$reason"$more}]"""

            // The operation gave a code that it declares as refused: the words are the model's.
            differ(
                refused("target", "it is released"),
                refused("target", "it is released already", """, "code": "1""""),
                """{"effects": [{"step": "release", "field": "reason", "differs": true}]}""",
            )
            // The policy refused, or the database raised an error that the operation reads as a refusal: the service's
            // own sentence, which may be another one in its next release.
            val sentences =
                listOf(
                    "policy" to """, "whose": "user"""",
                    "policy" to """, "whose": "identity"""",
                    "target" to """, "code": "57014"""",
                )
            for ((by, more) in sentences) {
                val none = emptySet<String>()
                same(refused(by, "one text", more), refused(by, "another text", more), returned = none)
                // Who refused, and by which code, is compared all the same.
                val found = differences(refused("nobody", "one text"), refused(by, "another text", more), none)
                found shouldBe
                    json(
                        """{"effects": [{"step": "release", "field": "refusedBy",
                            "expected": "nobody", "came": "$by"}]}""",
                    )
            }
        }

        "a round is found by its loop and its number, its item is partial, and where it failed is a name" {
            val came =
                """"rounds": [{"step": "l", "round": 0, "outcome": "done", "item": {"id": 5, "kind": "zq-credit"}},
                    {"step": "l", "round": 1, "outcome": "failed", "failedAt": "l[1]/w", "item": {"id": 6}}]"""
            same(
                """"rounds": [{"step": "l", "round": 1, "failedAt": "l[1]/w"},
                    {"step": "l", "round": 0, "outcome": "done", "item": {"id": 5}}]""",
                came,
            )
            val found =
                differences(
                    """"rounds": [{"step": "l", "round": 0, "item": {"id": 6, "kind": "zq-stock"}},
                        {"step": "l", "round": 1, "outcome": "done", "failedAt": "l[1]/v"}]""",
                    came,
                )
            found shouldBe
                json(
                    """{"rounds": [
                        {"step": "l", "round": 0, "field": "item.id", "expected": 6, "came": 5},
                        {"step": "l", "round": 0, "field": "item.kind", "differs": true},
                        {"step": "l", "round": 1, "field": "outcome", "expected": "done", "came": "failed"},
                        {"step": "l", "round": 1, "field": "failedAt", "expected": "l[1]/v", "came": "l[1]/w"}]}""",
                )
        }

        "the remarks and the named values of a decision are compared, and their words are not shown" {
            val came =
                """"decisions": [{"step": "a", "candidate": {"id": 1}, "route": "x", "values": {"n": 5, "said": "zq-a"},
                    "remarks": [{"text": "zq-b", "type": "wait"}]}]"""
            same(""""decisions": [{"step": "a", "values": {"n": 5}, "remarks": [{"type": "wait"}]}]""", came)
            val found =
                differences(
                    """"decisions": [{"step": "a", "values": {"n": 6, "said": "zq-c"},
                        "remarks": [{"text": "zq-d", "type": "go"}]}]""",
                    came,
                )
            found shouldBe
                json(
                    """{"decisions": [
                        {"step": "a", "key": {"id": 1}, "field": "values.n", "expected": 6, "came": 5},
                        {"step": "a", "key": {"id": 1}, "field": "values.said", "differs": true},
                        {"step": "a", "key": {"id": 1}, "field": "remarks[0].text", "differs": true},
                        {"step": "a", "key": {"id": 1}, "field": "remarks[0].type", "differs": true}]}""",
                )
            "$found" shouldNotContain "zq-"
        }
    })
