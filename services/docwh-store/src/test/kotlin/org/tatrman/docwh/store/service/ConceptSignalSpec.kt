// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import com.typesafe.config.ConfigFactory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.runBlocking
import org.tatrman.docwh.store.CorpusServices
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.bench.HartlandMini
import org.tatrman.docwh.store.retrieval.CONCEPT_PLANE_OFF
import org.tatrman.docwh.store.retrieval.CONCEPT_SIGNAL_INVALID
import org.tatrman.docwh.store.retrieval.CONCEPT_SIGNAL_TOO_LARGE
import org.tatrman.docwh.store.retrieval.ConceptSignal
import org.tatrman.docwh.store.retrieval.ProfileOverrides
import org.tatrman.docwh.store.retrieval.RetrievalRefusedException
import org.tatrman.docwh.store.retrieval.SignalCorroboration
import org.tatrman.docwh.store.retrieval.SignalNode

/** Explicit signal input, hop and mart fences, validation, and IDs-only degradation. */
class ConceptSignalSpec :
    FunSpec({
        val (corpus, _) = HartlandMini.load("graph")
        val store = corpus.contextOf(HartlandMini.embeddings)
        val reference = LegacyConceptWalk(corpus)

        val martConcepts =
            HartlandMini.queries
                .groupBy { it.mart }
                .mapValues { (_, qs) -> qs.flatMap { it.concepts }.distinct().sorted() }

        /** Every non-empty subset of [concepts], in a stable order. */
        fun subsets(concepts: List<String>): List<List<String>> =
            (1 until (1 shl concepts.size)).map { mask -> concepts.filterIndexed { i, _ -> mask and (1 shl i) != 0 } }

        /** The benchmark's profile (one chunk per section, k = 8) and none (the mart's own). */
        val profiles = listOf(null, ProfileOverrides(parentReturn = true, k = 8))

        fun ask(
            service: ContextService,
            q: ContextQuery,
        ) = runBlocking { service.getContext(q) }

        test(
            "all fixture concept sets use the supplied signal even when the request also carries IDs",
        ) {
            var calls = 0
            var seeded = 0
            var corroborated = 0
            for (floor in listOf(ContextService.DEFAULT_CONCEPT_FLOOR, 0.0)) {
                for (question in HartlandMini.queries) {
                    for (concepts in subsets(martConcepts.getValue(question.mart))) {
                        for (profile in profiles) {
                            val byIds = ContextQuery(question.mart, question.text, concepts, profile = profile)
                            val signal = reference.signal(byIds, floor)
                            if (signal.nodes.isNotEmpty()) seeded++
                            if (signal.corroboration.isNotEmpty()) corroborated++
                            val bySignal = byIds.copy(conceptIds = emptyList(), conceptSignal = signal)
                            val expected = ask(store, bySignal)
                            withClue("${question.id} $concepts $profile") {
                                expected.messages.shouldBeEmpty()
                                ask(store, bySignal.copy(conceptIds = concepts)) shouldBe expected
                            }
                            calls++
                        }
                    }
                }
            }
            // two floors × (9 public questions × 7 sets + 3 claims questions × 3 sets) × two profiles
            calls shouldBe 2 * (9 * 7 + 3 * 3) * 2
            // not vacuous: the hub corroborates at the default floor and seeds at floor 0
            seeded shouldNotBe 0
            corroborated shouldNotBe 0
        }

        test("(a) the signal differs from no signal: the concept plane moves the answer somewhere in the fixture") {
            val moved =
                HartlandMini.queries.count { question ->
                    val query = ContextQuery(question.mart, question.text, question.concepts)
                    val plain = query.copy(conceptIds = emptyList())
                    ask(store, plain.copy(conceptSignal = reference.signal(query, floor = 0.0))) != ask(store, plain)
                }
            moved shouldNotBe 0
        }

        test("(a′) the mart's graphHops = 0 is no concept plane, whatever the given signal carries") {
            var nodes = 0
            for (floor in listOf(ContextService.DEFAULT_CONCEPT_FLOOR, 0.0)) {
                for (question in HartlandMini.queries) {
                    val byIds = ContextQuery(question.mart, question.text, question.concepts)
                    // computed at the mart's (the benchmark's) hop count, sent to a call whose profile walks 0 hops
                    val signal = reference.signal(byIds, floor)
                    nodes += signal.nodes.size
                    val noHops = ProfileOverrides(graphHops = 0)
                    val noIds = ContextQuery(question.mart, question.text, profile = noHops)
                    withClue(question.id) {
                        ask(store, noIds.copy(conceptSignal = signal)) shouldBe ask(store, noIds)
                    }
                }
            }
            nodes shouldNotBe 0
        }

        test(
            "(a″) a signal walked farther than the mart's graphHops answers as the same signal bounded to its hops",
        ) {
            // floor 0: cn.Item seeds and nothing corroborates (a corroboration carries no distance, so is kept as given)
            val martUnits =
                HartlandMini.queries.map { it.mart }.distinct().associateWith { mart ->
                    corpus.tx.read { corpus.relational.unitIdsOfSources(corpus.notebooks.memberSourceIds(mart)) }
                }
            var beyond = 0
            for (question in HartlandMini.queries) {
                val byIds = ContextQuery(question.mart, question.text, question.concepts)
                val twoHops = reference.signal(byIds.copy(profile = ProfileOverrides(graphHops = 2)), floor = 0.0)
                twoHops.corroboration.shouldBeEmpty()
                // hartland-mini's concepts reach nothing at two hops: what a two-hop walk could add, the mart's own
                // units at distance 2 and the strongest score, rides along — dropped, it changes nothing
                val farther =
                    twoHops.copy(
                        nodes =
                            twoHops.nodes +
                                martUnits.getValue(question.mart).map { SignalNode(GraphNodeRef.UNIT, it, 1.0, 2) },
                    )
                beyond += farther.nodes.count { it.distance > 1 }
                val oneHop = byIds.copy(profile = ProfileOverrides(graphHops = 1))
                withClue(question.id) {
                    ask(store, oneHop.copy(conceptSignal = farther)) shouldBe
                        ask(store, oneHop.copy(conceptSignal = reference.signal(oneHop, floor = 0.0)))
                }
            }
            beyond shouldNotBe 0
        }

        test("(b) a node or corroboration outside the caller's mart is dropped and changes nothing") {
            // the claims mart's units: real nodes, the strongest a signal can name, in another mart
            val claimsUnits =
                corpus.tx.read {
                    corpus.relational.unitIdsOfSources(corpus.notebooks.memberSourceIds("hartland-claims"))
                }
            claimsUnits.shouldNotBeEmpty()
            val foreign =
                claimsUnits.map { SignalNode(GraphNodeRef.UNIT, it, 1.0, 1) } +
                    SignalNode(GraphNodeRef.PAGE, 987_654, 1.0, 1) + // no such page
                    SignalNode(GraphNodeRef.CONCEPT, 1, 1.0, 1) // not a unit or page
            val foreignBoost = claimsUnits.map { SignalCorroboration(GraphNodeRef.UNIT, it, 1.0) }
            for (floor in listOf(ContextService.DEFAULT_CONCEPT_FLOOR, 0.0)) {
                for (question in HartlandMini.queries.filter { it.mart == "hartland-public" }) {
                    val byIds = ContextQuery(question.mart, question.text, question.concepts)
                    val own = reference.signal(byIds, floor)
                    val withForeign = ConceptSignal(foreign + own.nodes, foreignBoost + own.corroboration)
                    withClue(question.id) {
                        ask(store, byIds.copy(conceptSignal = withForeign)) shouldBe
                            ask(store, byIds.copy(conceptSignal = own))
                    }
                }
            }
            // and a signal of foreign nodes only is no concept plane at all
            val q = HartlandMini.queries.first { it.mart == "hartland-public" }
            ask(store, ContextQuery(q.mart, q.text, conceptSignal = ConceptSignal(foreign, foreignBoost))) shouldBe
                ask(store, ContextQuery(q.mart, q.text))
        }

        test("(c) a signal above the cap is 400 retrieval/concept-signal-too-large; at the cap it answers") {
            val capped = corpus.contextOf(HartlandMini.embeddings, maxSignalNodes = 2)
            val q = HartlandMini.queries.first { it.mart == "hartland-public" }
            val node = { id: Long -> SignalNode(GraphNodeRef.UNIT, id, 0.5, 1) }
            val boost = { id: Long -> SignalCorroboration(GraphNodeRef.UNIT, id, 0.5) }

            ask(capped, ContextQuery(q.mart, q.text, conceptSignal = ConceptSignal(listOf(node(1), node(2)))))
            ask(
                capped,
                ContextQuery(q.mart, q.text, conceptSignal = ConceptSignal(corroboration = listOf(boost(1), boost(2)))),
            )
            listOf(
                ConceptSignal(listOf(node(1), node(2), node(3))),
                ConceptSignal(corroboration = listOf(boost(1), boost(2), boost(3))),
            ).forEach { signal ->
                shouldThrow<RetrievalRefusedException> {
                    ask(capped, ContextQuery(q.mart, q.text, conceptSignal = signal))
                }.let {
                    it.status shouldBe 400
                    it.slug shouldBe CONCEPT_SIGNAL_TOO_LARGE
                }
            }
            // refused before anything is read: an unknown mart is refused the same way
            shouldThrow<RetrievalRefusedException> {
                ask(
                    capped,
                    ContextQuery(
                        "no-such-mart",
                        q.text,
                        conceptSignal = ConceptSignal(listOf(node(1), node(2), node(3))),
                    ),
                )
            }.slug shouldBe CONCEPT_SIGNAL_TOO_LARGE
            // the default cap is 2000
            ContextService.DEFAULT_MAX_SIGNAL_NODES shouldBe 2000
        }

        test(
            "(c) an entry no walk yields — a score outside [0, 1] or non-finite, a distance below 1, an unknown kind — is 400",
        ) {
            val q = HartlandMini.queries.first()
            listOf(
                ConceptSignal(listOf(SignalNode(GraphNodeRef.UNIT, 1, -0.1, 1))),
                ConceptSignal(listOf(SignalNode(GraphNodeRef.UNIT, 1, Double.NaN, 1))),
                ConceptSignal(listOf(SignalNode(GraphNodeRef.UNIT, 1, 0.5, 0))),
                ConceptSignal(
                    corroboration = listOf(SignalCorroboration(GraphNodeRef.UNIT, 1, Double.POSITIVE_INFINITY)),
                ),
                // The concept plane is in [0, 1]
                ConceptSignal(listOf(SignalNode(GraphNodeRef.UNIT, 1, 1.0000001, 1))),
                ConceptSignal(corroboration = listOf(SignalCorroboration(GraphNodeRef.UNIT, 1, 1.5))),
                // a kind is a graph node kind, exact case
                ConceptSignal(listOf(SignalNode("UNIT", 1, 0.5, 1))),
                ConceptSignal(corroboration = listOf(SignalCorroboration("chunk", 1, 0.5))),
            ).forEach { signal ->
                shouldThrow<RetrievalRefusedException> {
                    ask(store, ContextQuery(q.mart, q.text, conceptSignal = signal))
                }.let {
                    it.status shouldBe 400
                    it.slug shouldBe CONCEPT_SIGNAL_INVALID
                }
            }
            // the bounds themselves answer: a score of exactly 1 and of 0, a real but non-candidate kind (dropped)
            ask(
                store,
                ContextQuery(
                    q.mart,
                    q.text,
                    conceptSignal =
                        ConceptSignal(
                            listOf(
                                SignalNode(GraphNodeRef.UNIT, 1, 1.0, 1),
                                SignalNode(GraphNodeRef.ENTITY, 1, 0.0, 1),
                            ),
                            listOf(SignalCorroboration(GraphNodeRef.PAGE, 1, 0.0)),
                        ),
                ),
            )
        }

        test(
            "(d) concept ids without a signal answer from recall and structural expansion, with a warning",
        ) {
            for (question in HartlandMini.queries) {
                val byIds = ContextQuery(question.mart, question.text, question.concepts)
                val noIds = byIds.copy(conceptIds = emptyList())
                withClue(question.id) {
                    val ignored = ask(store, byIds)
                    ignored.copy(messages = emptyList()) shouldBe ask(store, noIds)
                    ignored.messages.map { it.code } shouldBe listOf(CONCEPT_PLANE_OFF)
                    ignored.messages.single().severity shouldBe "WARNING"
                }
            }
            // an unknown mart is still the empty answer, and still says the plane was off
            ask(store, ContextQuery("no-such-mart", "x", listOf("cn.Item"))).let {
                it.chunks.shouldBeEmpty()
                it.grounded shouldBe false
                it.messages.map { m -> m.code } shouldBe listOf(CONCEPT_PLANE_OFF)
            }
        }

        test("(e) empty or absent signals without IDs leave the plain answer unchanged") {
            for (question in HartlandMini.queries) {
                val plain = ContextQuery(question.mart, question.text)
                withClue(question.id) {
                    val a = ask(store, plain)
                    a.messages.shouldBeEmpty()
                    // an empty signal is no concept plane: the same answer
                    ask(store, plain.copy(conceptSignal = ConceptSignal.NONE)) shouldBe a
                }
            }
        }

        test(
            "the settings accept ignore and reject the retired mode; max-nodes ≥ 1 (default 2000)",
        ) {
            val none = ConfigFactory.parseString("")
            CorpusServices.checkConceptIdsMode(none)
            CorpusServices.maxSignalNodesOf(none) shouldBe 2000
            val set =
                ConfigFactory.parseString(
                    "docwh.store.retrieval { concept-ids = ignore, concept-signal.max-nodes = 50 }",
                )
            CorpusServices.checkConceptIdsMode(set)
            CorpusServices.maxSignalNodesOf(set) shouldBe 50
            shouldThrow<IllegalArgumentException> {
                CorpusServices.checkConceptIdsMode(
                    ConfigFactory.parseString("docwh.store.retrieval.concept-ids = in-store"),
                )
            }
            shouldThrow<IllegalArgumentException> {
                CorpusServices.maxSignalNodesOf(
                    ConfigFactory.parseString("docwh.store.retrieval.concept-signal.max-nodes = 0"),
                )
            }
            // the shipped application.conf: ignore, 2000
            val shipped = ConfigFactory.parseResources("application.conf").resolve()
            CorpusServices.checkConceptIdsMode(shipped)
            CorpusServices.maxSignalNodesOf(shipped) shouldBe 2000
        }
    })
