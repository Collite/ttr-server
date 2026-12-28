// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.postgres.pipeline

import com.google.protobuf.Message
import org.tatrman.plan.v1.ParameterRef
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.RowWrite

/**
 * The context that each row of a row write is translated with: the request's own, with only those parameters that the
 * row names. A row is translated by a call of its own, so with all the parameters in every call a request costs the
 * square of its rows.
 *
 * Names are compared exactly, and all bindings of a name go along in the request's order, so the translator decides as
 * it would with the whole request. A name without a binding adds nothing: the translator refuses that row.
 */
internal class RowWriteContexts(
    context: PipelineContext,
) {
    private val parameters = context.parametersList
    private val positions = parameters.indices.groupBy { parameters[it].name }
    private val shared = context.toBuilder().clearParameters().build()

    fun of(row: RowWrite): PipelineContext {
        val names = mutableSetOf<String>()
        collectNames(row, names)
        if (names.none { it in positions }) return shared
        return shared
            .toBuilder()
            .addAllParameters(names.flatMap { positions[it].orEmpty() }.sorted().map { parameters[it] })
            .build()
    }

    /** Every field is searched, so that a kind of expression added to the plan later is not missed. */
    private fun collectNames(
        message: Message,
        names: MutableSet<String>,
    ) {
        if (message is ParameterRef) names += message.name
        for (value in message.allFields.values) {
            when (value) {
                is Message -> collectNames(value, names)
                is List<*> -> value.forEach { if (it is Message) collectNames(it, names) }
            }
        }
    }
}
