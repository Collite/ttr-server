// SPDX-License-Identifier: Apache-2.0
package org.tatrman.validate.stages

import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import org.tatrman.plan.v1.LimitOffsetNode
import org.tatrman.plan.v1.PlanNode
import org.tatrman.security.v1.ColumnRule
import org.tatrman.validate.v1.ValidationOptions
import org.slf4j.LoggerFactory
import java.util.Locale

/**
 * RULES stage. Two responsibilities:
 *
 *   1. **Column rule enforcement (DF-V01).** Reads `column_rules` from `EvaluatePoliciesResponse`
 *      (per-table `DENY` / `MASK` rules, DF-S02). A `DENY` on a `(table, column)` pair that the
 *      plan touches produces a structured `column_denied` ERROR and short-circuits the rest of
 *      the stage (the plan is dropped — the validator returns an error response with no plan).
 *      A `MASK` puts a projection right above each scan of the table, which gives the column out as the rule's
 *      `mask_expression` ([PlanWalker.maskScans]). Nothing above it has the column, so no kind of node or
 *      expression needs a case of its own.
 *
 *      Match policy: a denied `(T, c)` fires when `T` is in the plan's TableScans AND `c` appears
 *      in the plan's column references (`ColumnRef.name`, `TableScan.output_columns[*].name`,
 *      group_keys, sort_keys, aggregate args). Without RESOLVE-stage column qualification (Phase
 *      08) we can't always disambiguate which TableScan a bare `ColumnRef` belongs to — so this
 *      errs toward denying, which is the safe v1 posture. A plan of translate names every column of a table at its
 *      scan: there a `DENY` on one of them refuses each question on the table.
 *
 *      A scan that names no columns gives them all. Under a `DENY` it is refused as if it named the column; under a
 *      `MASK` as a plan that cannot be read ([PLAN_PART_UNKNOWN]), for the projection has nothing to give out.
 *
 *   2. **TopN enforcement**: cap the root limit when `options.enforce_top_n` is true. Two service
 *      numbers and one request number decide the cap:
 *        - [serviceDefault] (`validate.default-top-n`) — what a caller gets when it asks for nothing;
 *        - [serviceMax] (`validate.max-top-n`) — the ceiling a caller may ask up to;
 *        - `options.default_top_n` — what the caller asked for (0 = nothing).
 *      `cap = min(requested > 0 ? requested : serviceDefault, ceiling)`. [serviceMax] defaults to
 *      [serviceDefault], which is the older rule exactly: a caller could ask for fewer rows than the
 *      default and never more, because the default and the ceiling were one number.
 *
 *      BI (C-10) — [maxByRole] (`validate.max-top-n-by-role`, `role:rows,…`) raises the ceiling for a
 *      caller holding one of its roles: `ceiling = max(serviceMax, the caller's roles' values)`. A role
 *      only ever raises it — a caller with several roles gets the most generous one, and a value at or
 *      below [serviceMax] changes nothing. The default stays [serviceDefault] for every caller: a BI
 *      reader that asks for nothing gets what everyone gets.
 *
 *      When the cap is what bounds the plan — a limit injected where there was none, or an existing
 *      one lowered — and the caller did not ask for exactly that many, the result carries a
 *      [TOP_N_APPLIED] WARNING naming the cap and the request. Without it a capped answer is
 *      indistinguishable from a complete one. The warning is a statement about the PLAN: whether the
 *      data actually reached the cap is only known after execution, which is where `query` decides
 *      whether to pass it on.
 */
