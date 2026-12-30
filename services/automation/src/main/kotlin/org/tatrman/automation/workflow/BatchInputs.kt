// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.automation.EndOfMemory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import org.tatrman.automation.byLackOfMemory
import org.tatrman.automation.runner.Table
import org.tatrman.automation.staging.StagingStore
import java.nio.ByteBuffer
import java.time.Duration

/**
 * The rows of every part that a decision without a key was made from, as one object of the staging store: a line of JSON
 * with a part's name, its columns and the number of its rows, then a line for each row, as the protocol writes values. So
 * neither side needs more than one row of it as JSON at a time.
 */
class BatchInputs(
    private val parts: Map<String, Table>,
    /** The size up to which they are kept. */
    private val maxBytes: Long,
) {
    /**
     * Stages them at [ref], and says what the step's record has of it: the reference, or that they are not kept and why. The
     * decision stands either way: nothing that goes wrong here is thrown, a lack of memory included, and it takes no longer
     * than [within].
     */
    fun stage(
        staging: StagingStore,
        ref: String,
        within: Duration,
    ): JsonObject =
        try {
            val size = parts.entries.sumOf { (name, table) -> bytes(name, table) }
            if (size > maxBytes) {
                notKept("they have $size bytes, and at most $maxBytes are kept", size)
            } else {
                val bytes = text(size.toInt())
                runBlocking {
                    withTimeout(within.toMillis()) {
                        runInterruptible(Dispatchers.IO) { staging.putIfAbsent(ref, bytes) }
                    }
                }
                StagedSets.reference(ref, parts.values.sumOf { it.rows.size }, bytes)
            }
        } catch (e: InterruptedException) {
            // Nobody waits for this step any more: another entry performs it.
            throw e
        } catch (e: ValueException) {
            notKept("${e.message}")
        } catch (e: OutOfMemoryError) {
            withoutMemory(ref, e)
        } catch (e: Exception) {
            if (e.byLackOfMemory()) {
                withoutMemory(ref, e)
            } else {
                log.warn("the rows of a decision are not kept at {}", ref, e)
                notKept("the staging store did not take them")
            }
        }

    private fun withoutMemory(
        ref: String,
        error: Throwable,
    ): JsonObject {
        try {
            log.warn("the rows of a decision are not kept at {}: the service had no memory left for them", ref, error)
            return notKept("the service had no memory left for them")
        } finally {
            EndOfMemory.tell(error)
        }
    }

    private fun bytes(
        name: String,
        table: Table,
    ): Long = JsonSize.of(head(name, table)) + 1 + table.rows.sumOf { Decisions.rowBytes(it) + 1 }

    /** Of just the [size] that was counted: to grow, or to be copied at the end, it would be in memory twice. */
    private fun text(size: Int): ByteArray {
        val out = ByteBuffer.allocate(size)

        fun line(json: JsonElement) {
            out.put(json.toString().toByteArray()).put(NEW_LINE)
        }
        for ((name, table) in parts) {
            line(head(name, table))
            table.rows.forEach { row -> line(JsonArray(row.map(Decisions::recorded))) }
        }
        check(!out.hasRemaining()) { "the rows have ${out.position()} bytes and not $size" }
        return out.array()
    }

    private fun head(
        name: String,
        table: Table,
    ): JsonObject =
        buildJsonObject {
            put("part", name)
            put(
                "columns",
                JsonArray(
                    table.columns.map {
                        JsonObject(mapOf("name" to JsonPrimitive(it.name), "type" to JsonPrimitive(it.type)))
                    },
                ),
            )
            put("rows", table.rows.size)
        }

    private fun notKept(
        why: String,
        bytes: Long? = null,
    ): JsonObject =
        buildJsonObject {
            put("notKept", true)
            bytes?.let { put("bytes", it) }
            put("why", why)
        }

    companion object {
        private val log = LoggerFactory.getLogger(BatchInputs::class.java)
        private const val NEW_LINE = '\n'.code.toByte()

        /** The parts as the decision was given them, from the bytes of the object. */
        fun tables(bytes: ByteArray): Map<String, Table> =
            buildMap {
                parts(bytes) { head, rows ->
                    val columns = RecordedDecision.columns(head)
                    val read = rows.map { RecordedDecision.row(columns, it) }.toList()
                    put(name(head), Table(columns, read))
                }
            }

        /** Gives [part] the first line of each part and its rows, which it has to read to the end. */
        internal fun parts(
            bytes: ByteArray,
            part: (JsonObject, Sequence<JsonArray>) -> Unit,
        ) = bytes.inputStream().bufferedReader().use { lines ->
            while (true) {
                val head = Json.parseToJsonElement(lines.readLine() ?: break).jsonObject
                val rows = (head.getValue("rows") as JsonPrimitive).int
                part(
                    head,
                    generateSequence { lines.readLine() }.take(rows).map { Json.parseToJsonElement(it).jsonArray },
                )
            }
        }

        internal fun name(head: JsonObject): String = (head.getValue("part") as JsonPrimitive).content
    }
}
