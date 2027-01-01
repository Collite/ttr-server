// SPDX-License-Identifier: Apache-2.0
package org.tatrman.resolver.pipeline

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import org.tatrman.fuzzy.v1.BatchMatchRequest
import org.tatrman.fuzzy.v1.FuzzyMatch
import org.tatrman.fuzzy.v1.FuzzyMatchResponse
import org.tatrman.fuzzy.v1.SpanQuery
import org.tatrman.fuzzy.v1.WordForm
import org.tatrman.nlp.v1.AnalyzeResponse
import org.tatrman.nlp.v1.Token
import org.tatrman.resolver.client.FuzzyClient
import org.tatrman.resolver.model.ResolverRegistry
import org.tatrman.resolver.model.ResolverThresholds
import org.tatrman.resolver.model.conceptFacts
import org.tatrman.resolver.model.kindsByRef
import org.tatrman.resolver.model.memberEntityByCategory
import org.tatrman.resolver.model.ownersByRef
import org.tatrman.resolver.model.reachByRef
import org.tatrman.text.Normalization.fold

/**
 * **A word is asked among the value labels of the entity that the question names with it, as written and in its base
 * form.**
 *
 * A model names the stored values of an attribute with labels (`complaint_type`: `Kvalita`, `Cena`), and a question
 * names them in the case it needs: „Kolik stížností na kvalitu máme?“, „ztracených zákazníků“. The matcher holds a label
 * to its written form, and [LemmaLookup] asks the base form of an object's name only, so such a word stayed a gap and the
 * count was of everything.
 *
 * **Which labels.** Those of what the word's governor is BOUND to, never the whole estate's: a label is an everyday word
 * (`cena`, `otevřená`), and without the entity it says nothing. The governor is the word it hangs from by a value
 * relation, or the noun it stands in front of as an adjective. An entity lends the labels of all its attributes, an
 * attribute its own, a measure those of the entity it is counted over, an operator none.
 *
 * **Who goes first.** Only a span that nothing else has read is asked, after the gate. A name of something else wins too:
 * a word the lexicon knows as anything but a label, in either form, is left as it is. The written form is an exact
 * hit, the base form at most an alias ([LemmaLookup.stamp]), so the written form wins. One text on two attributes of
 * the entity is a tie like any other, and is asked about. A whole label of several words wins over a SHORTER name
 * inside it, „zákazníků vlastních prodejen“ ([Ask.around]); its words belong to the label then.
 *
 * **The base form keeps the negation and the degree** ([baseForm]). An analyser gives `úspěšný` for `neúspěšných` and
 * `vysoký` for `nejvyšší`: the opposite, and another word. Only ONE word has a base form here, as in [LemmaLookup]; a
 * label of several words is met as it is written ([phrasesOf]). Where the question asks for something else than
 * what the label names, nothing is asked ([LabelRefusal]).
 *
 * A miss leaves the gap it found. Off with the lookup rung, bounded by its budget, and a matcher that fails or is slow
 * leaves the question as it was.
 */
object ValueLabels {
    private val log = LoggerFactory.getLogger(ValueLabels::class.java)

    /** An adjective in front of its noun: the one relation beside the value relations by which a label hangs. */
    private const val ADJECTIVE = "amod"

    /** What stands in front of a phrase and is no part of its name, unless the name was written with it. */
    private val LEADING = setOf("case", "det", "punct", "mark", "cc")
    private const val CONJUNCT = "conj"
    private const val NEGATION = "ne"
    private const val SUPERLATIVE = "nej"

    /** What a Czech adjective changes at its end, and the shortest rest that still tells a word. */
    private const val ENDING = 1
    private const val SHORTEST_STEM = 4
    private const val SHORTEST_ADJECTIVE = 2

    /** What a folded comparative ends with in any case: `-ší`, `-šího`, `-ších`. */
    private val COMPARATIVE = Regex("(.+s)i(?:ho|mu|m|ch|mi)?")
    private val NO_LETTER = Regex("""[^\p{L}\p{N}]+""")

    /** A word as the matcher cuts one: what stands between two spaces. */
    private val WORD = Regex("""\S+""")

