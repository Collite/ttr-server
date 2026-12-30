// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.runner.ArrowTables
import org.tatrman.automation.runner.Table
import org.tatrman.automation.staging.StagingRefused
import org.tatrman.automation.staging.StagingStore
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import java.nio.file.NoSuchFileException
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.util.HexFormat
import java.util.UUID

/** The sets that steps answer: the rows are staged, whole or not at all, and the step's output is the reference to them. */
internal object StagedSets {
    private val log = LoggerFactory.getLogger(StagedSets::class.java)

    fun stage(
        staging: StagingStore,
        step: WorkflowStep,
        run: UUID,
        /** Where the step stands in the run: a workflow that runs twice answers two sets. */
        path: String,
        attempt: Int,
        answer: Table,
    ): JsonObject {
        val table = declared(step, answer)
        val bytes = ArrowTables.encode(table)
        // Of this send alone: another one may read other rows, and what is staged does not change.
        val ref = "runs/$run/steps/$path.$attempt.arrow"
        try {
            staging.putIfAbsent(ref, bytes)
        } catch (e: StagingRefused) {
            throw e
        } catch (e: Exception) {
            throw StagingFailed(e)
        }
        return reference(ref, table.rows.size, bytes)
    }

    /** What the journal and the protocol have of an object of the store. */
    fun reference(
        ref: String,
        rows: Int,
        bytes: ByteArray,
    ): JsonObject =
        buildJsonObject {
            put("ref", ref)
            put("rows", rows)
            put("bytes", bytes.size)
            put("sha256", sum(bytes))
        }

    /** Whether [output] is a [reference], and not a record with a column of that name: a record has texts and nulls alone. */
    fun isReference(output: JsonObject): Boolean =
        "ref" in output && (output["bytes"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull != null

    /**
     * What the store has at [reference]. An object that is not there is not coming back; a store that does not answer may still
     * have it.
     */
    fun read(
        staging: StagingStore,
        reference: JsonObject,
    ): ByteArray {
        val bytes =
            try {
                staging.get((reference.getValue("ref") as JsonPrimitive).content)
            } catch (_: NoSuchFileException) {
                throw released()
            } catch (_: NoSuchKeyException) {
                throw released()
            } catch (e: Exception) {
                log.warn("the staging store does not give {}", reference["ref"], e)
                throw AutomationException(
                    ErrorCode.CONNECTOR_UNAVAILABLE,
                    "the staging store cannot be reached; send the request again",
                )
            }
        check(sum(bytes) == (reference.getValue("sha256") as JsonPrimitive).content) {
            "the staged object ${reference["ref"]} is not what was written"
        }
        return bytes
    }

    fun released() = AutomationException(ErrorCode.STAGING_RELEASED, "the rows that the run staged have been released")

    /**
     * The one value that the set at [path] has for [of]: null when the set has no row, and a failure when it has several,
     * for nothing says which of them is meant. That is told without a read of the store. [output] is what [stage] gave, null for a step that did not run. The set
     * may be [released] already, and then it may be there or not.
     */
    fun one(
        staging: StagingStore,
        output: JsonObject?,
        of: Reference,
        named: String,
        path: String,
        released: () -> Boolean,
    ): JsonElement {
        val ref = (output?.get("ref") as? JsonPrimitive)?.content ?: return JsonNull
        val rows = output.getValue("rows").jsonPrimitive.int
        if (rows == 0) return JsonNull
        if (rows > 1) {
            throw ValueException("$named is to be one value, and the step $path answered $rows rows", FailureCode.OWN)
        }
        val gone = "$named cannot be read: the rows of the step $path are no longer kept"
        if (released()) throw ValueException(gone, FailureCode.OWN)
        val bytes =
            try {
                staging.get(ref)
            } catch (_: NoSuchFileException) {
                throw ValueException(gone, FailureCode.OWN)
            } catch (e: Exception) {
                throw StagingFailed(e)
            }
        // Another try would read the same. Bytes that are no set can also ask the decoder for any amount of memory.
        if (sum(bytes) != output["sha256"]?.jsonPrimitive?.content) {
            throw ValueException("$named cannot be read: what is stored of the step $path is broken", FailureCode.OWN)
        }
        val table = ArrowTables.decode(listOf(bytes))
        val value = table.rows.single()[table.columns.indexOfFirst { it.name == of.field }]
        // A column may have a time with a zone, which an expression never gives.
        return Values.json((value as? OffsetDateTime)?.let(ValueType::utc) ?: value, named)
    }

    private fun sum(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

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
