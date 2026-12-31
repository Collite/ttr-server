// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.ttr.metadata.model.AutomationProgram
import org.tatrman.ttr.metadata.model.RunAsRef
import org.tatrman.ttr.metadata.model.WorkflowDeployment
import org.tatrman.ttr.metadata.model.WorkflowRunAs
import org.tatrman.ttr.metadata.model.WorldDeployment
import org.tatrman.ttr.parser.model.AutoValue
import java.security.MessageDigest

/**
 * The program and deployment fingerprints of D-60 (the recipe's `text`/`values` come with its manifest). A
 * fingerprint is `sha256:<hex>` over a canonical rendering of the object — its typed reading plus its entries
 * as authored, without source locations, so moving a `def` in its file does not move its fingerprint and
 * changing any value does.
 */
object Fingerprints {
    fun sha256(text: String): String = sha256(text.toByteArray(Charsets.UTF_8))

    fun sha256(bytes: ByteArray): String =
        "sha256:" +
            MessageDigest
                .getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }

    fun program(p: AutomationProgram): String = sha256("program ${p.qname.name} {" + entries(p.properties) + "}")

    fun deployment(d: WorldDeployment): String =
        sha256(
            listOf(
                "deployment ${d.qname.name}",
                "program=${d.program}",
                "process=null",
                "target=${d.target}",
                "run_as=${runAsWire(d.runAs)}",
                "trigger=null",
                "dry_run=${d.dryRun}",
                "enabled=${d.enabled}",
                "debug=${d.debug}",
                "ungoverned=${d.ungoverned}",
                "granularity=${d.granularity}",
                "allow_restricted_view=${d.allowRestrictedView}",
                "approval_override=${d.approvalOverride}",
                "read_ceiling=${d.readCeiling}",
                "obo_only=${d.oboOnly}",
                "{" + entries(d.properties) + "}",
            ).joinToString("\n"),
        )

    /**
     * The deployment of a workflow or a recipe: its [world], where the names it uses are declared; which of the two it
     * is of; each other property it can have, always in this order, whether it is written or not; then any other one that
     * is written, by name. The order of the text and a comment do not count. `review` names parameters whose values can
     * change without the deployment, so the values stand beside the names: [rates], by the route.
     */
    fun deployment(
        world: String,
        d: WorkflowDeployment,
        rates: Map<String, String>,
    ): String =
        sha256(
            listOfNotNull(
                "deployment ${d.qname.name}",
                "world=$world",
                d.workflow?.let { "workflow=$it" },
                d.recipe?.let { "recipe=$it" },
                "run_as=${runAsWire(d.runAs)}",
                "user=${if (d.userGatesWrites) "gates_writes" else null}",
                "deadline=${d.deadline?.let { "${number(it.amount)} ${it.unit}" }}",
                "enabled=${d.enabled}",
                "dry_run=${d.dryRun}",
                "review={${review(d.review, rates)}}",
                "target=${d.target}",
                "{" + entries(d.properties.filter { it.first !in OF_A_WORKFLOW }.sortedBy { it.first }) + "}",
            ).joinToString("\n"),
        )

    private fun review(
        parameters: Map<String, String>,
        rates: Map<String, String>,
    ): String =
        parameters.toSortedMap().entries.joinToString(", ") { (route, name) ->
            "$route: $name" + rates[route]?.let { " = $it" }.orEmpty()
        }

    private val OF_A_WORKFLOW =
        setOf("workflow", "recipe", "run_as", "user", "deadline", "enabled", "dry_run", "review", "target")

    private fun runAsWire(r: WorkflowRunAs): String =
        when (r) {
            is WorkflowRunAs.Identity -> "identity.${r.name}"
            WorkflowRunAs.OnBehalfOf -> "on_behalf_of"
            WorkflowRunAs.Caller -> "caller"
            WorkflowRunAs.Author -> "author"
        }

    fun runAsWire(r: RunAsRef): String =
        when (r) {
            RunAsRef.Caller -> "caller"
            RunAsRef.Author -> "author"
            is RunAsRef.Identity -> "identity.${r.name}"
        }

    private fun entries(e: List<Pair<String, AutoValue>>): String =
        e.joinToString("; ") { (k, v) -> "$k: ${render(v)}" }

    /** One automation value as text — the authored form, minus whitespace, comments and locations. */
    fun render(v: AutoValue): String =
        when (v) {
            is AutoValue.Str -> JsonPrimitive(v.raw).toString()
            is AutoValue.Num -> v.text
            is AutoValue.Bool -> v.raw.toString()
            is AutoValue.Null -> "null"
            is AutoValue.Id -> v.parts.joinToString(".")
            is AutoValue.Duration -> "${number(v.amount)} ${v.unit}"
            is AutoValue.Tagged -> "${v.tag} ${JsonPrimitive(v.value)}"
            is AutoValue.Call -> "${v.name} {" + v.entries.joinToString(", ") { "${it.key}: ${render(it.value)}" } + "}"
            is AutoValue.Star -> "*"
            is AutoValue.Obj -> "{" + v.entries.joinToString(", ") { "${it.key}: ${render(it.value)}" } + "}"
            is AutoValue.ListV -> "[" + v.items.joinToString(", ") { render(it) } + "]"
        }

    private fun number(d: Double): String =
        if (d % 1.0 == 0.0 &&
            d in -1e15..1e15
        ) {
            d.toLong().toString()
        } else {
            d.toString()
        }
}