class RuleEnforcer(
    private val serviceDefault: Int = 30,
    private val serviceMax: Int = serviceDefault,
    private val maxByRole: Map<String, Int> = emptyMap(),
) {
    fun enforce(
        plan: PlanNode,
        options: ValidationOptions,
        columnRules: List<ColumnRule> = emptyList(),
        roles: List<String> = emptyList(),
    ): Result {
        val messages = mutableListOf<ResponseMessage>()

        // D-172: a write is refused under DENY/MASK, never masked into another write.
        for (node in PlanWalker.nodes(plan).filter { it.nodeCase == PlanNode.NodeCase.ROW_WRITES }) {
            for (row in node.rowWrites.rowsList) {
                val columns =
                    row.valuesList.mapTo(mutableSetOf()) { it.name } + row.readBeforeList +
                        ColumnUsage.columnNames(row.where)
                if (columnRules.any {
                        it.table == row.target &&
                            columns.any { name -> name.equals(it.column, ignoreCase = true) } &&
                            it.action in WRITE_REFUSING_ACTIONS
                    }
                ) {
                    messages +=
                        ResponseMessage
                            .newBuilder()
                            .setSeverity(Severity.ERROR)
                            .setCode("write_under_column_rule")
                            .setHumanMessage("Row write references a column restricted by DENY/MASK.")
                            .build()
                    return Result(plan, messages, true)
                }
            }
        }
        if (plan.nodeCase == PlanNode.NodeCase.ROW_WRITES) return Result(plan, messages, false)
        // No column rule and no row cap reaches a procedure: a limit over the call would make it another plan.
        if (plan.nodeCase == PlanNode.NodeCase.PROCEDURE_CALL) return Result(plan, messages, false)

        // 1. Column rule enforcement.
        val (rewritten, rejected) = applyColumnRules(plan, columnRules, messages)
        if (rejected) {
            return Result(plan = plan, messages = messages, rejected = true)
        }

        // 2. TopN.
        val withTopN =
            if (options.enforceTopN) {
                val cap = effectiveCap(options, roles)
                val (capped, bound) = applyTopN(rewritten, cap)
                val requested = options.defaultTopN
                if (bound && (requested <= 0 || requested > cap)) {
                    messages.add(topNApplied(cap, requested))
                }
                capped
            } else {
                log.debug("TopN enforcement disabled by ValidationOptions")
                rewritten
            }
        return Result(plan = withTopN, messages = messages, rejected = false)
    }

    data class Result(
        val plan: PlanNode,
        val messages: List<ResponseMessage>,
        val rejected: Boolean,
    )

    private fun applyColumnRules(
        plan: PlanNode,
        rules: List<ColumnRule>,
        messages: MutableList<ResponseMessage>,
    ): Pair<PlanNode, Boolean> {
        if (rules.isEmpty()) return plan to false
        val tables = ColumnUsage.tableQnames(plan)
        val onThePlan = rules.filter { it.table in tables }
        if (onThePlan.isEmpty()) return plan to false
        val columnNames = ColumnUsage.columnNames(plan)
        val withoutColumns = ColumnUsage.scannedWithoutColumns(plan)

        // A MASK with nothing to mask the column with withholds it like a DENY: serving it as it is
        // would be the one outcome the rule exists to prevent. (The policy engine always sends an
        // expression; this guards any other producer.)
        val withheld =
            onThePlan.filter { rule ->
                (rule.action == ColumnRule.Action.DENY || (rule.isMask() && !rule.hasMaskExpression())) &&
                    (rule.table in withoutColumns || columnNames.any { it.equals(rule.column, ignoreCase = true) })
            }
        for (rule in withheld) {
            log.warn(
                "Column rule '{}' denies access to {}.{}",
                rule.ruleId,
                rule.table.dotted(),
                rule.column,
            )
            messages +=
                error(
                    "column_denied",
                    "Query references column '${rule.column}' on table '${rule.table.dotted()}', which is " +
                        "restricted by policy.",
                )
        }
        if (withheld.isNotEmpty()) return plan to true

        val masks =
            onThePlan
                .filter { it.isMask() && it.hasMaskExpression() }
                .groupBy { it.table }
                .mapValues { (_, onTheTable) -> onTheTable.perColumn() }
        val unread = masks.keys.filter { it in withoutColumns }
        for (table in unread) {
            messages +=
                error(
                    PLAN_PART_UNKNOWN,
                    "The plan reads '${table.dotted()}' without naming its columns, and a rule masks one of them. " +
                        "Ask in SQL: a question in TransDSL or DataFrame DSL does not name them.",
                )
        }
        if (unread.isNotEmpty()) return plan to true

        return PlanWalker.maskScans(plan) { table -> masks[table].orEmpty() } to false
    }

    private fun ColumnRule.isMask() = action == ColumnRule.Action.MASK

    /** One mask for each column. Several on one are unusual: the last wins, with a warning. */
    private fun List<ColumnRule>.perColumn(): List<PlanWalker.Mask> =
        groupBy { it.column.lowercase(Locale.ROOT) }.values.map { rules ->
            val last = rules.last()
            if (rules.size > 1) {
                log.warn(
                    "Multiple MASK rules for {}.{}; using rule '{}'",
                    last.table.dotted(),
                    last.column,
                    last.ruleId,
                )
            }
            PlanWalker.Mask(last.column, last.maskExpression)
        }

    private fun error(
        code: String,
        human: String,
    ): ResponseMessage =
        ResponseMessage
            .newBuilder()
            .setSeverity(Severity.ERROR)
            .setCode(code)
            .setHumanMessage(human)
            .build()

    private fun effectiveCap(
        options: ValidationOptions,
        roles: List<String>,
    ): Int {
        val requested = options.defaultTopN
        val ceiling = maxOf(serviceMax, roles.mapNotNull(maxByRole::get).maxOrNull() ?: serviceMax)
        return minOf(if (requested > 0) requested else serviceDefault, ceiling)
    }

    /** The plan with its root limit capped, and whether the cap was what bounded it. */
    private fun applyTopN(
        plan: PlanNode,
        cap: Int,
    ): Pair<PlanNode, Boolean> {
        if (plan.nodeCase != PlanNode.NodeCase.LIMIT_OFFSET) {
            val wrapped =
                PlanNode
                    .newBuilder()
                    .setLimitOffset(
                        LimitOffsetNode
                            .newBuilder()
                            .setInput(plan)
                            .setLimit(cap.toLong()),
                    ).build()
            return wrapped to true
        }
        val existing = plan.limitOffset
        if (existing.hasLimit() && existing.limit <= cap.toLong()) {
            return plan to false
        }
        val rewritten =
            existing
                .toBuilder()
                .setLimit(cap.toLong())
        return PlanNode.newBuilder().setLimitOffset(rewritten).build() to true
    }

    private fun topNApplied(
        cap: Int,
        requested: Int,
    ): ResponseMessage {
        val asked =
            when {
                // The largest window: the Flight edge's ask, "as many rows as my ceiling allows" (BI C-10).
                requested == Int.MAX_VALUE -> "the caller asked for as many rows as its ceiling allows"
                requested > 0 -> "the caller asked for $requested"
                else -> "the caller stated no row limit, so the service default applies"
            }
        return ResponseMessage
            .newBuilder()
            .setSeverity(Severity.WARNING)
            .setCode(TOP_N_APPLIED)
            .setHumanMessage("Answer limited to $cap rows by the row cap; $asked.")
            .build()
    }

    companion object {
        private val WRITE_REFUSING_ACTIONS = setOf(ColumnRule.Action.DENY, ColumnRule.Action.MASK)

        private val log = LoggerFactory.getLogger(RuleEnforcer::class.java)

        /** A rule applies to the caller, and what the plan reads cannot be told: it has a part that is not known. */
        const val PLAN_PART_UNKNOWN = "plan_part_unknown"

        /** The code of the WARNING raised when the row cap bounds a plan below what was asked. */
        const val TOP_N_APPLIED = "top_n_applied"

        /**
         * `validate.max-top-n-by-role` (`VALIDATE_MAX_TOP_N_BY_ROLE`): `role:rows` pairs, comma-separated
         * (`kantheon-bi-reader:10000`); blank = none. A malformed entry fails the boot rather than leaving a
         * reader capped at the default without a word.
         */
        fun parseMaxByRole(raw: String): Map<String, Int> {
            val source = "validate.max-top-n-by-role (VALIDATE_MAX_TOP_N_BY_ROLE)"
            val entries = raw.split(',').map(String::trim).filter(String::isNotEmpty)
            val byRole = linkedMapOf<String, Int>()
            for (entry in entries) {
                // At the last `:`: a realm role's name may hold one itself (`ns:bi-reader:10000`).
                val role = entry.substringBeforeLast(':', "").trim()
                val rows = entry.substringAfterLast(':', "").trim().toIntOrNull()
                require(role.isNotEmpty() && rows != null && rows > 0) { "$source: '$entry' is not role:rows" }
                require(byRole.put(role, rows) == null) { "$source names $role twice" }
            }
            return byRole
        }
    }
}
