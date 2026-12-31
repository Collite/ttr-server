// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** What the manifest of a `kind: recipe` holds beside its head, as far as this service performs it. */
@Serializable
data class RecipeBody(
    val islands: List<ManifestIsland>,
    val recipe: RecipeBlock,
)

@Serializable
data class RecipeBlock(
    /** The columns that name a candidate, each with its entity. */
    val key: List<String> = emptyList(),
    val parameters: List<ManifestParameter> = emptyList(),
    val bindings: List<ManifestBinding> = emptyList(),
    val roles: ManifestRoles,
    val objectsRead: List<String> = emptyList(),
    val parts: List<ManifestPart> = emptyList(),
    val decision: RecipeDecision,
    val llmCalls: List<ManifestLlmCall> = emptyList(),
    /** The sets that are handed to the recipe. */
    val given: List<ManifestGiven> = emptyList(),
    /** The table that the recipe's verdicts are kept in, by the entity the build made for it. */
    val verdictSchema: ManifestVerdictSchema? = null,
) {
    val keyColumns: List<String> get() = key.map { it.substringAfterLast('.') }

    /** The LLM calls that ask about the rows of a set that is [given]. No statement of the recipe finds those. */
    val asksOfGiven: List<ManifestLlmCall>
        get() = given.map { it.name }.toSet().let { names -> llmCalls.filter { it.input.island in names } }
}

/** A set that a step of a workflow answers, as the relation [name] of the recipe. */
@Serializable
data class ManifestGiven(
    val name: String,
    val columns: List<ManifestColumn> = emptyList(),
)

@Serializable
data class RecipeDecision(
    /** Empty when the recipe decides by a `switch` of its own. */
    val ruleSets: List<UsedRuleSet> = emptyList(),
    /** By the rule set. */
    val mode: Map<String, String> = emptyMap(),
    /** What decides; when it is not written, the database of this service. */
    val engine: String = DUCKDB,
) {
    /**
     * Whether a candidate has one verdict, and never more; null when a mode is not written. A table of mode `all` has one
     * for each row that matches, and a single one without a route when none does. No other rule set can use such a one,
     * so where there is one it decides.
     */
    val once: Boolean?
        get() {
            val modes = ruleSets.map { mode[it.name] }
            return if (null in modes) null else ALL !in modes
        }

    companion object {
        const val DUCKDB = "duckdb"
        private const val ALL = "all"
    }
}

/** A rule set that a recipe decides by. */
@Serializable
data class UsedRuleSet(
    val name: String,
    /** Of all that the [table] shows. */
    val fingerprint: String,
    /** Its inputs, columns, rows and routes, as the compiler wrote them; null from a compiler before 0.23.4. */
    val table: JsonObject? = null,
)

/** The verdict of a rule set: one statement, over the results of the [parts] it names. */
class DecisionIsland(
    val combine: ManifestCombine,
    val parts: List<ManifestPart>,
    /**
     * The parts that another output combines too. Such a one may join them to a candidate by something else than its key,
     * and would miss a row of another candidate: for a key they are read whole.
     */
    val combined: Set<String>,
    /** What finds the candidates; null when the manifest does not say it in a way that can be repeated. */
    val candidates: CandidateSource?,
    /** The LLM's answers that it reads beside the parts. */
    val typings: List<Typing> = emptyList(),
    /** What is read for the [typings] alone. */
    val beside: List<ManifestPart> = emptyList(),
)

/** The rows of the candidates: those of one part, or of a statement over several. */
sealed interface CandidateSource {
    data class Part(
        val name: String,
    ) : CandidateSource

    data class Combined(
        val combine: ManifestCombine,
    ) : CandidateSource
}

/** A recipe as loaded, with the text of every statement by its file. */
class RecipePiece(
    val body: RecipeBody,
    private val statements: Map<String, String>,
    /** What the model says of the LLM calls, by the relation of their answers. */
    val llmTexts: Map<String, LlmCallText> = emptyMap(),
) {
    val recipe: RecipeBlock get() = body.recipe

    /** Null for a recipe without a rule set. */
    val decision: DecisionIsland? =
        if (recipe.decision.ruleSets.isEmpty()) null else island(body)

    fun statement(file: String): String = statements.getValue(file)

    fun with(llmTexts: Map<String, LlmCallText>) = RecipePiece(body, statements, llmTexts)

    /** The key's columns, each with the type the candidates have it in; null when they say none. */
    val keyTypes: Map<String, String?>
        get() {
            val columns =
                body.islands
                    .filter { it.name == recipe.roles.candidates }
                    .flatMap { it.outputs }
                    .flatMap { it.columns }
            return recipe.keyColumns.associateWith { name -> columns.firstOrNull { it.name == name }?.type }
        }

    internal companion object {
        /** Every statement the manifest names, with its checksum. */
        fun files(body: RecipeBody): List<Pair<String, String>> =
            (
                body.islands.flatMap { it.outputs }.flatMap { o ->
                    listOfNotNull(o.file to o.sha256, o.combine?.let { it.file to it.sha256 })
                } + body.recipe.parts.map { it.file to it.sha256 }
            ).distinct()

        /** Why the decision of a rule set could not be performed as the manifest has it. */
        fun problems(body: RecipeBody): List<String> {
            if (body.recipe.decision.ruleSets
                    .isEmpty()
            ) {
                return emptyList()
            }
            val combine = verdict(body) ?: return listOf("the decision of its rule set has no single statement")
            val parts = body.recipe.parts.map { it.name }
            val problems =
                combine.parts
                    .filter { it !in parts }
                    .map { "its decision reads the part $it, which is not there" }
                    .toMutableList()
            Typings.of(body, combine, problems)
            return problems
        }

        private fun verdict(body: RecipeBody): ManifestCombine? =
            body.islands
                .filter { it.name == body.recipe.roles.decision }
                .flatMap { it.outputs }
                .singleOrNull()
                ?.combine

        private fun island(body: RecipeBody): DecisionIsland {
            val combine = checkNotNull(verdict(body))
            val typings = Typings.of(body, combine)
            return DecisionIsland(
                combine,
                combine.parts.map { name -> body.recipe.parts.first { it.name == name } },
                body.islands
                    .filter { it.name != body.recipe.roles.decision }
                    .flatMap { it.outputs }
                    .flatMap { it.combine?.parts.orEmpty() }
                    .toSet(),
                candidates(body, combine.parts),
                typings,
                typings
                    .flatMap { typing ->
                        when (val rows = typing.rows) {
                            is TypingRows.Read -> listOf(rows.part)
                            is TypingRows.Part -> emptyList()
                            is TypingRows.Combined ->
                                body.recipe.parts.filter { it.name in rows.combine.parts && it.name !in combine.parts }
                        }
                    }.distinct(),
            )
        }

        /** Only what the decision reads too is there to find them in. */
        private fun candidates(
            body: RecipeBody,
            read: List<String>,
        ): CandidateSource? {
            val output =
                body.islands
                    .filter { it.name == body.recipe.roles.candidates }
                    .flatMap { it.outputs }
                    .singleOrNull() ?: return null
            output.combine?.let { of -> return CandidateSource.Combined(of).takeIf { read.containsAll(of.parts) } }
            // Of one storage: the same statement is a part of the decision.
            return body.recipe.parts
                .firstOrNull { it.sha256 == output.sha256 && it.name in read }
                ?.let { CandidateSource.Part(it.name) }
        }
    }
}
