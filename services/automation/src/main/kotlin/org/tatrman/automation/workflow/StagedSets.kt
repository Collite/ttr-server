// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.runner.ArrowTables
import org.tatrman.automation.runner.Table
import org.tatrman.automation.staging.StagingRefused
import org.tatrman.automation.staging.StagingStore
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/** The set a step answers: its rows are staged, whole or not at all, and its output is the reference to them. */
internal object StagedSets {
    fun stage(
        staging: StagingStore,
        step: WorkflowStep,
        run: UUID,
        attempt: Int,
        answer: Table,
    ): JsonObject {
        val table = declared(step, answer)
        val bytes = ArrowTables.encode(table)
        // Of this send alone: another one may read other rows, and what is staged does not change.
        val ref = "runs/$run/steps/${step.path}.$attempt.arrow"
        try {
            staging.putIfAbsent(ref, bytes)
        } catch (e: StagingRefused) {
            throw e
        } catch (e: Exception) {
            throw StagingFailed(e)
        }
        return buildJsonObject {
            put("ref", ref)
            put("rows", table.rows.size)
            put("bytes", bytes.size)
            put("sha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
        }
    }

    /** The columns the manifest declares, in its order. */
    private fun declared(
        step: WorkflowStep,
        table: Table,
    ): Table {
        val schema = step.out?.get("schema") as? JsonObject
        val columns = (schema?.get("properties") as? JsonObject).orEmpty()
        val at = table.columns.withIndex().associate { (i, c) -> c.name to i }
        val picked =
            columns.map { (name, declared) ->
                val i = at[name] ?: throw ValueException("its answer has no column $name", FailureCode.OWN)
                val type = table.columns[i].type
                // A column of either kind of number stands for a declared one of either.
                if (ValueType.of(declared, floats = false) !in TYPES[type].orEmpty()) {
                    throw ValueException(
                        "its answer has the column $name as $type, which is not what is declared",
                        FailureCode.OWN,
                    )
                }
                i
            }
        return Table(picked.map(table.columns::get), table.rows.map { row -> picked.map(row::get) })
    }

    /** Of a column's type, the declared types it can stand for. */
    private val TYPES =
        mapOf(
            "int" to setOf(ValueType.INTEGER, ValueType.NUMBER),
            "decimal" to setOf(ValueType.NUMBER),
            "float" to setOf(ValueType.NUMBER),
            "bool" to setOf(ValueType.BOOLEAN),
            "text" to setOf(ValueType.TEXT),
            "date" to setOf(ValueType.DATE),
            "timestamp" to setOf(ValueType.TIME),
            "timestamptz" to setOf(ValueType.TIME),
        )
}