    /**
     * One span worth asking: the label categories it is asked in, the phrases around it ([phrasesOf], the longest
     * first), and its base form if it has one.
     */
    data class Ask(
        val span: GatedSpan,
        val categories: List<String>,
        val phrases: List<DomainSpanCandidate>,
        /** [wordForms] of each phrase, and of the word last. */
        val words: List<List<WordForm>>,
        val base: String?,
        /**
         * The phrases that hold a name of something else, longer than that name („vlastní prodejny“ around `prodejny`),
         * and their [wordForms]. Each is a label as a whole or not at all.
         */
        val around: List<Pair<DomainSpanCandidate, List<WordForm>>> = emptyList(),
    ) {
        /** Whether the span is open, and not a name that only a longer label may take over. */
        val open: Boolean get() = span.contenders.isEmpty()

        /** What is asked beside [around]: each phrase as written, the word as written, its base form. */
        val forms: List<String>
            get() = if (open) phrases.map { it.text } + listOfNotNull(span.candidate.text, base) else emptyList()
    }

    /** The spans read as labels, by the span each was. */
    class Found(
        private val bySpan: Map<GatedSpan, GatedSpan>,
    ) {
        val size: Int get() = bySpan.size

        /** [spans] with the labels in them. What a label of several words covers is that label, and no gap beside it. */
        fun applyTo(spans: List<GatedSpan>): List<GatedSpan> =
            spans.map { bySpan[it] ?: it }.filterNot { span ->
                bySpan.values.any { label ->
                    label !== span &&
                        label.candidate.start <= span.candidate.start &&
                        label.candidate.end >= span.candidate.end &&
                        label.candidate.text.length > span.candidate.text.length
                }
            }

        companion object {
            val NONE = Found(emptyMap())
        }
    }

    /** The label categories of a registry, by the attribute and by the entity they belong to. */
    class Labels(
        registry: ResolverRegistry,
    ) {
        private val kinds = registry.entityTypes.kindsByRef()
        private val owners = registry.entityTypes.ownersByRef()
        private val concepts = registry.entityTypes.conceptFacts()
        private val byRef: Map<String, List<String>> =
            registry.valueLabels
                .mapNotNull { ref -> DeclaredMembers.split(ref)?.let { (attribute, _) -> attribute to ref } }
                .flatMap { (attribute, ref) -> listOf(attribute to ref, DeclaredMembers.entityOf(attribute) to ref) }
                .groupBy({ it.first }, { it.second })

        val empty: Boolean get() = byRef.isEmpty()

        /** The labels a word governed by [ref] may be. */
        fun under(ref: String): List<String> {
            val target = if (concepts.isConcept(ref)) concepts.erTarget(ref) else ref
            val owner = if (kinds[target] == Binder.KIND_MEASURE) owners[target].orEmpty() else target
            return byRef[owner].orEmpty()
        }
    }

    /** What to ask about [spans], of which [governors] are the ones that may be bound to an entity. */
    fun plan(
        spans: List<GatedSpan>,
        governors: List<GatedSpan>,
        parse: AnalyzeResponse,
        text: String,
        labels: Labels,
        preps: FrameRolePreps,
    ): List<Ask> {
        val tokens = parse.tokensList
        val lang = MentionLayer.languageOf(parse)
        if (labels.empty || tokens.none { it.depHead > 0 }) return emptyList()
        return spans.mapNotNull { span ->
            if (span.candidate.headToken !in tokens.indices) return@mapNotNull null
            val governor = governorOf(span.candidate, tokens) ?: return@mapNotNull null
            if (LabelRefusal.refuses(span.candidate.headToken, tokens, preps, lang)) return@mapNotNull null
            val categories =
                governors
                    .filter {
                        covers(it.candidate, tokens[governor]) &&
                            !covers(it.candidate, tokens[span.candidate.headToken])
                    }.flatMap { it.contenders }
                    .filter { Bindings.namesModelObject(it.match) }
                    .flatMap { labels.under(it.match.targetRef) }
                    .distinct()
            if (categories.isEmpty()) return@mapNotNull null
            val phrases = phrasesOf(span.candidate, tokens, text) { t -> governors.any { it.reads(t) } }
            val words = (phrases + span.candidate).map { wordForms(it, tokens, text) }
            val around =
                phrasesOf(span.candidate, tokens, text) { false }
                    .filter { span.contenders.isNotEmpty() || it !in phrases }
                    .map { it to wordForms(it, tokens, text) }
            if (span.contenders.isNotEmpty() && around.isEmpty()) return@mapNotNull null
            Ask(span, categories, phrases, words, baseForm(span.candidate, tokens), around)
        }
    }

