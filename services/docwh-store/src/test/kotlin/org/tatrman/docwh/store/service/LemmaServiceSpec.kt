// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import io.grpc.Status
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.stub.StreamObserver
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.clients.GrpcNlpClient
import org.tatrman.docwh.store.clients.NlpQueryLemmatizer
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.corpus.UnitRecord
import org.tatrman.docwh.store.model.MetadataSingle
import org.tatrman.nlp.v1.BatchLemmatizeRequest
import org.tatrman.nlp.v1.BatchLemmatizeResponse
import org.tatrman.nlp.v1.EngineVersion
import org.tatrman.nlp.v1.LemmaList
import org.tatrman.nlp.v1.NlpServiceGrpc
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * Czech lemmas through nlp's `BatchLemmatize` (an in-process gRPC nlp: the real client, the real method
 * descriptor): the backfill takes Czech units without lemmas in batches of 64, writes through `/load/lemmas`'s method
 * under `backfill-lemmas-<date>` with nlp's engine as the lemmatizer, counts a failed batch and leaves it untouched,
 * and finds nothing left on a second run; `relemmatize` redoes the units that have lemmas, each once per run.
 */
class LemmaServiceSpec :
    FunSpec({
        /**
         * nlp, tokenizing as MorphoDiTa does — a word, a number and each punctuation mark are tokens, one lemma list
         * per text however many sentences it has: a token's lemma is its lower case without a trailing "ách"/"ě". A
         * text holding "boom" fails its batch.
         */
        class FakeNlp : NlpServiceGrpc.NlpServiceImplBase() {
            val requests = mutableListOf<BatchLemmatizeRequest>()

            override fun batchLemmatize(
                request: BatchLemmatizeRequest,
                observer: StreamObserver<BatchLemmatizeResponse>,
            ) {
                requests += request
                if (request.textsList.any { "boom" in it }) {
                    observer.onError(Status.UNAVAILABLE.withDescription("morphodita down").asRuntimeException())
                    return
                }
                observer.onNext(
                    BatchLemmatizeResponse
                        .newBuilder()
                        .addAllResults(
                            request.textsList.map { t ->
                                LemmaList
                                    .newBuilder()
                                    .addAllLemmas(lemmasOf(t))
                                    .build()
                            },
                        ).addUsed(
                            EngineVersion
                                .newBuilder()
                                .setOp(
                                    "LEMMATIZE",
                                ).setEngine("morphodita")
                                .setModel("czech")
                                .setModelVersion("2.0"),
                        ).build(),
                )
                observer.onCompleted()
            }
        }

        class Fx {
            val nlp = FakeNlp()
            private val name = UUID.randomUUID().toString()
            val server =
                InProcessServerBuilder
                    .forName(name)
                    .directExecutor()
                    .addService(nlp)
                    .build()
                    .start()
            val client =
                GrpcNlpClient(InProcessChannelBuilder.forName(name).directExecutor().build(), ownsChannel = true)
            val c = TestCorpus()
            val clock: Clock = Clock.fixed(Instant.parse("2026-10-30T10:00:00Z"), ZoneOffset.UTC)
            val service = LemmaService(c.relational, c.notebooks, c.ingestion, c.tx, client, 10.seconds, clock)

            /** A source in mart [mart] with a DOCUMENT root and these sections (each with its `lang`, null = none). */
            fun doc(
                mart: String,
                vararg sections: Pair<String, String?>,
            ): List<UnitRecord> {
                if (c.notebooks.get(mart) == null) c.notebook(mart)
                val tree =
                    listOf(NewUnit(-1, null, 0, UnitKind.DOCUMENT, "")) +
                        sections.mapIndexed { i, (text, lang) ->
                            NewUnit(
                                -(i + 2L),
                                -1,
                                i,
                                UnitKind.SECTION,
                                text,
                                lang?.let { mapOf("lang" to MetadataSingle(it)) } ?: emptyMap(),
                            )
                        }
                return c.ingestion.loadTree(mart, NewSource(title = "D"), tree).units.filter {
                    it.kind ==
                        UnitKind.SECTION
                }
            }

            fun unit(id: Long) = c.relational.getUnit(id)!!

            fun close() {
                client.close()
                server.shutdownNow()
            }
        }

        test("the client asks BatchLemmatize with the texts and the language; the lemmatizer is nlp's engine@version") {
            val f = Fx()
            val r = runBlocking { f.client.lemmatize(listOf("V prodejnách", "Ahoj"), "cs", 5.seconds) }
            r.lemmas shouldContainExactly listOf(listOf("v", "prodejn"), listOf("ahoj"))
            r.lemmatizer shouldBe "nlp:morphodita@2.0"
            f.nlp.requests
                .single()
                .language shouldBe "cs"
            runBlocking { NlpQueryLemmatizer(f.client, 2.seconds).lemmas("V prodejnách") } shouldBe "v prodejn"
            f.close()
        }

        test(
            "the backfill lemmatizes Czech units without lemmas in batches of 64 through /load/lemmas's method; a second run finds none",
        ) {
            val f = Fx()
            val czech = f.doc("A", *Array(70) { "Text $it v prodejně" to "cs" })
            val (english) = f.doc("A", "In the store" to "en")
            val (unlabeled) = f.doc("A", "Bez jazyka" to null)

            val r = runBlocking { f.service.backfillLemmas("A", 500, unlabeledAs = null) }
            r shouldBe BackfillLemmasResult("backfill-lemmas-2026-10-30", lemmatized = 70, failed = 0, skipped = 0)
            f.nlp.requests.map { it.textsCount } shouldContainExactly listOf(64, 6)
            f.unit(czech.first().id).let {
                it.contentLemmas shouldBe "text 0 v prodejn"
                (it.metadata["lemmatizer"] as MetadataSingle).value shouldBe "nlp:morphodita@2.0"
                (it.metadata["lemmaRunId"] as MetadataSingle).value shouldBe "backfill-lemmas-2026-10-30"
                (it.metadata["lang"] as MetadataSingle).value shouldBe "cs"
            }
            f.unit(english.id).contentLemmas shouldBe ""
            f.unit(unlabeled.id).contentLemmas shouldBe ""

            runBlocking { f.service.backfillLemmas("A", 500, null) }.lemmatized shouldBe 0
            // the operator takes the unlabeled units as Czech
            runBlocking { f.service.backfillLemmas("A", 500, unlabeledAs = "cs") }.lemmatized shouldBe 1
            f.unit(unlabeled.id).contentLemmas shouldBe "bez jazyka"
            f.close()
        }

        test("a failed batch is counted and left untouched, the others are written; the next run retries it") {
            val f = Fx()
            val ok = f.doc("A", *Array(64) { "Dobré $it" to "cs" })
            val (bad) = f.doc("A", "boom" to "cs")

            val r = runBlocking { f.service.backfillLemmas(null, 500, null) }
            r.lemmatized shouldBe 64
            r.failed shouldBe 1
            f.unit(ok.first().id).contentLemmas shouldBe "dobré 0"
            f.unit(bad.id).contentLemmas shouldBe ""
            runBlocking { f.service.backfillLemmas(null, 500, null) }.failed shouldBe 1
            f.close()
        }

        test("a section of several sentences gets all of its own lemmas, and its neighbours theirs") {
            val f = Fx()
            val texts =
                listOf(
                    "Zákazník reklamoval ventilátor. Nefungoval po týdnu. Žádá peníze zpět.",
                    "Vypadá hezky.",
                    "Objednávka čeká.\n\nDodavatel volal v pondělí.",
                )
            val sections = f.doc("A", *texts.map { it to "cs" }.toTypedArray())

            runBlocking { f.service.backfillLemmas("A", 500, null) }.lemmatized shouldBe 3
            sections.zip(texts).forEach { (u, t) -> f.unit(u.id).contentLemmas shouldBe lemmasOf(t).joinToString(" ") }
            f.unit(sections[0].id).contentLemmas shouldBe "zákazník reklamoval ventilátor . nefungoval po týdnu . " +
                "žádá peníze zpět ."
            f.close()
        }

        test(
            "relemmatize redoes the units that have lemmas under relemmatize-<date>, each once; without it they stay",
        ) {
            val f = Fx()
            val (a, b) = f.doc("A", "Vypadá hezky." to "cs", "Čeká v prodejně." to "cs")
            val (fresh) = f.doc("A", "Bez lemmat." to "cs")
            // lemmas written wrong: each unit holds the other's
            f.c.ingestion.loadLemmas(
                "backfill-lemmas-2026-10-29",
                listOf(
                    LemmaInput(a.id, "čekat v prodejna .", "cs", "nlp:morphodita@1.0"),
                    LemmaInput(b.id, "vypadat hezky .", "cs", "nlp:morphodita@1.0"),
                ),
            )

            runBlocking { f.service.backfillLemmas("A", 500, null) }.lemmatized shouldBe 1 // the fresh one only
            f.unit(a.id).contentLemmas shouldBe "čekat v prodejna ."

            runBlocking { f.service.backfillLemmas("A", 1, null, relemmatize = true) } shouldBe
                BackfillLemmasResult("relemmatize-2026-10-30", lemmatized = 1, failed = 0, skipped = 0)
            runBlocking { f.service.backfillLemmas("A", 500, null, relemmatize = true) }.lemmatized shouldBe 2
            f.unit(a.id).let {
                it.contentLemmas shouldBe "vypadá hezky ."
                (it.metadata["lemmaRunId"] as MetadataSingle).value shouldBe "relemmatize-2026-10-30"
                (it.metadata["lemmatizer"] as MetadataSingle).value shouldBe "nlp:morphodita@2.0"
            }
            f.unit(b.id).contentLemmas shouldBe "čeká v prodejn ."
            f.unit(fresh.id).contentLemmas shouldBe "bez lemmat ."
            runBlocking { f.service.backfillLemmas("A", 500, null, relemmatize = true) }.lemmatized shouldBe 0
            f.nlp.requests.sumOf { it.textsCount } shouldBe 4 // 1 fresh + 3 redone, none twice
            f.close()
        }

        test("a relemmatize whose nlp call fails keeps the lemmas a unit has, and the next call takes the unit again") {
            val f = Fx()
            val (u) = f.doc("A", "boom" to "cs")
            f.c.ingestion.loadLemmas("old", listOf(LemmaInput(u.id, "dobré lemma", "cs", "nlp:morphodita@1.0")))

            repeat(2) {
                runBlocking { f.service.backfillLemmas("A", 500, null, relemmatize = true) } shouldBe
                    BackfillLemmasResult("relemmatize-2026-10-30", lemmatized = 0, failed = 1, skipped = 0)
            }
            f.unit(u.id).let {
                it.contentLemmas shouldBe "dobré lemma"
                (it.metadata["lemmaRunId"] as MetadataSingle).value shouldBe "old"
                (it.metadata["lemmatizer"] as MetadataSingle).value shouldBe "nlp:morphodita@1.0"
            }
            f.close()
        }

        test("a named run pages one relemmatize across midnight; a new name redoes the units the first one wrote") {
            val f = Fx()
            val units = f.doc("A", "Jedna." to "cs", "Dvě." to "cs", "Tři." to "cs")
            f.c.ingestion.loadLemmas("old", units.map { LemmaInput(it.id, "x", "cs", "nlp:morphodita@1.0") })
            val nextDay = Clock.fixed(Instant.parse("2026-10-31T00:30:00Z"), ZoneOffset.UTC)
            val tomorrow =
                LemmaService(f.c.relational, f.c.notebooks, f.c.ingestion, f.c.tx, f.client, 10.seconds, nextDay)

            runBlocking { f.service.backfillLemmas("A", 2, null, relemmatize = true, runId = "r1") } shouldBe
                BackfillLemmasResult("r1", lemmatized = 2, failed = 0, skipped = 0)
            // past midnight the same run continues where it stopped: one unit left, not all three again
            runBlocking {
                tomorrow.backfillLemmas(
                    "A",
                    500,
                    null,
                    relemmatize = true,
                    runId = "r1",
                )
            }.lemmatized shouldBe
                1
            runBlocking {
                tomorrow.backfillLemmas(
                    "A",
                    500,
                    null,
                    relemmatize = true,
                    runId = "r1",
                )
            }.lemmatized shouldBe
                0
            // a new name redoes every unit r1 wrote
            runBlocking {
                tomorrow.backfillLemmas(
                    "A",
                    500,
                    null,
                    relemmatize = true,
                    runId = "r2",
                )
            }.lemmatized shouldBe
                3
            units.forEach { (f.unit(it.id).metadata["lemmaRunId"] as MetadataSingle).value shouldBe "r2" }
            // no name: today's derived id, as before
            runBlocking { tomorrow.backfillLemmas("A", 1, null, relemmatize = true) }.runId shouldBe
                "relemmatize-2026-10-31"
            f.close()
        }

        test("no nlp configured is 409 lemmas/nlp-unavailable; an unknown mart 404; a bad limit or unlabeledAs 400") {
            val f = Fx()
            val none = LemmaService(f.c.relational, f.c.notebooks, f.c.ingestion, f.c.tx, null, 10.seconds)
            shouldThrow<LoadRefusedException> { runBlocking { none.backfillLemmas(null, 10, null) } }.let {
                it.status shouldBe 409
                it.slug shouldBe "lemmas/nlp-unavailable"
            }
            shouldThrow<LoadRefusedException> {
                runBlocking {
                    f.service.backfillLemmas(
                        "ghost",
                        10,
                        null,
                    )
                }
            }.status shouldBe
                404
            shouldThrow<LoadRefusedException> {
                runBlocking {
                    f.service.backfillLemmas(
                        null,
                        0,
                        null,
                    )
                }
            }.status shouldBe
                400
            shouldThrow<LoadRefusedException> {
                runBlocking {
                    f.service.backfillLemmas(
                        null,
                        10,
                        "en",
                    )
                }
            }.status shouldBe
                400
            f.close()
        }
    })

/** A text's tokens as MorphoDiTa cuts them (a run of letters or of digits, or one other character), lemmatized. */
private fun lemmasOf(text: String): List<String> =
    Regex("""\p{L}+|\p{N}+|[^\s\p{L}\p{N}]""")
        .findAll(text)
        .map {
            it.value
                .lowercase()
                .removeSuffix("ách")
                .removeSuffix("ě")
        }.toList()
