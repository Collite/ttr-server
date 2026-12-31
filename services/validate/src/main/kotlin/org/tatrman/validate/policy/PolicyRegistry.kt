// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.policy

import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode

/**
 * In-memory store of [Policy] instances. Phase 1.5 uses this with a
 * hardcoded set of fixtures (see [DefaultPolicies]). Future Section B
 * replaces the construction call with HOCON-driven loading; the registry
 * surface is stable.
 */
class PolicyRegistry(
    private val policies: List<Policy>,
    private val procedureRules: List<ProcedureRule> = emptyList(),
) {
    /**
     * The policies that apply to [table] for [caller]: the table-match covers the table AND the
     * gates admit the caller ([Policy.appliesTo]). The caller is required, not defaulted — a call
     * that forgot it would read as "a caller with no roles" and silently drop every gated policy.
     * A policy's column rules ([Policy.columnRules], DF-S02) come with it.
     */
    fun policiesFor(
        table: QualifiedName,
        caller: Caller,
    ): List<Policy> = policies.filter { matches(it.tableMatch, table) && it.appliesTo(caller) }

    /** Column-level rules (DF-S02) from every policy that applies to [table] for this caller, with their owning policy. */
    fun columnRulesFor(
        table: QualifiedName,
        caller: Caller,
    ): List<Pair<Policy, ColumnRule>> = policiesFor(table, caller).flatMap { p -> p.columnRules.map { p to it } }

    /** The rules that name [procedure] on [connection], for any caller. */
    fun procedureRulesFor(
        connection: String,
        procedure: String,
    ): List<ProcedureRule> = procedureRules.filter { it.connection == connection && it.name == procedure }

    fun size(): Int = policies.size + procedureRules.size

    /** Whether any rule on tables is loaded, for whomever. */
    fun hasTableRules(): Boolean = policies.isNotEmpty()

    /** Whether any rule on tables applies to [caller], on whichever table. */
    fun hasTableRulesFor(caller: Caller): Boolean = policies.any { it.appliesTo(caller) }

    /**
     * A rule that applies to [caller] and may turn out to cover [relation], though it does not by the model's names.
     * Null when there is none. [names] are the model's, which [relation] is one of.
     */
    fun undecidedFor(
        relation: QualifiedName,
        names: ModelNames,
        caller: Caller,
    ): Policy? = policies.firstOrNull { it.appliesTo(caller) && undecided(it.tableMatch, relation, names) }

    /**
     * The rules that may cover a relation without doing so by its name, with those that have a schema: its name is
     * covered in another one, or its schema leads to the rule's in the database.
     */
    fun rulesWithNamesakes(names: ModelNames): Map<Policy, List<QualifiedName>> =
        policies
            .associateWith { policy ->
                names.all.filter { !it.isPlaced() && undecided(policy.tableMatch, it, names) }
            }.filterValues { it.isNotEmpty() }

    /** The rules on a schema of which the model does not say what it is in the database, though it does of others. */
    fun rulesOnUnboundSchema(names: ModelNames): List<Policy> =
        policies.filter { policy ->
            (policy.tableMatch as? TableMatcher.Namespace)?.let {
                it.schemaCode == SchemaCode.DB && names.leavesOpen(it.namespace)
            } == true
        }

    /**
     * A rule on a schema may cover a relation of another one that leads to the same schema of the database. Beside
     * that, which schema a relation is read in is open in two cases: the model gives it none, or it has a namesake in
     * another one. An `exact` rule is compared by its own name, whether or not the model has its table. Neither case is
     * open for a rule on a schema in which no connection opens. A relation without a schema gets into that one only by
     * a namesake in another schema that leads there, for a connection may open in the namesake's.
     */
    private fun undecided(
        matcher: TableMatcher,
        relation: QualifiedName,
        names: ModelNames,
    ): Boolean =
        relation.schemaCode == SchemaCode.DB &&
            !matches(matcher, relation) &&
            when (matcher) {
                is TableMatcher.All -> false
                is TableMatcher.Exact ->
                    matcher.qname.schemaCode == SchemaCode.DB &&
                        matcher.qname.name.equals(relation.name, ignoreCase = true)
                is TableMatcher.Namespace -> {
                    fun leads(name: QualifiedName) = names.leadInto(matcher.namespace, name) != null
                    matcher.schemaCode == SchemaCode.DB &&
                        (
                            leads(relation) ||
                                if (matcher.onlyByName) {
                                    relation.isPlaced() && names.namesakes(relation).any(::leads)
                                } else {
                                    relation.isPlaced() || names.namesakes(relation).any { matches(matcher, it) }
                                }
                        )
                }
            }

    /** The rules that match none of [relations]. */
    fun rulesWithoutRelation(relations: Collection<QualifiedName>): List<Policy> =
        policies.filter { policy -> relations.none { matches(policy.tableMatch, it) } }

    private fun matches(
        matcher: TableMatcher,
        qname: QualifiedName,
    ): Boolean =
        when (matcher) {
            is TableMatcher.All -> true
            // A rule cannot name a package, so it covers the name in every one.
            is TableMatcher.Exact ->
                sameSchema(matcher.qname.schemaCode, matcher.qname.namespace, qname) &&
                    matcher.qname.name.equals(qname.name, ignoreCase = true)
            is TableMatcher.Namespace -> sameSchema(matcher.schemaCode, matcher.namespace, qname)
        }

    private fun sameSchema(
        schemaCode: SchemaCode,
        namespace: String,
        qname: QualifiedName,
    ): Boolean = schemaCode == qname.schemaCode && namespace.equals(qname.namespace, ignoreCase = true)
}

/**
 * Canonical v1.5 fixture policies. Used by Validator integration tests and as the default
 * registry contents until HOCON-driven storage lands.
 *
 * Two named lists:
 *   - [core] is the DB-only baseline (just `tenant_isolation`). UNGATED here, unlike the shipped
 *     `policies/policies.conf`, whose `subject-attribute = "tenant_id"` leaves a caller without a
 *     tenant alone: these fixtures exercise the predicate and the fail-closed refusal of a caller it
 *     cannot be evaluated for. `ShippedPoliciesSpec` loads the shipped file itself.
 *   - [all] adds the [erCustomerRegionIsolation] demo policy on top — useful for ER-flow
 *     fixtures (validator pass-1 + dispatch end-to-end) and any test that wants the full set.
 *
 * Tests that don't care about the ER demo should use [core]; tests that exercise the ER
 * security path (Validator pass 1, `wrapScans` over `ScanNode(ER, ...)`) should use [all].
 */
object DefaultPolicies {
    val tenantIsolation: Policy =
        Policy(
            id = "tenant_isolation",
            tableMatch = TableMatcher.Namespace(schemaCode = SchemaCode.DB, namespace = "dbo"),
            predicate =
                PolicyPredicate.Eq(
                    column = "tenant_id",
                    value = PolicyValue.UserAttribute("tenant_id"),
                ),
            description = "Restrict rows to the calling user's tenant",
        )

    val erCustomerRegionIsolation: Policy =
        Policy(
            id = "er_customer_region_isolation",
            tableMatch = TableMatcher.Namespace(schemaCode = SchemaCode.ER, namespace = "entity"),
            predicate =
                PolicyPredicate.Eq(
                    column = "region",
                    value = PolicyValue.UserAttribute("region"),
                ),
            description = "Restrict customer entities to the caller's region",
        )

    /** DB-only production baseline. */
    val core: List<Policy> = listOf(tenantIsolation)

    /** Production baseline + ER demo fixture (for tests and dev). */
    val all: List<Policy> = core + erCustomerRegionIsolation
}
