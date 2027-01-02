// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import org.tatrman.ttr.metadata.model.AutomationParameter
import org.tatrman.ttr.metadata.model.WorkflowDeployment
import org.tatrman.ttr.parser.model.AutoValue
import java.math.BigDecimal

/**
 * What share of a route's decisions a person looks at. The `review` of a deployment names a parameter for each route.
 * Its value is looked up here alone: for the fingerprint that is approved, and for the run that is drawn from.
 */
internal class ReviewRates(
    private val parameters: List<AutomationParameter>,
    /** A file as a finding names it. */
    private val shown: (String) -> String = { it },
) {
    private class Found(
        val rate: String? = null,
        val problem: String? = null,
    )

    /** Route → its rate as the model writes it. A route with a [problem][problems] is not in it. */
    fun of(deployment: WorkflowDeployment): Map<String, String> =
        buildMap { deployment.review.forEach { (route, name) -> found(name).rate?.let { put(route, it) } } }

    fun problems(deployment: WorkflowDeployment): List<String> =
        deployment.review.mapNotNull { (route, name) ->
            found(name).problem?.let { "deployment ${deployment.qname.name}: its review of the route $route: $it" }
        }

    /**
     * `review` names no package, so two parameters of one [name] are one only when their values are the same text. The
     * library refuses a name that two packages define; it does not count a file that says no package.
     */
    private fun found(name: String): Found {
        val named = parameters.filter { it.qname.name == name }
        val texts = named.map { (it.value as? AutoValue.Num)?.text }.distinct()
        val text = texts.singleOrNull()
        return when {
            named.isEmpty() -> Found(problem = "the parameter $name is not in the model")
            texts.size > 1 -> {
                val files = named.map { shown(it.sourceFile) }.distinct().sorted()
                Found(problem = "the parameter $name has several values, in ${files.joinToString(" and ")}")
            }
            text == null || !isRate(text) ->
                Found(problem = "the parameter $name is no decimal from 0 to 1 with four digits at most")
            else -> Found(rate = text)
        }
    }

    private fun isRate(text: String): Boolean {
        val rate = text.toBigDecimalOrNull() ?: return false
        // By the value and not by the text: `0.10000` and `1e-1` are both a tenth.
        return rate.signum() >= 0 && rate <= BigDecimal.ONE && rate.stripTrailingZeros().scale() <= DIGITS
    }

    private companion object {
        /** The draw has 10,000 numbers. */
        const val DIGITS = 4
    }
}
