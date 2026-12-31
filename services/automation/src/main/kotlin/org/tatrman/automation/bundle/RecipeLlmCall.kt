// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.tatrman.automation.llm.LlmField
import org.tatrman.automation.llm.LlmShape
import org.tatrman.ttr.metadata.model.AutomationLlmCall
import org.tatrman.ttr.metadata.model.AutomationSchema
import org.tatrman.ttr.metadata.model.CallRetry
import org.tatrman.ttr.metadata.world.AutomationFingerprints
import java.time.Duration

/** One LLM call of a recipe: a call for each row of [input], and the answers as the relation [island]. */
@Serializable
data class ManifestLlmCall(
    val island: String,
    val llmCall: NamedFingerprint,
    /** The JSON schema of an answer. */
    val schema: JsonObject,
    @SerialName("in") val input: ManifestLlmInput,
    val out: ManifestLlmOutput,
) {
    val fields: List<ManifestLlmColumn> get() = out.columns.filter { it.of != KEY }

    /** Whether each field is of a kind that can be read here. */
    val readable: Boolean get() = fields.all { field(it) != null }

    /** What the answer's field [of] can be; null when the schema does not say it in a way that is known here. */
    fun field(of: ManifestLlmColumn): LlmField? =
        when (of.of) {
            FREE -> LlmField.FreeText
            CLOSED -> items(of.name)?.let(LlmField::ClosedItem)
            TEMPLATED -> schemaOf(of.name)?.let(LlmField.Template::of)
            else -> null
        }

    /** What an answer has to be. Only for a call that is [readable]. */
    fun shape(): LlmShape = LlmShape(fields.associate { it.name to checkNotNull(field(it)) }, out.rows, schema)

    private fun schemaOf(name: String): JsonObject? {
        val record = if (out.rows) schema["items"] as? JsonObject else schema
        return (record?.get("properties") as? JsonObject)?.get(name) as? JsonObject
    }

    /** The items of the closed list that the field [name] is one of; null for another field. */
    fun items(name: String): Set<String>? =
        (schemaOf(name)?.get("enum") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.toSet()
            ?.minus(UNKNOWN)

    companion object {
        const val KEY = "key"
        const val CLOSED = "closed"
        const val FREE = "free"
        const val TEMPLATED = "templated"

        /** A member of every closed list. */
        const val UNKNOWN = "unknown"
    }
}

@Serializable
data class ManifestLlmInput(
    val island: String,
    val params: List<ManifestLlmParam>,
)

/** A parameter of the prompt, and the column it is filled from. */
@Serializable
data class ManifestLlmParam(
    val name: String,
    val column: String,
    val type: String,
)

@Serializable
data class ManifestLlmOutput(
    /** Whether one text has several answers. */
    val rows: Boolean,
    val columns: List<ManifestLlmColumn>,
)

@Serializable
data class ManifestLlmColumn(
    val name: String,
    val type: String,
    /** `key` · `closed` · `free` · `templated`. */
    @SerialName("class") val of: String,
)

/** What the model's text says of an LLM call, and the manifest does not. */
data class LlmCallText(
    val model: String,
    /** With its parameters as `{name}`. */
    val prompt: String,
    /** Null when the text does not say it. */
    val sends: Int?,
    val timeout: Duration?,
)

/** Where the rows are that a call asks about. */
sealed interface TypingRows {
    /** They are read for the call alone. */
    data class Read(
        val part: ManifestPart,
    ) : TypingRows

    /** They are those of a part of the decision. */
    data class Part(
        val name: String,
    ) : TypingRows

    /** A statement over several parts finds them. */
    data class Combined(
        val combine: ManifestCombine,
    ) : TypingRows
}

/** A relation the decision reads, whose rows are an LLM's answers. */
class Typing(
    val call: ManifestLlmCall,
    val rows: TypingRows,
)

/** The LLM calls of a recipe, read from its manifest. */
internal object Typings {
    /** Those that the decision reads; what is wrong with one of them goes to [problems]. */
    fun of(
        body: RecipeBody,
        decision: ManifestCombine,
        problems: MutableList<String> = mutableListOf(),
    ): List<Typing> {
        val calls = body.recipe.llmCalls.associateBy { it.island }
        // A set that is handed to the recipe stands among the contexts too.
        val given =
            body.recipe.given
                .map { it.name }
                .toSet()
        problems +=
            (decision.contexts - calls.keys - given)
                .map { "its decision reads $it, which is the answer of no LLM call" }
        // Such a recipe is sound, and refused when it is asked for: nothing asks an LLM about a set yet.
        val ofGiven = body.recipe.asksOfGiven
        return decision.contexts.mapNotNull { calls[it] }.filter { it !in ofGiven }.mapNotNull { call ->
            val asks = "the rows that its LLM call ${call.llmCall.name} asks about"
            val output =
                body.islands
                    .filter { it.name == call.input.island }
                    .flatMap { it.outputs }
                    .singleOrNull()
            val rows = output?.let { rows(body, decision, call.input.island, it) }
            if (output == null || rows == null) {
                problems += "$asks cannot be found"
                return@mapNotNull null
            }
            val lacking =
                body.recipe.keyColumns + call.input.params.map { it.column } - output.columns.map { it.name }.toSet()
            if (lacking.isNotEmpty()) problems += "$asks have no ${lacking.joinToString()}"
            Typing(call, rows)
        }
    }

    private fun rows(
        body: RecipeBody,
        decision: ManifestCombine,
        island: String,
        output: ManifestOutput,
    ): TypingRows? {
        output.combine?.let { of ->
            return TypingRows.Combined(of).takeIf {
                body.recipe.parts
                    .map { it.name }
                    .containsAll(of.parts)
            }
        }
        val storage = output.storage ?: return null
        // The statement may be a part of the decision: the same rows are not read twice.
        val part =
            body.recipe.parts.firstOrNull {
                it.sha256 == output.sha256 && it.storage == storage && it.name in decision.parts
            }
        if (part != null) return TypingRows.Part(part.name)
        return TypingRows.Read(
            ManifestPart(
                name = island,
                storage = storage,
                file = output.file,
                sha256 = output.sha256,
                columns = output.columns,
                params = output.params,
                keyed = output.keyed,
            ),
        )
    }

    /** What [model] says of the calls the decision reads, by the relation. */
    fun texts(
        recipe: RecipePiece,
        model: AutomationSchema,
        problems: MutableList<String>,
    ): Map<String, LlmCallText> =
        recipe.decision
            ?.typings
            .orEmpty()
            .mapNotNull { typing ->
                val named = typing.call.llmCall
                val own = model.llmCalls.filter { it.qname.name == named.name }
                // Whether it is the one the recipe was compiled with, [UsedPieces] says, and once.
                val call = own.firstOrNull { fingerprint(model, it) == named.fingerprint } ?: own.singleOrNull()
                when {
                    own.isEmpty() -> problems += "its LLM call ${named.name} is not in the model"
                    call == null -> problems += "the model has several LLM calls ${named.name}, and none is its own"
                    else -> return@mapNotNull text(call, problems)?.let { typing.call.island to it }
                }
                null
            }.toMap()

    /** What the text says of [call]; null when it does not say it all, and [problems] have why. */
    fun text(
        call: AutomationLlmCall,
        problems: MutableList<String>,
    ): LlmCallText? {
        val name = call.qname.name
        val model = call.model
        val prompt = call.prompt
        val timeout = call.timeout?.let(BundleLoader::duration)
        when {
            model == null || prompt == null -> problems += "its LLM call $name names no model or has no prompt"
            call.timeout != null && timeout == null ->
                problems += "its LLM call $name has a time-out this Server cannot read"
            else -> return LlmCallText(model, prompt, sends(call.retry), timeout)
        }
        return null
    }

    /** Null for a call that names a list which is not there. */
    fun fingerprint(
        model: AutomationSchema,
        call: AutomationLlmCall,
    ): String? = runCatching { AutomationFingerprints.llmCall(call, model) }.getOrNull()

    private fun sends(retry: CallRetry?): Int? =
        when (retry) {
            null -> null
            CallRetry.None -> 1
            is CallRetry.Sends -> retry.count.coerceAtLeast(1)
        }
}
