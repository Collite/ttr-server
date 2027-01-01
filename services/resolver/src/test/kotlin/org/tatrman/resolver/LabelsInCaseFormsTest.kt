// SPDX-License-Identifier: Apache-2.0
package org.tatrman.resolver

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.resolver.pipeline.FrameRolePreps
import org.tatrman.resolver.pipeline.LabelRefusal
import org.tatrman.resolver.pipeline.ValueLabels
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.tatrman.fuzzy.v1.FuzzyMatch
import org.tatrman.fuzzy.v1.SourceTag
import org.tatrman.fuzzy.v1.TargetClass
import org.tatrman.nlp.v1.AnalyzeResponse
import org.tatrman.nlp.v1.Token
import org.tatrman.resolver.LabelEstate.lines
import org.tatrman.resolver.v1.EvidenceClass

/**
 * A value label is found in the case form the question needs, under the entity the question names.
 *
 * „Kolik stížností na kvalitu máme?“ names the complaint type `Kvalita` in the accusative. The matcher holds a label to
 * its written form, and nothing asked for its base form, so the word stayed a gap and the count was of all complaints.
 * [org.tatrman.resolver.pipeline.ValueLabels] says what is asked, and under which word.
 *
 * Matcher, lexicon and resolver are the real ones ([LabelEstate]); the expectations are the whole lattice, so a word
 * that is bound to anything else, or a gap that goes silent, fails too.
 */
