// SPDX-License-Identifier: Apache-2.0
package org.tatrman.resolver.pipeline

import org.tatrman.nlp.v1.Token

/**
 * **Under a negated verb no value label is bound, by its written form neither.**
 *
 * „Kolik stížností na doručení nemáme?“ asks about what is NOT there, and a label restricts to what is: bound, it gives
 * the rows the question excludes. Left open, the word goes on with the whole sentence, as every open word does. Names of
 * entities, attributes and measures are bound as ever, for a negation does not change what is spoken of.
 *
 * One of the reasons of [LabelRefusal], which every place reads that may bind a label to a word of the question.
 *
 * It errs only towards „open“: a label that stood rightly beside a negated verb („nemá fakturu po splatnosti“) stays
 * open too.
 */
internal object NegatedVerb {
    private const val PREFIX = "ne"
    private val HELPERS = setOf("aux", "cop")
    private val VERBS = setOf("VERB", "AUX")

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
            val verb = token.upos in VERBS
            // „ne“ before a verb or a predicate; before any other word it is an exclusion ([LabelRefusal])
            val particle =
                (verb || helpers.isNotEmpty()) &&
                    tokens.any { it.depHead == at + 1 && it.upos == "PART" && it.featsMap["Polarity"] == "Neg" }
            if (particle || helpers.any(::negated) || (verb && negated(token))) return true
            if ((verb || helpers.isNotEmpty()) && !carriedOn(token, helpers.isNotEmpty())) return false
            at = token.depHead - 1
        }
        return false
    }

    /**
     * Whether the negation of the verb above is this verb's too: of an infinitive („nemohly být doručeny“), and of a
     * second one beside it („nemohli vyřešit ani přijmout“). A verb that says for itself whether it is negated ends the
     * look („Nevím, kolik máme …“, „Nechci marketing, chci …“). A participle without an auxiliary never comes here, for
     * the look goes through it („nebylo zaplaceno ani doručeno“).
     */
    private fun carriedOn(
        token: Token,
        helped: Boolean,
    ): Boolean =
        when (token.depRelation.substringBefore(':')) {
            "xcomp" -> true
            "conj" -> !helped && token.featsMap["VerbForm"] == "Inf"
            else -> false
        }

    private fun negated(token: Token): Boolean =
        when (token.featsMap["Polarity"]) {
            "Neg" -> true
            "Pos" -> false
            else -> token.text.lowercase().startsWith(PREFIX) && !token.lemma.lowercase().startsWith(PREFIX)
        }
}
