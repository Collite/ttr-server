// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import kotlinx.serialization.SerializationException
import org.tatrman.automation.identity.AuthorMap
import org.tatrman.ttr.metadata.model.Model
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * The service refuses the bundles of version 3. What evaluates a recipe is still there and is specified on them, so this
 * loader reads them as the service did.
 */
class RecipeLoader(
    authorMap: AuthorMap,
    clock: Clock = Clock.systemUTC(),
) : BundleLoader(authorMap, clock, Duration.ofSeconds(120), emptyList()) {
    override fun reconciled(
        automationRoot: Path,
        model: Model,
    ): Model = ProgramData.addTo(automationRoot, model)

    override fun recipes(
        automationRoot: Path,
        findings: MutableList<String>,
    ): Map<String, LoadedRecipe> {
        if (!automationRoot.isDirectory()) return emptyMap()
        val out = sortedMapOf<String, LoadedRecipe>()
        Files.list(automationRoot).use { dirs ->
            for (dir in dirs.sorted().toList()) {
                val bundleDir = dir.resolve("${dir.name}.bundle")
                if (!dir.isDirectory() || !bundleDir.isDirectory()) continue
                loadRecipe(dir.name, bundleDir, findings)?.let { out[it.name] = it }
            }
        }
        return out
    }

    private fun loadRecipe(
        name: String,
        bundleDir: Path,
        findings: MutableList<String>,
    ): LoadedRecipe? {
        val where = "bundle $name"
        val manifestFile = bundleDir.resolve("manifest.json")
        if (!Files.isRegularFile(manifestFile)) {
            findings += "$where: no manifest.json"
            return null
        }
        val manifestBytes = Files.readAllBytes(manifestFile)
        val manifestText = manifestBytes.decodeToString()
        val manifest =
            try {
                RecipeManifest.parse(manifestText)
            } catch (e: SerializationException) {
                findings += "$where: manifest.json is not a manifest (${e.message?.lineSequence()?.first()})"
                return null
            } catch (e: IllegalArgumentException) {
                findings += "$where: manifest.json is not a manifest (${e.message?.lineSequence()?.first()})"
                return null
            }
        if (manifest.schemaVersion != RecipeManifest.SCHEMA_VERSION) return null
        val recipe = manifest.recipe
        if (recipe == null) {
            findings += "$where: the manifest carries no `recipe` block"
            return null
        }
        if (recipe.name != name) findings += "$where: the manifest's recipe is ${recipe.name}"
        val statements = linkedMapOf<String, String>()
        val files = mutableListOf<Triple<String, String, String>>()
        for (island in manifest.islands) {
            if (island.outputs.isEmpty()) files += Triple(island.name, island.file, island.sha256)
            for (o in island.outputs) {
                files += Triple(island.name, o.file, o.sha256)
                o.combine?.let { c ->
                    files += Triple(island.name + " combine", c.file, c.sha256)
                    for (part in c.parts) {
                        if (recipe.parts.none { it.name == part }) {
                            findings += "$where: island ${island.name} — combine names unknown part $part"
                        }
                    }
                }
            }
        }
        for (p in recipe.parts) files += Triple("part ${p.name}", p.file, p.sha256)
        if (recipe.parts
                .map { it.name }
                .distinct()
                .size !=
            recipe.parts.size
        ) {
            findings += "$where: duplicate part names"
        }
        for ((owner, relative, hash) in files.distinct()) {
            val file = bundleDir.resolve(relative).normalize()
            if (!file.startsWith(bundleDir) || !Files.isRegularFile(file)) {
                findings += "$where: island $owner — $relative is missing"
                continue
            }
            val text = file.readText()
            if (hash.isNotEmpty() && Fingerprints.sha256(text) != hash) {
                findings += "$where: island $owner — $relative does not match its sha256"
                continue
            }
            statements[relative] = text
        }
        return LoadedRecipe(name, manifest, recipe, statements, manifestFile = ManifestFile(manifestBytes))
    }
}
