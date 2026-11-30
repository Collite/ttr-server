// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.Fingerprints
import org.tatrman.automation.bundle.LoadedRecipe
import org.tatrman.automation.bundle.ManifestParameter

/** Use the served model and security configuration for execution, even when the draft has the same declarations. */
internal fun requirePreviewBaseline(
    served: Bundle?,
    preview: Bundle,
    recipe: LoadedRecipe,
    program: String,
    deployment: String,
): Bundle {
    fun refuse(): Nothing =
        throw AutomationException(ErrorCode.BUNDLE, "preview differs from the served execution baseline")

    val baseline = served ?: refuse()
    val deployed = baseline.deployments[deployment] ?: refuse()
    val selected = preview.deployments.getValue(deployment)
    val programFp = preview.programFps.getValue(program)
    val deploymentFp = preview.deploymentFps.getValue(deployment)
    if (!deployed.enabled ||
        !deployed.debug ||
        preview.modelFp != baseline.modelFp ||
        preview.worldOf(selected) != baseline.worldOf(deployed) ||
        programFp != baseline.programFps[program] ||
        deploymentFp != baseline.deploymentFps[deployment]
    ) {
        refuse()
    }

    val approved = baseline.recipes[recipe.name] ?: refuse()
    val manifest = recipe.recipe
    val approvedManifest = approved.recipe
    // The manifest's text hash is supplied by the bundle. Verify the actual executable content too.
    if (manifest.copy(
            parameters = manifest.parameters.map { it.copy(value = null) },
            fingerprints = manifest.fingerprints.copy(values = approvedManifest.fingerprints.values),
        ) != approvedManifest.copy(parameters = approvedManifest.parameters.map { it.copy(value = null) }) ||
        recipe.manifest.copy(recipe = null, files = emptyMap()) !=
        approved.manifest.copy(recipe = null, files = emptyMap()) ||
        recipe.statements != approved.statements ||
        approved.coverage.refusal != null ||
        valuesFingerprint(approvedManifest.parameters) != approvedManifest.fingerprints.values ||
        valuesFingerprint(manifest.parameters) != manifest.fingerprints.values
    ) {
        refuse()
    }
    return baseline
}

/** Core's ttrp-recipe-values/1 byte format (recipe manifest §5.1). */
private fun valuesFingerprint(parameters: List<ManifestParameter>): String {
    fun escape(value: String): String =
        buildString {
            for (char in value) {
                when (char) {
                    '\\' -> append("\\\\")
                    '\t' -> append("\\t")
                    '\n' -> append("\\n")
                    '|', ',', '=' -> append('\\').append(char)
                    else -> append(char)
                }
            }
        }

    val canonical =
        buildString {
            appendLine("ttrp-recipe-values/1")
            for (param in parameters.sortedBy { it.name }) {
                append(escape(param.name)).append('\t')
                append(escape(param.type)).append('\t')
                appendLine(escape(param.value.orEmpty()))
            }
        }
    return Fingerprints.sha256(canonical)
}