    /** [asks] answered: each span that is a label of its entity. */
    suspend fun find(
        fuzzy: FuzzyClient,
        asks: List<Ask>,
        registry: ResolverRegistry,
        config: LookupRoundConfig,
    ): Found {
        if (asks.isEmpty() || config.budgetMs <= 0) return Found.NONE
        val limit = registry.thresholds.maxOptions
        // Each form twice: among the entity's labels, and everywhere, where a name of something else may answer.
        val slots =
            asks.flatMap { ask ->
                (
                    ask.around.map { (phrase, words) -> phrase.text to words } +
                        ask.forms.mapIndexed { i, form -> form to ask.words.getOrNull(i).orEmpty() }
                ).flatMap { (form, words) ->
                    listOf(query(form, ask.categories, limit, words), query(form, emptyList(), limit))
                }
            }
        val response =
            try {
                withTimeoutOrNull(config.budgetMs) {
                    fuzzy.batchMatch(BatchMatchRequest.newBuilder().addAllSpans(slots).build())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("value-label lookup failed: treated as NO ANSWER, the words stay as they were", e)
                null
            }
        // A short answer is no answer either: whether a name wins would be unknown.
        if (response == null || response.resultsCount < slots.size) return Found.NONE

        // The same maps every producer hands the one binder (`SingleBinderTest`).
        val owners = registry.entityTypes.ownersByRef()
        val kinds = registry.entityTypes.kindsByRef()
        val reach = registry.entityTypes.reachByRef()
        val memberOwners = registry.entityTypes.memberEntityByCategory()
        val concepts = registry.entityTypes.conceptFacts()
        val found = LinkedHashMap<GatedSpan, GatedSpan>()
        var at = 0

        fun gate(
            rows: List<FuzzyMatch>,
            word: DomainSpanCandidate,
        ) = Binder.gate(rows, word, registry.thresholds, owners, kinds, reach, memberOwners, concepts)

        fun read(
            word: DomainSpanCandidate,
            verdict: Binder.Verdict,
        ) = GatedSpan(word.copy(residue = false), verdict.admitted, ambiguous = verdict is Binder.Ambiguous)

        for (ask in asks) {
            val around = ask.around.map { Answer(it.first.text, response.getResults(at++), response.getResults(at++)) }
            val answers = ask.forms.map { Answer(it, response.getResults(at++), response.getResults(at++)) }
            // A whole label wins over a shorter name inside it. Over one of the same words the name wins.
            val whole =
                (ask.around.map { it.first }.zip(around) + ask.phrases.zip(answers))
                    .filterNot { (_, answer) -> answer.namesSomethingElse(registry.thresholds) }
                    .map { (phrase, answer) -> phrase to gate(answer.wholeLabelsOf(ask), phrase) }
                    .firstOrNull { (_, verdict) -> verdict.admitted.isNotEmpty() }
            if (whole != null) {
                found[ask.span] = read(whole.first, whole.second)
                continue
            }
            if (!ask.open) continue
            if (answers.any { it.namesSomethingElse(registry.thresholds) }) continue
            val verdicts =
                answers.asSequence().take(ask.phrases.size + 1).mapIndexed { i, answer ->
                    val word = ask.phrases.getOrNull(i) ?: ask.span.candidate
                    val written = answer.labelsOf(ask).filterNot { opposite(word.text, it.candidate) }
                    // The base form is the single word's, and is read beside its written form.
                    val based =
                        if (word === ask.span.candidate &&
                            ask.base != null
                        ) {
                            answers.last().baseLabelsOf(ask)
                        } else {
                            emptyList()
                        }
                    word to
                        gate((written + based).distinctBy { Binder.identityKey(it) }, word)
                }
            val (word, verdict) = verdicts.firstOrNull { (_, v) -> v.admitted.isNotEmpty() } ?: continue
            // A word left out of its noun's phrase is understood now: it is no residue, and restricts as a label does.
            found[ask.span] = read(word, verdict)
        }
        return Found(found)
    }

    /** What the matcher said about one [form]: among the labels asked for, and everywhere. */
    private class Answer(
        private val form: String,
        private val scoped: FuzzyMatchResponse,
        private val everywhere: FuzzyMatchResponse,
    ) {
        fun namesSomethingElse(thresholds: ResolverThresholds): Boolean =
            everywhere.matchesList.any { !isLabel(it) && MentionRetry.knows(it, thresholds) }

        /** The rows that are labels [ask] asked for, whatever else the matcher sent. */
        fun labelsOf(ask: Ask): List<FuzzyMatch> =
            scoped.matchesList
                .filter { isLabel(it) && it.targetRef in ask.categories }
                .map { if (LemmaLookup.isLemmaHit(it)) LemmaLookup.stamp(it) else it }

        /** The labels that [form] is, word for word, as written or in their base forms. */
        fun wholeLabelsOf(ask: Ask): List<FuzzyMatch> =
            labelsOf(ask).filter { LemmaLookup.isLemmaHit(it) || fold(it.candidate) == fold(form) }

        /** The same for a base form, which has to BE the label: no typo rule is stretched over it. */
        fun baseLabelsOf(ask: Ask): List<FuzzyMatch> =
            labelsOf(ask)
                .filterNot(LemmaLookup::isLemmaHit)
                .filter { LemmaLookup.admissible(it) && fold(it.candidate) == fold(form) }
                .map(LemmaLookup::stamp)
    }

    /**
     * The one word of [candidate] in the form a dictionary writes it, its negation kept; null when it is the word as
     * written, when there are several words, or when the word is a comparative or a superlative.
     *
     * The analyser's `Polarity` and `Degree` decide. Where it says neither, the word does: `ne` or `nej` in front
     * of it and not in front of its lemma.
     */
    internal fun baseForm(
        candidate: DomainSpanCandidate,
        tokens: List<Token>,
    ): String? {
        val word =
            tokens.filter { covers(candidate, it) && !it.depRelation.startsWith("det") }.singleOrNull() ?: return null
        val lemma = word.lemma.trim()
        if (lemma.isEmpty() || lemma.any { it.isWhitespace() }) return null
        val text = word.text.lowercase()

        // „nenemocných“ has gained one over its lemma „nemocný“
        fun gained(prefix: String) = leading(prefix, text) > leading(prefix, lemma.lowercase())

        val degree = word.featsMap["Degree"]
        if (if (degree == null) gained(SUPERLATIVE) else degree != "Pos") return null
        val polarity = word.featsMap["Polarity"]
        val form = if (polarity != "Pos" && gained(NEGATION)) NEGATION + lemma else lemma
        return form.takeIf { fold(it) != fold(candidate.text) }
    }

    /**
     * [candidate] word by word with what the parse says of each, for the matcher to compare with a label's own base form.
     * Empty, and nothing is compared, when the parse gives a word no lemma, or an adjective neither negation nor degree.
     */
    internal fun wordForms(
        candidate: DomainSpanCandidate,
        tokens: List<Token>,
        text: String,
    ): List<WordForm> {
        val forms = mutableListOf<WordForm>()
        for (run in WORD.findAll(text.substring(candidate.start, candidate.end))) {
            val start = candidate.start + run.range.first
            val own = tokens.filter { it.charStart >= start && it.charEnd <= candidate.start + run.range.last + 1 }
            if (own.isEmpty() || own.any { it.lemma.isBlank() }) return emptyList()
            if (own.any {
                    it.upos == "ADJ" && "Polarity" !in it.featsMap && "Degree" !in it.featsMap
                }
            ) {
                return emptyList()
            }
            forms +=
                WordForm
                    .newBuilder()
                    .setWord(run.value)
                    .setLemma(own.joinToString(" ") { it.lemma.trim() })
                    .setPolarity(spokenFor(own, "Polarity"))
                    .setDegree(spokenFor(own, "Degree"))
                    .build()
        }
        return forms
    }

    /** The one value of a word's [tokens]: the first that is not plain, as the matcher reads a label. */
    private fun spokenFor(
        tokens: List<Token>,
        feature: String,
    ): String {
        val said = tokens.mapNotNull { it.featsMap[feature] }.filter { it.isNotEmpty() }
        return said.firstOrNull { it != "Pos" } ?: said.firstOrNull().orEmpty()
    }

    /** How many times [word] begins with [prefix], one after another. */
    private fun leading(
        prefix: String,
        word: String,
    ): Int = word.windowedSequence(prefix.length, prefix.length).takeWhile { it == prefix }.count()

    /**
     * The phrases around [candidate] that a label of several words may be written as, the longest first: its word with
     * everything that hangs from it in one run („čerpací stanice“), with and without the preposition in front
     * („po splatnosti“). A word that [read] says is bound already ends the run.
     */
    private fun phrasesOf(
        candidate: DomainSpanCandidate,
        tokens: List<Token>,
        text: String,
        read: (Token) -> Boolean,
    ): List<DomainSpanCandidate> {
        val head = candidate.headToken

        fun hangs(i: Int): Boolean {
            var at = i
            val seen = mutableSetOf<Int>()
            while (at in tokens.indices && seen.add(at)) {
                if (at == head) return true
                at = tokens[at].depHead - 1
            }
            return false
        }

        fun belongs(i: Int) = hangs(i) && !read(tokens[i])
        var first = head
        while (first > 0 && belongs(first - 1)) first--
        var last = head
        while (last < tokens.lastIndex && belongs(last + 1)) last++
        while (last > head && tokens[last].upos == "PUNCT") last--
        val bare = (first..head).first { it == head || tokens[it].depRelation !in LEADING }
        return listOf(first, bare)
            .distinct()
            .map { tokens[it].charStart to tokens[last].charEnd }
            .filter { (start, end) -> start != candidate.start || end != candidate.end }
            .map { (start, end) -> candidate.copy(text = text.substring(start, end), start = start, end = end) }
    }

    /**
     * Whether [label] has [word] in it with another negation or another degree: `Doručená` for `nedoručených`, `Nedoručená` for
     * `doručených`, `Aktivní` for `aktivnějších`, `Menší` for `nejmenších`. Told by the stem, for a label's own form is not
     * parsed here. Silent on a label that does not hold the word at all, and so on `Menší` for `malých`: they share no stem.
     */
    internal fun contradicts(
        word: Token,
        label: String,
    ): Boolean {
        val lemma = fold(word.lemma.trim())
        val text = fold(word.text)
        val negated = word.featsMap["Polarity"] != "Pos" && leading(NEGATION, text) > leading(NEGATION, lemma)
        val compared = word.featsMap["Degree"].let { it != null && it != "Pos" }
        val words = fold(label).split(NO_LETTER).filter { it.isNotEmpty() }
        if (compared) {
            val own = comparative(text) ?: text
            val theirs = words.map { comparative(it) ?: it }
            if (own in theirs) return false
            if (theirs.any { it.removePrefix(SUPERLATIVE) == own.removePrefix(SUPERLATIVE) }) return true
        }
        val stem = lemma.dropLast(ENDING)
        // The long stem keeps a noun or a preposition from a chance meeting. An adjective is what this rule is about.
        val adjective = negated || compared || word.upos == "ADJ"
        if (stem.length < if (adjective) SHORTEST_ADJECTIVE else SHORTEST_STEM) return false
        val (more, plain) = words.partition { adjective && comparedFrom(stem, it) }
        val met = plain.filter { it.startsWith(stem) || it.startsWith(NEGATION + stem) }
        if (met.isEmpty()) return more.isNotEmpty()
        val wanted = (if (negated) NEGATION else "") + stem
        return compared || met.none { it.startsWith(wanted) }
    }

    /** A folded comparative or superlative without its case ending: `levnejs` for `levnejsich`. Null for any other word. */
    private fun comparative(word: String): String? = COMPARATIVE.matchEntire(word)?.groupValues?.get(1)

    /** Whether [word] is compared, and made of [stem]: `levnejsi` and `nejlevnejsich` of `levn`. */
    private fun comparedFrom(
        stem: String,
        word: String,
    ): Boolean {
        val rest = comparative(word)?.removePrefix(SUPERLATIVE)?.removePrefix(NEGATION) ?: return false
        return rest == stem + "s" || rest == stem + "ejs"
    }

    /** Whether one of two words is the other with the negation in front: a typo rule may not bridge that. */
    private fun opposite(
        a: String,
        b: String,
    ): Boolean = fold(a) == NEGATION + fold(b) || fold(b) == NEGATION + fold(a)

    /** The token [candidate] hangs from as a value or as an adjective; a conjunct hangs where its first conjunct does. */
    private fun governorOf(
        candidate: DomainSpanCandidate,
        tokens: List<Token>,
    ): Int? {
        var at = candidate.headToken
        val seen = mutableSetOf(at)
        while (tokens[at].depRelation == CONJUNCT) {
            at = tokens[at].depHead - 1
            if (at !in tokens.indices || !seen.add(at)) return null
        }
        val relation = tokens[at].depRelation
        if (relation != ADJECTIVE && relation !in SpanProposal.GOVERNED_VALUE_RELATIONS) return null
        return (tokens[at].depHead - 1).takeIf { it in tokens.indices }
    }

    private fun GatedSpan.reads(token: Token): Boolean = contenders.isNotEmpty() && covers(candidate, token)

    private fun covers(
        candidate: DomainSpanCandidate,
        token: Token,
    ): Boolean = token.charStart >= candidate.start && token.charEnd <= candidate.end

    /** A row that is a declared value label. */
    internal fun isLabel(match: FuzzyMatch): Boolean = DeclaredMembers.of(match) != null

    private fun query(
        text: String,
        categories: List<String>,
        limit: Int,
        words: List<WordForm> = emptyList(),
    ): SpanQuery =
        SpanQuery
            .newBuilder()
            .setQuery(text)
            .addAllCategories(categories)
            .setLimit(limit)
            .addAllWordForms(words)
            .build()
}
