// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.grpc

import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Message
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.ParameterRef
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.Value

/**
 * BI (contracts C-11) — every parameter the plan that runs reads has a value. A `ParameterRef` whose binding in
 * `PipelineContext.parameters` is missing, or present without a value, is `parameter_unbound`: the worker would
 * bind it as NULL and answer zero rows without a word (`city = NULL` matches nothing). An explicit NULL
 * (`Value.is_null`) is a value — the caller asked for it. Run (and so RunSavedQuery) refuses; Compile does not,
 * because it reports referenced parameters (`required_parameters`) with only the current caller's values.
 * Binding names match exactly, as in the worker binder; only plan reference names are unbraced.
 *
 * The plan is read by protobuf reflection, so a parameter is found wherever an expression can hold one (a
 * projection, a filter, a join condition, a subquery, an aggregate's or a window's operands). A positional name the
 * translator could not restore (`?N`) has no name to bind by and is not checked.
 */
internal object ParameterCheck {
    const val PARAMETER_UNBOUND = "parameter_unbound"

    /**
     * What the translator names beside a parameter (`Expressions.surfaceTypeOf`), and the type that an empty value gets
     * from it. Two of the names stand for more than one type, and an empty value of the wrong one changes the answer:
     *
     *  - `float` is an exact number too. Beside one, an empty `float` makes PostgreSQL answer with a `float8`, which
     *    cuts digits. An empty `decimal` does no harm beside either.
     *  - `datetime` is a date too. Beside one, an empty `datetime` makes SQL Server answer with a `datetime2`. For
     *    `worker-postgres` a `timestamp` is the same as a `datetime`.
     *
     * `worker-mssql` knows neither `decimal` nor `timestamp` (`jdbcTypeFor` in its `ExecutePipeline.kt`) and sends both
     * as text, which takes the type beside it. Its `EmptyValueSpec` fails when that changes.
     */
    private val TYPES_OF_EMPTY =
        mapOf("text" to "text", "int" to "int", "float" to "decimal", "bool" to "bool", "datetime" to "timestamp")

    /** The names of the plan's parameters with no value, in the order the plan first reads them. */
    fun unbound(
        plan: PlanNode,
        context: PipelineContext,
    ): List<String> {
        val bindings = context.parametersList.associateBy { it.name }
        return referencedNames(plan).filter { name -> bindings[name]?.hasUsableValue() != true }
    }

    /**
     * [context] with a type for each empty value that came without one: that of what stands beside its parameter in
     * [plan] ([TYPES_OF_EMPTY]). A worker needs it, for an empty value has no kind of its own, and PostgreSQL refuses
     * an empty text beside a number.
     *
     * A declared type stays as it is, and a value that is not empty needs none. Where the plan names two types for one
     * parameter, or none, the value goes on without. The translator names none for a parameter beside two types, also
     * where both are numbers.
     */
    fun withTypesOfEmptyValues(
        plan: PlanNode,
        context: PipelineContext,
    ): PipelineContext {
        if (context.parametersList.none { it.isEmptyWithoutType() }) return context
        val named = namedTypes(plan)
        return context
            .toBuilder()
            .clearParameters()
            .addAllParameters(
                context.parametersList.map { binding ->
                    val type = named[binding.name]?.singleOrNull()?.takeIf { binding.isEmptyWithoutType() }
                    if (type == null) binding else binding.toBuilder().setType(type).build()
                },
            ).build()
    }

    /** Referenced names in plan order; types may come from this parse, values only from this caller. */
    fun required(
        plan: PlanNode,
        context: PipelineContext,
        translatedContext: PipelineContext = PipelineContext.getDefaultInstance(),
    ): List<ParameterBinding> {
        val bindings = context.parametersList.associateBy { it.name }
        val translated = translatedContext.parametersList.associateBy { it.name }
        return referencedNames(plan).map { name ->
            val own = bindings[name]
            ParameterBinding
                .newBuilder()
                .setName(name)
                .setType(own?.type ?: translated[name]?.type.orEmpty())
                .apply { if (own?.hasValue() == true) setValue(own.value) }
                .build()
        }
    }

    fun message(names: List<String>): String =
        if (names.size == 1) {
            "Parameter '${names.single()}' has no value; bind it, or send an explicit NULL."
        } else {
            "Parameters ${names.joinToString { "'$it'" }} have no value; bind them, or send an explicit NULL."
        }

    fun referencedNames(plan: PlanNode): List<String> {
        val names = LinkedHashSet<String>()

        fun visit(message: Message) {
            if (message is ParameterRef) {
                message.name
                    .unbraced()
                    .takeIf { it.isNotEmpty() && !it.startsWith("?") }
                    ?.let(names::add)
                return
            }
            message.allFields.forEach { (field, value) ->
                when {
                    field.javaType != FieldDescriptor.JavaType.MESSAGE -> Unit
                    field.isRepeated -> (value as List<*>).forEach { visit(it as Message) }
                    else -> visit(value as Message)
                }
            }
        }
        visit(plan)
        return names.toList()
    }

    private fun namedTypes(plan: PlanNode): Map<String, Set<String>> {
        val types = mutableMapOf<String, MutableSet<String>>()

        fun visit(message: Message) {
            if (message is Expression && message.hasParameter()) {
                TYPES_OF_EMPTY[message.resultType.removePrefix("unknown:")]
                    ?.let { types.getOrPut(message.parameter.name.unbraced(), ::mutableSetOf).add(it) }
                return
            }
            message.allFields.values.forEach { value ->
                when (value) {
                    is Message -> visit(value)
                    is List<*> -> value.forEach { if (it is Message) visit(it) }
                }
            }
        }
        visit(plan)
        return types
    }

    private fun ParameterBinding.isEmptyWithoutType(): Boolean = type.isBlank() && hasValue() && value.isNull

    private fun ParameterBinding.hasUsableValue(): Boolean =
        hasValue() && (value.isNull || value.vCase != Value.VCase.V_NOT_SET)

    private fun String.unbraced(): String = removePrefix("{").removeSuffix("}")
}
