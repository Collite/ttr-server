// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Golden cases of the compiled samples that more than one spec runs. */
internal object GoldenCases {
    /** The two reads of `line_fits`, by their names, for one line. */
    const val LINES =
        """"p_928e114d": [{"line_id": 1, "quantity": 5, "item": 1}], """ +
            """"p_6a0e5d27": [{"line_id": 1, "low": 6, "high": 9}]"""

    /** One line, which is short. */
    fun fits(name: String): JsonObject =
        goldenCase(
            name,
            """{"recipe": "line_fits", "key": {}}""",
            """{"decide": {"reads": {$LINES}}}""",
            """{"status": "done", "decisions": [{"step": "decide", "candidate": {"line_id": 1}, "route": "short"}]}""",
        )

    /** The same line decided by a workflow, with the route that is expected. */
    fun line(route: String): JsonObject {
        val decided = """{"step": "verdict", "candidate": {"line_id": 1}, "route": "$route"}"""
        return goldenCase(
            "a line",
            """{"workflow": "decide_line", "key": {"line": 1}}""",
            """{"verdict": {"reads": {$LINES}}}""",
            """{"status": "done", "decisions": [$decided]}""",
        )
    }

    /** A block that is released by a write. */
    fun released(status: String = "done"): JsonObject =
        goldenCase(
            "released",
            """{"workflow": "write_release", "key": {"block": 7}}""",
            """{"release": {"outcome": "Returned", "code": 0, "outs": {}}}""",
            """{"status": "$status"}""",
        )

    /** What the gateway of the rig says of a remark. */
    const val HOLD = """{"remark_type": "hold"}"""

    /** One text of a golden set, with what an LLM is to say of it. */
    fun golden(
        name: String,
        text: String,
        result: String,
    ) = JsonObject(
        mapOf("name" to JsonPrimitive(name), "text" to JsonPrimitive(text), "result" to json(result)),
    )

    /** A remark that asks to wait, as the gateway of the rig says of each. */
    fun wait(name: String) = golden(name, "please wait, $name", """{"rows": [$HOLD]}""")

    /** One that asks for nothing. */
    fun thanks(name: String) = golden(name, "thank you, $name", """{"rows": [{"remark_type": "no_request"}]}""")

    /** A golden set, which travels with the recipe that asks the call. */
    val REMARKS =
        """
        piece: { kind: llm_call, name: order_remark_type }
        cases:
          - name: asks to wait
            text: "please wait with this one"
            result: { rows: [ { remark_type: hold } ] }
        """.trimIndent()
}
