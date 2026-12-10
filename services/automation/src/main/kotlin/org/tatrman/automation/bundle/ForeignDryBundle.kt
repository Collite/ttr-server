// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.runner.FOREIGN_FRAME_BYTES
import org.tatrman.automation.runner.ForeignFrame
import org.tatrman.ttr.metadata.world.WorldFingerprint
import org.tatrman.ttr.metadata.world.WorldResolution
import org.tatrman.ttr.metadata.world.WorldResolver
import org.tatrman.ttrp.emit.recipe.ForeignRecipeVerifier
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Verified v4-only snapshot. The normal manifest remains the exact bytes from the served checkout. */
class ForeignDryBundle private constructor(
    internal val source: String,
    internal val sourcePort: ManifestOutput,
    internal val island: String,
    internal val output: ManifestOutput,
    internal val inputName: String,
    internal val inputFrame: ForeignFrame,
    internal val outputFrame: ForeignFrame,
    internal val inputRelation: String,
    internal val outputRelation: String,
    internal val decision: String,
    internal val world: ManifestWorld,
    private val manifestText: String,
    private val files: Map<String, String>,
) {
    internal fun artifact(name: String): String = files.getValue(name)

    /** The outer digest is recomputed here and compared to the approval ledger at Open. */
    internal fun verify(
        bundle: Bundle,
        recipe: ManifestRecipe,
        coverage: (JsonObject?) -> ApprovalDependencies.Checked,
    ): ApprovalDependencies.Checked {
        val prepared = bundle.prepared
        val resolver = WorldResolver(prepared.snapshot, prepared.packageOf)
        // Open uses the deployment's short world name. Make it unambiguous in this verified snapshot.
        val name = resolver.listWorlds().single { it.name == world.qname.substringAfterLast('.') }
        // The compiler's authored world name uses the model package when present, without the world schema segment.
        val prefix = name.`package`.ifBlank { name.namespace }
        val manifestName = if (prefix.isBlank()) name.name else "$prefix.${name.name}"
        require(manifestName == world.qname) { "foreign world does not match the served model" }
        val resolved = resolver.resolve(name) as? WorldResolution.Ok ?: error("unresolved foreign world")
        require(WorldFingerprint.of(resolved.world) == world.fingerprint) { "foreign world fingerprint mismatch" }
        require(recipe.approvalDependencies == null) { "legacy writer evidence cannot authorize v4" }
        verifyPresentation(recipe)
        val sandbox = Files.createTempDirectory("automation-foreign-verify-")
        try {
            Files.writeString(sandbox.resolve("manifest.json"), manifestText)
            for ((relative, text) in files) {
                val location = sandbox.resolve(relative)
                Files.createDirectories(location.parent)
                Files.writeString(location, text)
            }
            var checked: ApprovalDependencies.Checked? = null
            ForeignRecipeVerifier.verify(sandbox, recipe.fingerprints.text) { writer ->
                val evidence = coverage(writer)
                checked = evidence
                evidence.refusal == null
            }
            return (checked ?: coverage(null)).also {
                require(it.refusal == null) { "foreign writer metadata does not match the served model" }
            }
        } finally {
            check(sandbox.toFile().deleteRecursively()) { "foreign verification snapshot cleanup failed" }
        }
    }

    private fun verifyPresentation(recipe: ManifestRecipe) {
        // v4 does not carry authored action dry-run translations. Admit the route-only labels preimage.
        val values =
            "ttrp-recipe-values/1\n" +
                recipe.parameters.sortedBy { it.name }.joinToString("") {
                    "${escape(it.name)}\t${escape(it.type)}\t${escape(it.value.orEmpty())}\n"
                }
        val labels =
            "ttrp-recipe-labels/1\n" +
                requireNotNull(recipe.roles).routes.sortedBy { it.name }.joinToString("") {
                    "${escape(it.name)}\t${escape(it.because.orEmpty())}\n"
                }
        require(Fingerprints.sha256(values) == recipe.fingerprints.values) { "foreign values fingerprint mismatch" }
        require(Fingerprints.sha256(labels) == recipe.fingerprints.labels) {
            "foreign labels fingerprint mismatch or unsupported translations"
        }
    }

    companion object {
        internal const val VERSION = 4

        internal fun load(
            directory: Path,
            manifestText: String,
            manifest: RecipeManifest,
        ): ForeignDryBundle {
            require(!Files.isSymbolicLink(directory) && manifestText.length <= FOREIGN_FRAME_BYTES)
            require(manifest.files.size in 1..32 && "manifest.json" !in manifest.files)
            val files = manifest.files.keys.associateWith { read(directory, it) }
            val raw = Json.parseToJsonElement(manifestText).jsonObject
            val execution = raw.getValue("execution").jsonObject
            require(execution.string("grain") == "per-candidate") { "foreign execution requires per-candidate grain" }
            val keys = execution.getValue("key").jsonArray.map { it.jsonPrimitive.content }
            val steps = execution.objects("steps")
            require(
                steps.map { it.string("kind") } == listOf("sql", "python", "sql"),
            ) { "unsupported foreign dry graph" }
            val (source, foreign, decision) = steps
            val sourceName = source.string("name")
            val foreignName = foreign.string("name")
            val decisionName = decision.string("name")
            require(manifest.waves == listOf(listOf(sourceName), listOf(foreignName), listOf(decisionName)))
            val recipe = requireNotNull(manifest.recipe)
            val roles = requireNotNull(recipe.roles)
            require(
                roles.candidates == sourceName &&
                    roles.decision == decisionName &&
                    roles.routes.all { it.detail.isEmpty() },
            )
            require(recipe.parts.isEmpty() && recipe.windows.isEmpty() && keys.isNotEmpty())
            require(recipe.key.map { it.substringAfterLast('.') } == keys && keys.distinct() == keys)
            val sourcePort =
                manifest.islands
                    .single { it.name == sourceName }
                    .outputs
                    .single()
            require(sourcePort.keyed && sourcePort.storage != null && source.string("schema") == "er")
            val input = foreign.objects("inputs").single()
            val output = foreign.objects("outputs").single()
            val inputRelation = input.string("relation")
            val outputRelation = output.string("relation")
            require(
                inputRelation != outputRelation &&
                    inputRelation == source.objects("outputs").single().string("relation"),
            )
            require(decision.string("engine") == "duckdb" && decision.string("invocation") == "materialized-sql")
            require(
                decision
                    .objects(
                        "inputs",
                    ).map { it.string("relation") }
                    .toSet() == setOf(inputRelation, outputRelation),
            )
            val outputFrame = ForeignFrame(Json.decodeFromString(files.getValue(output.string("schema"))), keys)
            val decisionOutputs = manifest.islands.single { it.name == decisionName }.outputs
            require(decisionOutputs.map { it.port }.toSet() == roles.routes.map { it.name }.toSet())
            for (route in roles.routes) {
                val port = decisionOutputs.single { it.port == route.name }
                require(port.keyed && port.combine == null && port.storage == null)
                require(port.columns.any { it.name == "route" } && port.columns.none { it.name == "verdict_reason" })
                val remaining =
                    FILL.replace(route.because.orEmpty()) { match ->
                        require(
                            port.columns.any { it.name == match.groupValues[1] },
                        ) { "foreign reason fill is not projected" }
                        ""
                    }
                require('{' !in remaining && '}' !in remaining) { "unsupported foreign reason template" }
            }
            return ForeignDryBundle(
                sourceName,
                sourcePort,
                foreignName,
                ManifestOutput(
                    output.string("name"),
                    output.string("file"),
                    output.string("sha256"),
                    outputFrame.columns,
                    keyed = true,
                ),
                input.string("name"),
                ForeignFrame(Json.decodeFromString(files.getValue(input.string("schema"))), keys),
                outputFrame,
                inputRelation,
                outputRelation,
                decisionName,
                requireNotNull(manifest.world),
                manifestText,
                files,
            )
        }

        private fun read(
            directory: Path,
            relative: String,
        ): String {
            val path = Path.of(relative)
            require(
                path.toString() == relative &&
                    !path.isAbsolute &&
                    '\\' !in relative &&
                    path.none { it.toString() in setOf("", ".", "..") },
            )
            var location = directory
            for (part in path) {
                location = location.resolve(part)
                require(!Files.isSymbolicLink(location)) { "foreign artifact cannot be a symbolic link" }
            }
            require(Files.isRegularFile(location, NOFOLLOW_LINKS)) { "foreign artifact is missing" }
            return Files.newInputStream(location, NOFOLLOW_LINKS).use {
                val bytes = it.readNBytes(FOREIGN_FRAME_BYTES + 1)
                require(bytes.size <= FOREIGN_FRAME_BYTES) { "foreign artifact exceeds its byte limit" }
                bytes.decodeToString(throwOnInvalidSequence = true)
            }
        }

        private fun escape(value: String): String =
            buildString {
                for (character in value) {
                    append(
                        when (character) {
                            '\\' -> "\\\\"
                            '\t' -> "\\t"
                            '\n' -> "\\n"
                            '|', ',', '=' -> "\\$character"
                            else -> character.toString()
                        },
                    )
                }
            }

        internal val FILL = Regex("\\{([A-Za-z_][A-Za-z_0-9]*)}")
    }
}

private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content

private fun JsonObject.objects(key: String) = getValue(key).jsonArray.map { it.jsonObject }
