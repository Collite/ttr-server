// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.mcp.tools

import org.tatrman.plan.v1.PlanNode
import org.tatrman.translate.v1.Language

/** A plan that only a service may send, to query directly: the public tools refuse it with [code]. */
internal enum class ServiceOnlyPlan(
    val code: String,
    val reason: String,
) {
    ROW_WRITES("row_writes_not_at_edge", "Row writes are accepted only from the service writer."),
    PROCEDURE_CALL("procedure_not_at_edge", "A procedure call is accepted only from a service."),
    ;

    companion object {
        /** What [source] is of these, or null for a read and for a source the translator will refuse itself. */
        fun of(
            source: String,
            language: Language,
        ): ServiceOnlyPlan? {
            if (language != Language.REL_NODE) return null
            val plan =
                runCatching { PlanNode.parseFrom(source.toByteArray(Charsets.ISO_8859_1)) }.getOrNull() ?: return null
            return when {
                plan.hasRowWrites() -> ROW_WRITES
                plan.hasProcedureCall() -> PROCEDURE_CALL
                else -> null
            }
        }
    }
}
