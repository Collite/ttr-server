// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import kotlinx.serialization.Serializable
import org.tatrman.automation.staging.StagedOutput

@Serializable
data class RouteSummary(
    val rowCount: Long,
    val ref: String,
    val detail: Map<String, String> = emptyMap(),
)

@Serializable
data class VerdictSummary(
    val routes: Map<String, RouteSummary>,
    val none: Long,
)

/** The evaluate response is also the immutable decision section recorded by the journal callback. */
@Serializable
data class EvaluationResult(
    val verdict: VerdictSummary,
    val guards: List<GuardResult>,
    val mode: String? = null,
    val warnings: List<EvaluationWarning> = emptyList(),
)

/** Non-refusing observations retained with the immutable evaluation. */
@Serializable
data class EvaluationWarning(
    val code: String,
    val port: String,
    val rows: Int,
)

/**
 * Route names are ports of the decision island in manifest v3, not separate Query statements. Execute the
 * scheduled inputs before reading those ports; reuse every staged output when evaluate overlaps a part read.
 * Count unmatched candidates by key-set difference: overlapping routes must not subtract one candidate twice.
 * The runner stages verdict_reason from v3 SQL or from the independently verified v4 route template.
 */
internal suspend fun summarizeEvaluation(runner: PartRunner): EvaluationResult {
    val recipe = runner.context.recipe.recipe
    val roles = recipe.roles
    val decision = roles?.decision
    if (decision == null) {
        require(roles?.routes.isNullOrEmpty()) { "routes require a decision island" }
        runner.all()
        return EvaluationResult(VerdictSummary(emptyMap(), 0), runner.guards)
    }
    val candidates = runner.island(requireNotNull(roles.candidates) { "decision requires candidates" }).single()
    val outputs = runner.island(decision).associateBy { it.output.port }
    val routes = roles.routes.map { it.name }
    val ports = roles.routes.flatMap { route -> listOf(route.name) + route.detail.map { "${route.name}.$it" } }
    require(ports.distinct().size == ports.size && outputs.keys == ports.toSet()) {
        "decision ports must match the declared routes and details"
    }
    require(roles.switchMode == null || roles.switchMode in setOf("exclusive", "overlapping")) {
        "unknown switch mode"
    }
    val keys = recipe.key.map { it.substringAfterLast('.') }
    require(keys.isNotEmpty() && keys.distinct().size == keys.size) { "decision requires unambiguous key columns" }
    val candidateKeys = candidates.keys(keys)
    require(candidateKeys.size == candidates.table.rows.size) { "candidate keys must be unique" }
    val selected = mutableSetOf<List<Any>>()
    val warnings = mutableListOf<EvaluationWarning>()
    val summaries =
        routes.associateWith { name ->
            val output = outputs.getValue(name)
            require(output.table.columns.any { it.name == "verdict_reason" }) { "route requires verdict_reason" }
            val routeColumn = output.table.columns.indexOfFirst { it.name == "route" }
            require(
                routeColumn < 0 || output.table.rows.all { (it[routeColumn] as? String)?.trimEnd(' ') == name },
            ) { "route column differs from its port" }
            if (routeColumn >= 0) {
                val padded = output.table.rows.count { it[routeColumn] != name }
                if (padded > 0) warnings += EvaluationWarning("route_padded", name, padded)
            }
            val routeKeys = output.keys(keys)
            require(routeKeys.size == output.table.rows.size) { "route keys must be unique" }
            require(candidateKeys.containsAll(routeKeys)) { "route contains a non-candidate key" }
            require(roles.switchMode != "exclusive" || routeKeys.none { it in selected }) { "exclusive routes overlap" }
            selected += routeKeys
            val detail =
                roles.routes.single { it.name == name }.detail.associateWith { context ->
                    val snapshot = outputs.getValue("$name.$context")
                    require(routeKeys.containsAll(snapshot.table.keyValues(keys))) { "detail contains a non-route key" }
                    val stamp = snapshot.table.columns.indexOfFirst { it.name == "route" }
                    val padded = snapshot.table.rows.count { it[stamp] != name }
                    if (padded > 0) warnings += EvaluationWarning("route_padded", "$name.$context", padded)
                    "/automation/runs/${runner.context.id}/routes/$name/details/$context"
                }
            RouteSummary(output.output.rows, output.ref, detail)
        }
    return EvaluationResult(
        VerdictSummary(summaries, (candidateKeys - selected).size.toLong()),
        runner.guards,
        roles.switchMode,
        warnings,
    )
}

private fun StagedOutput.keys(names: List<String>): Set<List<Any>> = table.keyValues(names).toSet()
