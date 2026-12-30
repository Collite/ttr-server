// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.tatrman.automation.workflow.ValueType
import org.tatrman.automation.workflow.operations
import org.tatrman.ttr.metadata.model.AutomationLlmCall
import org.tatrman.ttr.metadata.model.AutomationObject
import org.tatrman.ttr.metadata.model.AutomationOperation
import org.tatrman.ttr.metadata.model.AutomationParameter
import org.tatrman.ttr.metadata.model.AutomationSchema
import org.tatrman.ttr.metadata.model.LlmFieldClass
import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.model.RowSchemaRecord
import org.tatrman.ttr.metadata.world.AutomationFingerprints
import org.tatrman.ttr.parser.model.AutoValue
import org.tatrman.ttrp.resolve.ColumnType
import org.tatrman.ttrp.rules.RuleType
import java.util.Properties

/**
 * Holds the manifests of a commit against its [model] and against each other: every piece that a manifest names stands
 * in its `uses` under one fingerprint; what the model defines has the fingerprint that is computed from it here; and a
 * recipe or a workflow has the one of its own manifest. A run is approved on these fingerprints. [packages] says the
 * package of each file.
 *
 * The text of a workflow, a recipe, a rule set and a shared context is not computed here: only the compiler can.
 */
internal class UsedPieces(
    private val model: Model,
    private val packages: Map<String, String>,
    private val pieces: Map<String, LoadedPiece>,
) {
    private val automation = model.schemas["automation"] as? AutomationSchema ?: AutomationSchema()

    /** A piece as a part of a manifest names it; [fingerprint] is null where the part has none. */
    private data class Named(
        val kind: String,
        val name: String,
        val fingerprint: String? = null,
    ) {
        override fun toString() = "${WORDS[kind] ?: kind} $name"
    }

    fun findings(): List<String> =
        pieces.values.flatMap { piece ->
            val manifest = piece.manifest
            val compiler = manifest.toolchain.ifBlank { "an unknown version" }
            val again = "compile the ${manifest.kind} again (compiled by $compiler, read here with $LIBRARY)"
            problems(piece).distinct().map { "bundle ${piece.name}: $it; $again" }
        }

    private fun problems(piece: LoadedPiece): List<String> {
        val uses =
            piece.manifest.uses
                .groupBy(
                    { Named(it.kind, it.name) },
                    { it.fingerprint },
                ).mapValues { it.value.toSet() }
        val named = named(piece)
        val problems =
            named
                .map { it.copy(fingerprint = null) }
                .distinct()
                .filter { it !in uses }
                .map { "its $it does not stand in its uses" }
                .toMutableList()
        for ((used, fingerprints) in uses) {
            val one = fingerprints.singleOrNull()
            val said = named.filter { it.kind == used.kind && it.name == used.name }.mapNotNull { it.fingerprint }
            problems +=
                when {
                    one == null -> "its $used stands in its uses with several fingerprints"
                    said.any { it != one } -> notTheOne(used)
                    else -> ofCommit(used, one) ?: continue
                }
        }
        return problems + given(piece) + values(piece, uses)
    }

    /**
     * Where a step gives a recipe a set that is not as the recipe declares it. How many digits a number may have after
     * the point is the compiler's alone to compare: the recipe's manifest does not say it, and has a float as a decimal.
     */
    private fun given(piece: LoadedPiece): List<String> =
        piece.steps.flatMap { step ->
            val recipe = step.recipe?.name
            val declared =
                pieces[recipe]
                    ?.recipe
                    ?.recipe
                    ?.given
                    .orEmpty()
                    .associateBy { it.name }
            step.given.orEmpty().flatMap { (name, from) ->
                val schema = piece.steps.firstOrNull { it.name == from }?.out?.get("schema") as? JsonObject
                val columns = schema?.get("properties") as? JsonObject
                // A step that answers no set is told where the workflow is asked for.
                if (columns == null) return@flatMap emptyList()
                declared[name]?.columns.orEmpty().mapNotNull { wanted ->
                    val column = columns[wanted.name]
                    val type = ValueType.of(column, piece.floats)
                    when {
                        column == null ->
                            "its step ${step.name} gives the recipe $recipe the set $from, " +
                                "which has no column ${wanted.name}"
                        fits(wanted.type, type, column) -> null
                        else ->
                            "its step ${step.name} gives the recipe $recipe the set $from with the column " +
                                "${wanted.name} as ${TYPES[type] ?: "a type that is not known"}, " +
                                "and the recipe has it as ${wanted.type}"
                    }
                }
            }
        }

    /** Whether a column of the type [given] can stand for one that a recipe declares as [wanted]. */
    private fun fits(
        wanted: String,
        given: ValueType?,
        column: JsonElement,
    ): Boolean =
        when (wanted) {
            "int" ->
                given == ValueType.INTEGER ||
                    (given == ValueType.NUMBER && ((column as JsonObject)["scale"] as? JsonPrimitive)?.intOrNull == 0)
            "decimal" -> given in setOf(ValueType.INTEGER, ValueType.NUMBER, ValueType.FLOAT)
            "timestamp" -> given in setOf(ValueType.TIME, ValueType.DATE)
            else -> given != null && TYPES[given] == wanted
        }

    private fun notTheOne(what: Any) = "its $what is not the one it was compiled with"

    /** Every piece that the parts of the manifest name, and what the model says those need. */
    private fun named(piece: LoadedPiece): List<Named> {
        val ofSteps =
            piece.steps.flatMap { step ->
                listOfNotNull(
                    step.recipe?.let { Named(PieceManifest.RECIPE, it.name, it.fingerprint) },
                    step.workflow?.let { Named(PieceManifest.WORKFLOW, it.name, it.fingerprint) },
                ) + step.operation?.let { listOf(Named(OPERATION, it)) + ofOperation(it) }.orEmpty()
            }
        val recipe = piece.recipe?.recipe ?: return ofSteps
        return ofSteps +
            recipe.decision.ruleSets.map { Named(RULE_SET, it.name, it.fingerprint) } +
            recipe.roles.contexts
                .mapNotNull { it.shared }
                .map { Named(CONTEXT, it.query, it.fingerprint) } +
            recipe.llmCalls.flatMap {
                listOf(Named(LLM_CALL, it.llmCall.name, it.llmCall.fingerprint)) +
                    lists(it.llmCall.name, it.llmCall.fingerprint)
            }
    }

    private fun ofOperation(name: String): List<Named> {
        val call = model.operations(name).singleOrNull()?.llmCall ?: return emptyList()
        return listOf(Named(LLM_CALL, call)) + lists(call)
    }

    /** The lists that the LLM call [name] answers from; of several with that name, the one under [fingerprint]. */
    private fun lists(
        name: String,
        fingerprint: String? = null,
    ): List<Named> {
        val calls = automation.llmCalls.filter { it.qname.name == name }
        val call = calls.singleOrNull() ?: calls.firstOrNull { fingerprint != null && ofCall(it) == fingerprint }
        return call
            ?.returns
            ?.fields
            ?.values
            .orEmpty()
            .mapNotNull {
                when (it) {
                    is LlmFieldClass.ClosedList -> Named(CLOSED_LIST, it.name)
                    is LlmFieldClass.TemplateList -> Named(TEMPLATE_LIST, it.name)
                    LlmFieldClass.FreeText -> null
                }
            }
    }

    /** What is wrong with a used piece under [fingerprint], by what the commit has; null for nothing. */
    private fun ofCommit(
        used: Named,
        fingerprint: String,
    ): String? {
        val found =
            when (used.kind) {
                OPERATION -> model.operations(used.name).map(AutomationFingerprints::operation)
                LLM_CALL -> automation.llmCalls.filter { it.qname.name == used.name }.map(::ofCall)
                CLOSED_LIST -> automation.closedLists.named(used.name).map(AutomationFingerprints::list)
                TEMPLATE_LIST -> automation.templateLists.named(used.name).map(AutomationFingerprints::list)
                PieceManifest.RECIPE, PieceManifest.WORKFLOW ->
                    // One that the commit does not have is not served, and a run that needs it is refused for that.
                    listOf(
                        (pieces[used.name]?.takeIf { it.manifest.kind == used.kind } ?: return null)
                            .manifest.fingerprints.text,
                    )
                else -> return null
            }
        return when {
            found.isEmpty() -> "its $used is not in the model"
            // Of several with one name, none is called.
            fingerprint !in found -> notTheOne(used)
            else -> null
        }
    }

    private fun <T : AutomationObject> List<T>.named(name: String) = filter { it.qname.name == name }

    /** Null for a call that names a list which is not there. */
    private fun ofCall(call: AutomationLlmCall): String? =
        runCatching { AutomationFingerprints.llmCall(call, automation) }.getOrNull()

    /** What is wrong with the `values` of [piece]; [uses] are its used pieces with their fingerprints. */
    private fun values(
        piece: LoadedPiece,
        uses: Map<Named, Set<String>>,
    ): List<String> {
        val said = piece.manifest.fingerprints.values
        val recipe = piece.recipe?.recipe
        if (recipe != null) {
            val problems = recipe.parameters.mapNotNull(::ofParameter)
            return when {
                problems.isNotEmpty() -> problems
                said !=
                    ofParameters(
                        recipe.parameters,
                    )
                -> listOf("its parameters are not the ones it was compiled with")
                else -> emptyList()
            }
        }
        val called = piece.steps.mapNotNull { it.operation }.distinct()
        val operations =
            called.map { name ->
                // One that is not the used one has its own finding.
                model
                    .operations(name)
                    .firstOrNull { AutomationFingerprints.operation(it) in uses[Named(OPERATION, name)].orEmpty() }
                    ?: return emptyList()
            }
        return if (said == ofOperations(operations)) {
            emptyList()
        } else {
            listOf("what its operations are asked with or answer is not what it was compiled with")
        }
    }

    private fun ofParameter(of: ManifestParameter): String? {
        val defined = automation.parameters.named(of.name)
        return when {
            defined.isEmpty() -> "its parameter ${of.name} is not in the model"
            defined.none { it.type.orEmpty() == of.type && text(it) == of.value } -> notTheOne("parameter ${of.name}")
            else -> null
        }
    }

    /** The compiler's `ttrp-recipe-values/1`: a line for each parameter, by name. */
    private fun ofParameters(parameters: List<ManifestParameter>): String =
        fingerprint(
            listOf("ttrp-recipe-values/1") +
                parameters.sortedBy { it.name }.map { p ->
                    listOf(p.name, p.type, p.value.orEmpty()).joinToString("\t", transform = ::escaped)
                },
        )

    /** The compiler's `ttrp-workflow-values/1`: a line for each operation, by name, with the columns it is called by. */
    private fun ofOperations(operations: List<AutomationOperation>): String =
        fingerprint(
            listOf("ttrp-workflow-values/1") +
                operations.sortedBy { it.qname.name }.map { o ->
                    val words = o.operationKind == GOLEM && o.response == null
                    val schemas =
                        listOfNotNull(columns(o, o.request), if (words) WORDS_ANSWER else columns(o, o.response))
                    "${o.qname.name} ${AutomationFingerprints.operation(o)} ${schemas.joinToString(" ")}"
                },
        )

    /** The columns of the schema [name], the one of the operation's own package first; null when it is not clear. */
    private fun columns(
        operation: AutomationOperation,
        name: String?,
    ): String? {
        val all = model.rowSchemas.values.filter { it.name == name }
        val home = packages[operation.sourceFile].orEmpty()
        return all
            .filter { it.pkg == home }
            .ifEmpty { all }
            .singleOrNull()
            ?.let(::columns)
    }

    private fun columns(schema: RowSchemaRecord): String =
        "schema ${schema.name} { " +
            schema.columns.joinToString(", ") { c ->
                val type = ColumnType.of(c.type, c.length, c.precision)?.let(RuleType::of)
                "${c.name}: $type${if (c.optional) " optional" else ""}"
            } + " }"

    private companion object {
        const val OPERATION = "operation"
        const val LLM_CALL = "llm_call"
        const val CLOSED_LIST = "closed_list"
        const val TEMPLATE_LIST = "template_list"
        const val RULE_SET = "rule_set"
        const val CONTEXT = "context"
        const val GOLEM = "golem"

        /** What an agent answers that is asked for its words. */
        const val WORDS_ANSWER = "schema words { text: text }"

        val WORDS =
            mapOf(
                LLM_CALL to "LLM call",
                CLOSED_LIST to "closed list",
                TEMPLATE_LIST to "template list",
                RULE_SET to "rule set",
                CONTEXT to "shared context",
            )

        /** A column's type as the manifest of a recipe writes it; there a float is a decimal. */
        val TYPES =
            mapOf(
                ValueType.INTEGER to "int",
                ValueType.NUMBER to "decimal",
                ValueType.FLOAT to "float",
                ValueType.BOOLEAN to "bool",
                ValueType.TEXT to "text",
                ValueType.DATE to "date",
                ValueType.TIME to "timestamp",
            )

        /** The version of the library that computes the fingerprints; the build writes it. */
        val LIBRARY: String =
            Properties()
                .apply {
                    UsedPieces::class.java.getResourceAsStream("/fingerprints.properties").use { load(it) }
                }.getProperty("version")

        fun fingerprint(lines: List<String>) = AutomationFingerprints.sha256(lines.joinToString("") { "$it\n" })

        /** A parameter's value as written. */
        fun text(parameter: AutomationParameter): String? =
            when (val v = parameter.value) {
                is AutoValue.Str -> v.raw
                is AutoValue.Num -> v.text
                is AutoValue.Bool -> v.raw.toString()
                is AutoValue.Duration ->
                    (if (v.amount % 1.0 == 0.0) v.amount.toLong().toString() else v.amount.toString()) + " ${v.unit}"
                is AutoValue.Id -> v.parts.joinToString(".")
                else -> null
            }

        fun escaped(field: String) =
            buildString {
                for (c in field) {
                    when (c) {
                        '\t' -> append("\\t")
                        '\n' -> append("\\n")
                        '\\', '|', ',', '=' -> append('\\').append(c)
                        else -> append(c)
                    }
                }
            }
    }
}
