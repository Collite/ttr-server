// SPDX-License-Identifier: Apache-2.0
package org.tatrman.resolver.pipeline

import org.tatrman.fuzzy.v1.FuzzyMatch
import org.tatrman.fuzzy.v1.SourceTag
import org.tatrman.fuzzy.v1.TargetClass
import org.tatrman.nlp.v1.Token

/**
 * **Under a negated verb no value label is bound, by its written form neither.**
 *
 * „Kolik stížností na doručení nemáme?“ asks about what is NOT there, and a label restricts to what is: bound, it gives
 * the rows the question excludes. Left open, the word goes on with the whole sentence, as every open word does. Names of
 * entities, attributes and measures are bound as ever, for a negation does not change what is spoken of.
 *
 * Read by every place that may bind a label to a word of the question: [ValueLabels] and [LookupRounds].
 *
 * It errs only towards „open“: a label that stood rightly beside a negated verb („nemá fakturu po splatnosti“) stays
 * open too.
 */
internal object NegatedVerb {
    private const val PREFIX = "ne"
    private val HELPERS = setOf("aux", "cop")
    private val VERBS = setOf("VERB", "AUX")

    /** A verb whose argument is a clause: its negation is the clause's too („nemohly být doručeny“). */
    private val CARRIED_ON = setOf("xcomp", "ccomp", "conj")

    /**
     * Whether the verb that the word at [head] belongs to is negated: looked for from the word upwards, until the
     * first word that is a verb or has an auxiliary or a copula. Without a tree any negated verb of the question counts.
     */
    fun over(
        head: Int,
        tokens: List<Token>,
    ): Boolean {
        if (tokens.none { it.depHead > 0 }) return tokens.any { it.upos in VERBS && negated(it) }
        var at = head
        val seen = mutableSetOf<Int>()
        while (at in tokens.indices && seen.add(at)) {
            val token = tokens[at]
            val helpers = tokens.filter { it.depHead == at + 1 && it.depRelation.substringBefore(':') in HELPERS }
            val particle = tokens.any { it.depHead == at + 1 && it.upos == "PART" && it.featsMap["Polarity"] == "Neg" }
            val verb = token.upos in VERBS
            if (particle || helpers.any(::negated) || (verb && negated(token))) return true
            if ((verb || helpers.isNotEmpty()) && token.depRelation.substringBefore(':') !in CARRIED_ON) return false
            at = token.depHead - 1
        }
        return false
    }

    /** A row that is a value label, declared or learned; a data member is the matcher's own affair. */
    fun forbids(match: FuzzyMatch): Boolean =
        match.source != SourceTag.MEMBER && match.targetClass == TargetClass.TARGET_CLASS_MEMBER

    private fun negated(token: Token): Boolean =
        when (token.featsMap["Polarity"]) {
            "Neg" -> true
            "Pos" -> false
            else -> token.text.lowercase().startsWith(PREFIX) && !token.lemma.lowercase().startsWith(PREFIX)
        }
}
