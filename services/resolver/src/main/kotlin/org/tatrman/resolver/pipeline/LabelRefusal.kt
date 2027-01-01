// SPDX-License-Identifier: Apache-2.0
package org.tatrman.resolver.pipeline

import org.tatrman.fuzzy.v1.FuzzyMatch
import org.tatrman.fuzzy.v1.SourceTag
import org.tatrman.fuzzy.v1.TargetClass
import org.tatrman.nlp.v1.Token

/**
 * **Where a word of the question may not be read as a value label, by its written form neither.**
 *
 * A bound label restricts to what it names. So it is wrong wherever the question asks for something else than that:
 *
 *  - **under a negated verb** ([NegatedVerb]): „stížností na doručení nemáme“;
 *  - **in an exclusion:** „bez kvality“, „kromě portálu“, „s výjimkou hypermarketů“, „ne na kvalitu“,
 *    „jiné než na cenu“. Also what stands
 *    below the excluded word („bez aktivních zákazníků“), and its pair („bez ceny a kvality“);
 *  - **as what to group by:** „podle telefonu“ asks for a breakdown and not for one value;
 *  - **as an everyday word before a noun:** „jiné stížnosti“.
 *
 * The word stays unbound then and goes on with the whole sentence, as every open word does. Names of entities, attributes
 * and measures are bound as ever. The words are data (`frame-roles.conf`). Read by every place that may bind a label to
 * a word of the question: [ValueLabels] and [LookupRounds].
 */
internal object LabelRefusal {
    private const val CONJUNCT = "conj"
    private const val CASE = "case"
    private const val FIXED = "fixed"
    private val VERBS = setOf("VERB", "AUX")
    private val NOUNS = setOf("NOUN", "PROPN")
    private val BEFORE_A_NOUN = setOf("amod", "det")

    /** Whether the word at [head] may not be a value label. */
    fun refuses(
        head: Int,
        tokens: List<Token>,
        preps: FrameRolePreps,
        lang: String,
    ): Boolean {
        if (head !in tokens.indices) return false
        return NegatedVerb.over(head, tokens) ||
            everyday(head, tokens, preps, lang) ||
            carried(head, tokens).any { groups(it, tokens, preps, lang) } ||
            excluded(head, tokens, preps, lang)
    }

    /** A row that is a value label, declared or learned; a data member is the matcher's own affair. */
    fun forbids(match: FuzzyMatch): Boolean =
        match.source != SourceTag.MEMBER && match.targetClass == TargetClass.TARGET_CLASS_MEMBER

    private fun everyday(
        head: Int,
        tokens: List<Token>,
        preps: FrameRolePreps,
        lang: String,
    ): Boolean {
        val word = tokens[head]
        return word.depRelation in BEFORE_A_NOUN &&
            word.depHead - 1 > head &&
            preps.isOther(lang, word.text, word.lemma)
    }

    private fun groups(
        at: Int,
        tokens: List<Token>,
        preps: FrameRolePreps,
        lang: String,
    ): Boolean {
        val words = preps.grouping(lang)
        return children(at, tokens).map { tokens[it] }.any {
            it.depRelation == CASE && (it.text.lowercase() in words || it.lemma.lowercase() in words)
        }
    }

    /** From the word upwards to its verb: whether it, or a word it hangs below, is what the question leaves out. */
    private fun excluded(
        head: Int,
        tokens: List<Token>,
        preps: FrameRolePreps,
        lang: String,
    ): Boolean {
        fun isOther(token: Token) = preps.isOther(lang, token.text, token.lemma)

        // „jiné stížnosti než na cenu“ leaves the price out, „víc stížností než na cenu“ only compares
        fun excludes(at: Int): Boolean {
            val (text, lemma) = tokens[at].run { text to lemma }
            return preps.isExcluding(lang, text, lemma) ||
                (preps.isThan(lang, text, lemma) && tokens.take(at).any(::isOther))
        }

        var at = head
        val seen = mutableSetOf<Int>()
        while (at in tokens.indices && tokens[at].upos !in VERBS && seen.add(at)) {
            if (at != head && excludes(at)) return true
            // A noun below the word is a phrase of its own („na kvalitu s výjimkou ceny“), unless it is a preposition.
            val marks = children(at, tokens).filter { tokens[it].depRelation == CASE || tokens[it].upos !in NOUNS }
            val fixed = marks.flatMap { children(it, tokens) }.filter { tokens[it].depRelation == FIXED }
            if ((marks + fixed).any(::excludes)) return true
            if (standsAlone(at, tokens)) return false
            at = tokens[at].depHead - 1
        }
        return false
    }

    /** The word and the first words of its pair, as far as what is said of them is said of it too. */
    private fun carried(
        head: Int,
        tokens: List<Token>,
    ): List<Int> {
        val chain = mutableListOf(head)
        while (tokens[chain.last()].depRelation == CONJUNCT && !standsAlone(chain.last(), tokens)) {
            val next = tokens[chain.last()].depHead - 1
            if (next !in tokens.indices || next in chain) break
            chain += next
        }
        return chain
    }

    /** The second of a pair with a preposition of its own: what is said of the first is not said of it („…, ale na cenu“). */
    private fun standsAlone(
        at: Int,
        tokens: List<Token>,
    ): Boolean = tokens[at].depRelation == CONJUNCT && children(at, tokens).any { tokens[it].depRelation == CASE }

    private fun children(
        at: Int,
        tokens: List<Token>,
    ): List<Int> = tokens.indices.filter { tokens[it].depHead == at + 1 }
}
