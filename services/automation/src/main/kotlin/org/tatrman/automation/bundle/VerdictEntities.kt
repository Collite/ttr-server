// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import org.tatrman.ttr.metadata.model.ErSchema
import org.tatrman.ttr.metadata.source.LoadedFile
import org.tatrman.ttr.parser.model.EntityDef
import java.nio.file.Path
import kotlin.io.path.relativeTo

/**
 * The entities that recipes' verdicts are written to. An entity has a package, and neither the model nor the table asks
 * for it: of two with one name the model has the one whose file comes last, and both have one table. So a second recipe
 * of the name, of another package, has to be found in the files.
 */
internal object VerdictEntities {
    /**
     * What is wrong with a new commit at [root], which has [files]: each entity of a recipe is defined once, and in the
     * bundle of that recipe.
     */
    fun findings(
        root: Path,
        files: List<LoadedFile>,
        recipes: Map<String, LoadedRecipe>,
        pieces: Map<String, LoadedPiece>,
    ): List<String> {
        fun entity(
            name: String,
            recipe: String,
        ): List<String> {
            val definitions =
                files.flatMap { file -> file.definitions.filter { it is EntityDef && it.name == name }.map { file } }
            val bundle = root.resolve(BundleLoader.AUTOMATION_DIR).resolve(recipe).resolve("$recipe.bundle")
            val (own, others) = definitions.partition { it.path.startsWith(bundle) }
            val first = own.firstOrNull()
            if (first == null) {
                val other = others.firstOrNull()?.let { " (there is one ${it.place(root)})" }.orEmpty()
                return listOf("bundle $recipe: its catalog has no entity $name$other; compile the recipe again")
            }
            return (own.drop(1) + others).map {
                "bundle $recipe: the entity $name is defined twice in this commit: ${first.place(root)} and " +
                    "${it.place(root)}. Both would write the table $name. Give one of the two recipes another name, " +
                    "or take its files out of the commit"
            }
        }
        return schemas(recipes, pieces).flatMap { (recipe, schema) ->
            listOfNotNull(schema.entity, schema.detail, schema.current).flatMap { entity(it.bare(), recipe) }
        }
    }

    /**
     * The recipes of [next] whose entity had another package in [served]. That is another recipe in the place of the
     * first, or the same one that has moved, and nothing here tells which.
     */
    fun moved(
        served: Bundle,
        next: Bundle,
    ): List<String> {
        val before = schemas(served.recipes, served.pieces)
        return schemas(next.recipes, next.pieces).mapNotNull { (recipe, schema) ->
            val was = before[recipe]?.let { served.packageOf(it) } ?: return@mapNotNull null
            val now = next.packageOf(schema) ?: return@mapNotNull null
            if (was == now) return@mapNotNull null
            "recipe $recipe: its verdicts were of the package $was and are now of $now, in the same table " +
                "${schema.entity.bare()}. If this is another recipe, give it another name. If it has moved, name the " +
                "new package in TRANSLATE_PLACED_PACKAGES"
        }
    }

    private fun schemas(
        recipes: Map<String, LoadedRecipe>,
        pieces: Map<String, LoadedPiece>,
    ): Map<String, ManifestVerdictSchema> =
        (recipes.mapValues { it.value.recipe.verdictSchema } + pieces.mapValues { it.value.verdictSchema })
            .mapNotNull { (name, schema) -> schema?.let { name to it } }
            .toMap()

    private val LoadedPiece.verdictSchema get() = recipe?.recipe?.verdictSchema

    private fun Bundle.packageOf(schema: ManifestVerdictSchema): String? {
        val entities = (model.schemas["er"] as? ErSchema)?.entities?.values.orEmpty()
        return entities.firstOrNull { it.qname.name == schema.entity.bare() }?.let { packages[it.sourceFile] }
    }

    private val LoadedFile.path get() = Path.of(storageFile.path)

    private fun LoadedFile.place(root: Path): String {
        val name = declaredPackage ?: computedPackage
        val where = if (name.isEmpty()) "in no package" else "in the package $name"
        return "$where (${if (path.startsWith(root)) path.relativeTo(root) else path})"
    }

    private fun String.bare() = removePrefix("er.entity.")
}
