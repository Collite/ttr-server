// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import java.time.Instant

/**
 * The fingerprints one `approvals` row covers (contracts §2): a recipe's `text` and `values` (both recorded on either
 * of its kinds, so the row names the text its values were approved under), or a program's / deployment's own `fp`.
 */
@Serializable
data class ApprovalFps(
    val text: String? = null,
    val values: String? = null,
    val fp: String? = null,
)

/** One `approvals` row as written (status `approved`). */
@Serializable
data class ApprovalRecord(
    val id: String,
    val objectKind: String,
    val obj: String,
    val kind: String,
    val fps: ApprovalFps,
    val approver: String,
    val at: String,
    val note: String? = null,
    val status: String = "approved",
    /** False when an identical `approved` row already existed and was answered instead of a new one. */
    val created: Boolean = true,
    /** D-185 (V9): the served toolchain the object was approved under; null when none is known. */
    val toolchain: String? = null,
)

/** The ledger's side of [Approver]: one transaction, serialized per (kind, object). */
fun interface ApprovalBook {
    /**
     * Answers the `approved` row of ([ApprovalRecord.kind], [ApprovalRecord.obj]) under the same fingerprint when one
     * exists; else inserts [record] and marks every other `approved` row of that kind and object `superseded`.
     */
    fun approve(record: ApprovalRecord): ApprovalRecord
}

/**
 * D-60 / D-13 / D-89 — the writes behind staleness. An approval is of what is served now: the object must be served,
 * and the fingerprint supplied must be its current one (else the kind's `409 *-stale`, nothing written). A `recipe`
 * approval needs at least one golden case (`tests/`, the manifest's `recipe.tests`; D-89, 16 §2.9) — `409
 * golden-required` ( per the Amendment 2026-11-12). The `values` kind does not (12 §E: the lighter approval). Re-approving the same fingerprint is
 * idempotent; approving a new one supersedes the old rows of that kind and object.
 */
class Approver(
    private val served: () -> Bundle?,
    private val book: ApprovalBook,
    private val now: () -> Instant,
    private val newId: () -> java.util.UUID = java.util.UUID::randomUUID,
) {
    fun approve(
        objectKind: String,
        obj: String,
        fps: ApprovalFps,
        kind: String,
        by: String,
        note: String? = null,
    ): ApprovalRecord {
        if (by.isBlank()) throw AutomationException(ErrorCode.IDENTITY, "an approval names its approver")
        val allowed = KINDS[objectKind] ?: bad("object kind must be one of ${KINDS.keys.sorted()}")
        if (kind !in allowed) bad("a $objectKind approval is of kind ${allowed.sorted().joinToString(" or ")}")
        val bundle = served() ?: throw AutomationException(ErrorCode.RECIPE, "no bundle is served")
        val current: ApprovalFps =
            when (objectKind) {
                "recipe" -> recipe(bundle, obj, kind)
                "workflow" -> {
                    val fps =
                        (
                            piece(
                                bundle,
                                obj,
                                PieceManifest.WORKFLOW,
                            ) ?: bad("no workflow $obj is served")
                        ).fingerprints
                    ApprovalFps(fps.text, fps.values, fps.text)
                }
                "deployment" ->
                    ApprovalFps(
                        fp =
                            bundle.deploymentFps[obj]
                                ?: throw AutomationException(ErrorCode.DEPLOYMENT, "no deployment $obj is served"),
                    )
                else -> ApprovalFps(fp = used(bundle, objectKind, obj))
            }
        val judged =
            when (kind) {
                "recipe", "workflow" -> "text" to (fps.text to current.text)
                "values" -> "values" to (fps.values to current.values)
                else -> kind to (fps.fp to current.fp)
            }
        val (dimension, pair) = judged
        val (supplied, served) = pair
        if (supplied != served) {
            val code =
                if (objectKind == "deployment") ErrorCode.DEPLOYMENT_STALE else ErrorCode.RECIPE_STALE
            throw AutomationException(
                code,
                "the $dimension fingerprint supplied is not the one served; nothing was approved",
                buildJsonObject {
                    put("differs", JsonArray(listOf(JsonPrimitive(dimension))))
                    putJsonObject("supplied") { put(dimension, supplied?.let(::JsonPrimitive) ?: JsonPrimitive("")) }
                    putJsonObject("current") { put(dimension, served) }
                },
            )
        }
        return book.approve(
            ApprovalRecord(
                newId().toString(),
                objectKind,
                obj,
                kind,
                current,
                by,
                now().toString(),
                note?.ifBlank { null },
                toolchain = toolchain(bundle, objectKind, obj),
            ),
        )
    }

    private fun recipe(
        bundle: Bundle,
        name: String,
        kind: String,
    ): ApprovalFps {
        val loaded = bundle.recipes[name]?.recipe
        val piece = piece(bundle, name, PieceManifest.RECIPE)
        if (loaded == null && piece == null) throw AutomationException(ErrorCode.RECIPE, "no recipe $name is served")
        if (kind == "recipe" && (loaded?.tests ?: piece?.tests).isNullOrEmpty()) {
            throw AutomationException(
                ErrorCode.GOLDEN_REQUIRED,
                "recipe $name has no golden case (tests/); a recipe approval needs at least one",
                buildJsonObject { put("recipe", name) },
            )
        }
        val fps = checkNotNull(loaded?.fingerprints ?: piece?.fingerprints)
        return ApprovalFps(fps.text, fps.values)
    }

    private fun piece(
        bundle: Bundle,
        name: String,
        kind: String,
    ): PieceManifest? = bundle.pieces[name]?.manifest?.takeIf { it.kind == kind }

    /** A rule set, a shared context and an LLM call have no bundle of their own: the pieces that use them say what they are. */
    private fun used(
        bundle: Bundle,
        kind: String,
        name: String,
    ): String =
        bundle.pieces.values
            .flatMap { it.manifest.uses }
            .filter { it.kind == kind && it.name == name }
            .map { it.fingerprint }
            .distinct()
            .let {
                it.singleOrNull()
                    ?: bad(if (it.isEmpty()) "no $kind $name is served" else "$kind $name is served twice")
            }

    /**
     * The toolchain the object (or a deployment's recipe or workflow) was compiled with, from its served manifest.
     * A stale recipe's refusal names it beside the served one's; the others record it for the history.
     */
    private fun toolchain(
        bundle: Bundle,
        objectKind: String,
        obj: String,
    ): String? {
        val piece =
            when (objectKind) {
                "deployment" ->
                    bundle.deployments[obj]?.let { bundle.programs[it.program]?.recipe }
                        ?: bundle.worlds.values
                            .flatMap { it.workflowDeployments }
                            .firstOrNull { it.qname.name == obj }
                            ?.let { it.workflow ?: it.recipe }
                else -> obj
            } ?: return null
        return (bundle.recipes[piece]?.manifest?.toolchain ?: bundle.pieces[piece]?.manifest?.toolchain)?.ifBlank {
            null
        }
    }

    private fun bad(message: String): Nothing = throw AutomationException(ErrorCode.BAD_REQUEST, message)

    companion object {
        /** The kinds by object; `personal` is not written by the Server. */
        val KINDS =
            mapOf(
                "recipe" to setOf("recipe", "values"),
                "workflow" to setOf("workflow", "values"),
                "rule_set" to setOf("rule_set"),
                "context" to setOf("context"),
                "llm_call" to setOf("llm_call"),
                "deployment" to setOf("deployment"),
            )
    }
}