class LabelsInCaseFormsTest :
    StringSpec({

        afterSpec { LabelEstate.close() }

        fun linesOf(key: String) = LabelEstate.resolve(key).resolutionState.lines()

        "a label in another case is the label: „stížností na kvalitu“, „stížností na cenu“" {
            linesOf("kvalitu") shouldContainExactly
                listOf("M stížností → $COMPLAINT [SUBJECT]", "V kvalitu → $COMPLAINT.complaint_type#quality")
            linesOf("cenu") shouldContainExactly
                listOf("M stížností → $COMPLAINT [SUBJECT]", "V cenu → $COMPLAINT.complaint_type#price")
        }

        "a label written as it is declared is found as before: „stížností na doručení“" {
            linesOf("doruceni") shouldContainExactly
                listOf("M stížností → $COMPLAINT [SUBJECT]", "V doručení → $COMPLAINT.complaint_type#delivery")
        }

        "an adjective in front of its entity is its label: „ztracených zákazníků“, „aktivních zákazníků“" {
            linesOf("ztracenych") shouldContainExactly
                listOf("M ztracených → $CUSTOMER.status#lost [FILTER]", "M zákazníků → $CUSTOMER [SUBJECT]")
            linesOf("aktivnich") shouldContainExactly
                listOf("M aktivních → $CUSTOMER.status#active [FILTER]", "M zákazníků → $CUSTOMER [SUBJECT]")
        }

        "an adjective written as its label does not cost the entity its name: „naši aktivní zákazníci“" {
            val lines = linesOf("aktivni")
            lines shouldContain "M aktivní → $CUSTOMER.status#active [FILTER]"
            withClue(lines) { lines.any { it.startsWith("M zákazníci → $CUSTOMER ") } shouldBe true }
        }

        "a label under a name of several words: „prodejních objednávek z telefonu“" {
            linesOf("telefonu") shouldContainExactly
                listOf(
                    "M prodejních objednávek → er.entity.sales_order [SUBJECT]",
                    "M telefonu → er.entity.sales_order.source#phone [FILTER]",
                )
        }

        "a label reached by its base form is never an exact hit" {
            val value =
                LabelEstate
                    .resolve("kvalitu")
                    .resolutionState.valuesList
                    .single()
            val binding = value.attributionsList.single().binding
            binding.evidenceClass shouldBe EvidenceClass.EVIDENCE_CLASS_DECLARED_ALIAS
            binding.producer.algorithm.endsWith("+lemma") shouldBe true
        }

        "one text on two attributes of the entity is a choice, and each option says whose it is: „zákazníků z gastra“" {
            val response = LabelEstate.resolve("gastro")
            response.awaiting.optionsList.map { it.targetRef to it.entityTypeRef } shouldContainExactlyInAnyOrder
                listOf(
                    "$CUSTOMER.channel#horeca" to "$CUSTOMER.channel",
                    "$CUSTOMER.price_list_channel#horeca" to "$CUSTOMER.price_list_channel",
                )
        }

        "a label of several words is asked as it stands: „faktur po splatnosti“, „tras na cestě“" {
            linesOf("po-splatnosti") shouldContainExactly
                listOf("M faktur → er.entity.invoice [SUBJECT]", "V po splatnosti → er.entity.invoice.status#overdue")
            linesOf("na-ceste") shouldContainExactly
                listOf("M tras → er.entity.route [SUBJECT]", "V na cestě → er.entity.route.status#running")
        }

        "its words are one value, and no gap is left of them: „prodejen čerpací stanice“" {
            linesOf("cerpaci") shouldContainExactly
                listOf(
                    "M prodejen → er.entity.store [SUBJECT]",
                    "V čerpací stanice → er.entity.store.store_class#petrol, er.entity.store.street_type#petrol",
                    "G čerpací stanice G2_AMBIGUOUS",
                )
        }

        "a word with an adverb is not the word alone: „velmi aktivních zákazníků“" {
            linesOf("velmi-aktivnich").filter { LABEL in it } shouldBe emptyList()
        }

        "an adjective in front of a label stays a gap of its own: „na špatnou kvalitu“" {
            val lines = linesOf("minimalne")
            lines shouldContain "V kvalitu → $COMPLAINT.complaint_type#quality"
            lines shouldContain "G špatnou G1_UNBOUND"
        }

        "a label of another entity is not asked: „návštěv diskontu“ stays a gap" {
            linesOf("diskontu-gen") shouldContainExactly
                listOf("M návštěv → er.entity.visit [SUBJECT]", "V diskontu → ", "G diskontu G3_UNATTRIBUTED")
        }

        "a word no named entity governs is no label: „Jakou cenu má výrobek …“, „… na zákazníka“" {
            linesOf("jakou-cenu") shouldContainExactly
                listOf(
                    "M Jakou cenu →  []",
                    "M výrobek → er.entity.product [SUBJECT]",
                    "M každém regionu →  [FILTER]",
                    "G Jakou cenu G1_UNBOUND",
                    "G každém regionu G1_UNBOUND",
                )
            linesOf("zakaznika") shouldContainExactly
                listOf("M stížností → $COMPLAINT [SUBJECT]", "M zákazníka →  [FILTER]", "G zákazníka G1_UNBOUND")
        }

        "the name of something else wins over a label: „prodejních objednávek z návštěvy“ names the visit" {
            linesOf("navstevy") shouldContainExactly
                listOf(
                    "M prodejních objednávek → er.entity.sales_order [SUBJECT]",
                    "M návštěvy → er.entity.visit [FILTER]",
                )
        }

        "a name that was learned later wins too: the word is then no label" {
            val name =
                FuzzyMatch
                    .newBuilder()
                    .setCandidate("kvalita")
                    .setScore(1.0)
                    .setSource(SourceTag.LEARNED)
                    .setTargetRef("er.entity.sku")
                    .setTargetClass(TargetClass.TARGET_CLASS_MODEL_OBJECT)
                    .setMatchMethod("EXACT")
                    .build()
            LabelEstate.resolve("kvalitu", learned = mapOf("kvalita" to name)).resolutionState.lines() shouldContain
                "G kvalitu G3_UNATTRIBUTED"
        }

        "a label without an entity stays as it was: „Jaká je kvalita?“" {
            val asked = LabelEstate.Asked()
            LabelEstate.resolve("kvalita-sama", asked).resolutionState.lines() shouldContainExactly
                listOf("M kvalita → $COMPLAINT.complaint_type#quality [FILTER]")
            // the lookup round found it: across categories, MEMBER among the classes
            val lookup = asked.lookups.single { it.term == "kvalita" }
            lookup.categoriesList shouldBe emptyList()
            lookup.targetClassesList shouldContain TargetClass.TARGET_CLASS_MEMBER
        }

        "a negated word is never its opposite: „neúspěšných podnětů“, „neaktivních zákazníků“" {
            linesOf("neuspesnych") shouldContainExactly
                listOf("M neúspěšných → $PROMPT.outcome#unsuccessful [FILTER]", "M podnětů → $PROMPT [SUBJECT]")
            linesOf("uspesnych") shouldContainExactly
                listOf("M úspěšných → $PROMPT.outcome#successful [FILTER]", "M podnětů → $PROMPT [SUBJECT]")
            // the estate has no word for it: a gap, never `active`
            linesOf("neaktivnich") shouldContainExactly unread("neaktivních", "zákazníků", CUSTOMER)
        }

        "another degree is another word: „aktivnějších zákazníků“, „nejúspěšnějších podnětů“" {
            linesOf("aktivnejsich") shouldContainExactly unread("aktivnějších", "zákazníků", CUSTOMER)
            linesOf("nejuspesnejsich") shouldContainExactly unread("nejúspěšnějších", "podnětů", PROMPT)
        }

        "where the analyser says neither negation nor degree, the word itself does" {
            fun bare(key: String) = LabelEstate.resolve(key, parse = withoutFeats(LabelEstate.parse(key)))
            bare("neuspesnych").resolutionState.lines() shouldContain
                "M neúspěšných → $PROMPT.outcome#unsuccessful [FILTER]"
            bare("neaktivnich").resolutionState.lines() shouldContain "G neaktivních G1_UNBOUND"
            bare("nejuspesnejsich").resolutionState.lines() shouldContain "G nejúspěšnějších G1_UNBOUND"
        }

        "an adjective that is no label stays a gap: „spokojených zákazníků“" {
            linesOf("spokojenych") shouldContainExactly unread("spokojených", "zákazníků", CUSTOMER)
        }

        "under a negated auxiliary or copula no label is bound: „nebylo doručeno“, „není otevřených“, „není kvalita“" {
            for (key in listOf("nebylo", "neni-otevrenych", "nemohly", "neni-gastro", "neni-kvalita")) {
                withClue(key) { linesOf(key).filter { LABEL in it } shouldBe emptyList() }
            }
            linesOf("neni-kvalita") shouldContain "G kvalita G1_UNBOUND"
        }

        "under a negated verb neither, the written form too, and the entity keeps its name" {
            for (key in listOf("nemaji-stav", "nemaji-doruceno")) {
                withClue(key) { linesOf(key).filter { LABEL in it } shouldBe emptyList() }
            }
            linesOf("nemame-doruceni") shouldContainExactly
                listOf("M stížností → $COMPLAINT [SUBJECT]", "V doručení → ", "G doručení G3_UNATTRIBUTED")
            linesOf("nemame-kvalitu") shouldContainExactly
                listOf("M stížností → $COMPLAINT [SUBJECT]", "V kvalitu → ", "G kvalitu G3_UNATTRIBUTED")
            linesOf("nemaji-aktivni") shouldContainExactly
                listOf(
                    "M aktivní →  []",
                    "M zákazníci → $CUSTOMER [SUBJECT]",
                    "M fakturu →  []",
                    "G aktivní G1_UNBOUND",
                    "G fakturu G1_UNBOUND",
                )
        }

        "a negated verb is read from the word where the analyser does not say it" {
            val parse = withoutFeats(LabelEstate.parse("nemame-doruceni"))
            LabelEstate.resolve("nemame-doruceni", parse = parse).resolutionState.lines() shouldContain
                "G doručení G3_UNATTRIBUTED"
        }

        "an open invoice is never an open complaint: „otevřených faktur“" {
            linesOf("otevrenych-faktur").filter { COMPLAINT in it } shouldBe emptyList()
        }

        "an exclusion binds none: what the question leaves out is not what it asks for" {
            listOf("bez-kvality", "krome-portalu", "mimo-telefon", "vyjma-ceny", "s-vyjimkou").forEach { key ->
                withClue(key) { linesOf(key).filter { LABEL in it } shouldBe emptyList() }
            }
            // written as the label stands, in a pair, and as the property of what is left out
            listOf("krome-doruceni", "bez-ceny-a-kvality", "bez-aktivnich").forEach { key ->
                withClue(key) { linesOf(key).filter { LABEL in it } shouldBe emptyList() }
            }
        }

        "„ani … ani“, „až na“, „žádný“ and „namísto“ leave out too" {
            listOf("ani-ani", "az-na", "zadnou", "namisto").filter { key ->
                linesOf(key).any { LABEL in it }
            } shouldBe emptyList()
            // „až 5“ is a number's word, and the label beside it is asked for
            linesOf("az-pet").filter { "$COMPLAINT.complaint_type#quality" in it } shouldHaveSize 1
        }

        "„ne na kvalitu, ale na cenu“: the one is left out, the other is not" {
            linesOf("ne-na-kvalitu").filter { LABEL in it } shouldBe emptyList()

            val parse = LabelEstate.parse("ne-na-kvalitu").tokensList
            val refused =
                parse.indices.filter { LabelRefusal.refuses(it, parse, FrameRolePreps.shipped(), "cs") }
            refused.map { parse[it].text } shouldContain "kvalitu"
            refused.map { parse[it].text } shouldNotContain "cenu"
        }

        "„podle“ and „dle“ name what to group by, and bind no value" {
            listOf("podle-telefonu", "dle-ceny", "podle-doruceni").forEach { key ->
                withClue(key) { linesOf(key).filter { LABEL in it } shouldBe emptyList() }
            }
        }

        "the negation of an outer verb is not the inner question's: „Nevím, kolik máme stížností na doručení“" {
            listOf("nevim", "nemohl-bys", "nechci").forEach { key ->
                withClue(key) {
                    linesOf(key).filter { "$COMPLAINT.complaint_type#delivery" in it } shouldHaveSize 1
                }
            }
            linesOf("nebylo-ani").filter { LABEL in it } shouldBe emptyList()
            // the second infinitive has no polarity of its own: „nemohli“ is over both
            linesOf("nemohli").filter { LABEL in it } shouldBe emptyList()
        }

        "„jiné“ before a noun is the everyday word and no label" {
            listOf("jine", "jine-nez").forEach { key ->
                withClue(key) { linesOf(key).filter { LABEL in it } shouldBe emptyList() }
            }
            // „než“ alone only compares
            val compared = LabelEstate.parse("jine-nez").toBuilder()
            compared.getTokensBuilder(0).setText("Nové").setLemma("nový")
            LabelRefusal.refuses(4, compared.tokensList, FrameRolePreps.shipped(), "cs") shouldBe false
        }

        "a label of several words is met in another case, word by word" {
            // a text that two attributes of the entity have is asked about, as one met as written is
            mapOf(
                "cerpacich" to setOf("store.store_class#petrol", "store.street_type#petrol"),
                "tradicniho-trhu" to setOf("customer.channel#small_retail", "customer.price_list_channel#small_retail"),
                "z-eshopu" to setOf("sales_order.channel#web", "sales_order.source#web"),
            ).forEach { (key, labels) ->
                withClue("$key: ${linesOf(key)}") {
                    val bound = linesOf(key).filter { LABEL in it }.joinToString()
                    LABEL_REF.findAll(bound).map { it.value }.toSet() shouldBe labels
                }
            }
        }

        "the re-gate leaves the same words open, unless the caller proposes the label" {
            val delivery = "$COMPLAINT.complaint_type.delivery"
            val open = LabelEstate.handBack("podle-doruceni", "doručení")
            open.accepted shouldBe false
            open.reason shouldBe "NOT_A_LABEL_HERE"
            LabelEstate.handBack("krome-doruceni", "doručení").accepted shouldBe false

            LabelEstate.handBack("krome-doruceni", "doručení", ref = delivery).accepted shouldBe true
        }

        "the re-gate never takes a label for its opposite, whoever proposes it" {
            val delivered = "er.entity.shipment.status.delivered"
            val outcome = LabelEstate.handBack("nedorucenych", "nedoručených", ref = delivered, correction = "Doručená")
            outcome.accepted shouldBe false
            outcome.reason shouldBe "NOT_A_LABEL_HERE"
            LabelEstate.handBack("dorucenych", "doručených", ref = delivered, correction = "Doručená").accepted shouldBe
                true
        }

        "…nor for its opposite or another degree when the word is short" {
            val small = "er.entity.store.size_class.S"
            val others = mapOf("nemalych" to "nemalých", "mensich" to "menších", "nejmensich" to "nejmenších")
            others.forEach { (key, word) ->
                val outcome = LabelEstate.handBack(key, word, ref = small, correction = "Malá")
                withClue("$word: ${outcome.reason}") {
                    outcome.accepted shouldBe false
                    outcome.reason shouldBe "NOT_A_LABEL_HERE"
                }
            }
            LabelEstate.handBack("malych", "malých", ref = small, correction = "Malá").accepted shouldBe true
        }

        "a proposed label of the same negation and degree is taken in every case, any other is refused" {
            // word | lemma | polarity | degree | labels taken | labels refused
            listOf(
                "malých|malý|Pos|Pos|Malá|Nemalá",
                "nemalých|malý|Neg|Pos|Nemalá|Malá",
                "menších|malý|Pos|Cmp|Menší|Malá,Nejmenší",
                "nejmenších|malý|Pos|Sup|Nejmenší,Nejmenší prodejna|Malá,Menší",
                "levnějších|levný|Pos|Cmp|Levnější,Levnější varianta|Levná,Nejlevnější,Nelevnější",
                "levnější|levný|Pos|Cmp|Levnější|Levná",
                "nejlevnějších|levný|Pos|Sup|Nejlevnější|Levnější,Levná",
                "nelevnějších|levný|Neg|Cmp|Nelevnější|Levnější,Levná",
                "aktivnějších|aktivní|Pos|Cmp|Aktivnější|Aktivní,Nejaktivnější",
                "lepších|lepší|Pos|Cmp|Lepší|Nejlepší",
                "vyšších|vysoký|Pos|Cmp|Vyšší|Vysoká,Nejvyšší",
                "aktivních|aktivní|Pos|Pos|Aktivní|Aktivnější,Nejaktivnější,Neaktivní",
                "starých|starý|Pos|Pos|Stará|Starší,Nejstarší",
                "dalších|další|Pos|Pos|Další|",
                "nových|nový|Pos|Pos|Nová|Nenová",
                "zaplacených|zaplacený|Pos|Pos|Faktura (zaplacená)|Faktura (nezaplacená),Doručeno/nezaplaceno",
                "nezaplacených|zaplacený|Neg|Pos|Faktura (nezaplacená)|Faktura (zaplacená)",
                // another stem: the word alone does not tell
                "malých|malý|Pos|Pos|Menší|",
            ).forEach { row ->
                val (text, lemma, polarity, degree, taken) = row.split('|')
                val word =
                    Token
                        .newBuilder()
                        .setText(text)
                        .setLemma(lemma)
                        .setUpos("ADJ")
                        .putFeats("Polarity", polarity)
                        .putFeats("Degree", degree)
                        .build()
                val refused = row.substringAfterLast('|')
                (taken.split(',') + refused.split(',')).filter { it.isNotEmpty() }.forEach { label ->
                    withClue("$text with $label") {
                        ValueLabels.contradicts(word, label) shouldBe (label in refused.split(','))
                    }
                }
            }
        }

        "a whole label wins over a shorter name inside it, under the entity that has the label" {
            mapOf("vlastnich-prodejen" to "prodejen", "velkych-retezcu" to "řetězců").forEach { (key, name) ->
                withClue("$key: ${linesOf(key)}") {
                    val labels = linesOf(key).filter { "er.entity.customer." in it && LABEL in it }
                    labels shouldHaveSize 1
                    // its words are the label's now: the name inside is not bound a second time
                    linesOf(
                        key,
                    ).filter { name in it && it !in labels && !it.startsWith("G ${labels.single().words()} ") } shouldBe
                        emptyList()
                    linesOf(key).filter { "M zákazníků → er.entity.customer " in it } shouldHaveSize 1
                }
            }
            // what is excluded is no label, and the name inside stays what it was
            linesOf("bez-vlastnich").filter { LABEL in it } shouldBe emptyList()
            linesOf("bez-vlastnich").filter { "prodejen → er.entity.store" in it } shouldHaveSize 1
        }

        "the label's own negation is compared: „doručených“ and „nedoručených“ are two answers" {
            val delivered = linesOf("dorucenych").single { LABEL in it }
            val undelivered = linesOf("nedorucenych").single { LABEL in it }
            (delivered == undelivered) shouldBe false
            delivered shouldContain "#delivered"
            undelivered shouldContain "#failed"
            undelivered shouldNotContain "#delivered"
        }
    }) {
    private companion object {
        /** The words of a line: `V čerpacích stanic → …`. */
        fun String.words(): String = substringAfter(' ').substringBefore(" →")

        /** `store.store_class#petrol`: a value label without its `er.entity.` */
        val LABEL_REF = Regex("""\w+\.\w+#\w+""")
        const val COMPLAINT = "er.entity.complaint"
        const val CUSTOMER = "er.entity.customer"

        /** What a label's ref has and no name's: the code of its value. */
        const val LABEL = "#"
        const val PROMPT = "er.entity.rep_prompt"

        /** The lattice of a count whose adjective nothing reads. */
        fun unread(
            word: String,
            noun: String,
            ref: String,
        ) = listOf("M $word →  []", "M $noun → $ref [SUBJECT]", "G $word G1_UNBOUND")

        /** [parse] as an analyser without morphological features gives it. */
        fun withoutFeats(parse: AnalyzeResponse): AnalyzeResponse =
            parse.toBuilder().also { b -> b.tokensBuilderList.forEach { it.clearFeats() } }.build()
    }
}
