// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.adapters.fulltext.FullTextQuery
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.corpus.WordLemmaAlignment
import org.tatrman.docwh.store.corpus.WordLemmaSlot
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS

class WordLemmaBatchSpec :
    FunSpec({
        test("an invalid alignment exposes no partial write and cannot undo another acknowledged memory write") {
            val corpus = TestCorpus()
            corpus.notebook("test")
            val tree =
                listOf(NewUnit(-1, null, 0, UnitKind.DOCUMENT, "")) +
                    listOf("Psům.", "Kočkám.", "Krávám.").mapIndexed { i, text ->
                        NewUnit(-2L - i, -1, i, UnitKind.SECTION, text)
                    }
            val (first, second, other) =
                corpus.ingestion
                    .loadTree(
                        "test",
                        NewSource(title = "sample"),
                        tree,
                    ).units
                    .drop(1)
            val validating = CountDownLatch(1)
            val resumeValidation = CountDownLatch(1)
            val badSlots =
                object : AbstractList<WordLemmaSlot>() {
                    override val size = 1

                    override fun get(index: Int): WordLemmaSlot {
                        validating.countDown()
                        check(resumeValidation.await(10, SECONDS)) { "second slot was not released" }
                        return WordLemmaSlot(0, 2, "kočka")
                    }
                }
            val good = WordLemmaAlignment(1, first.contentHash, listOf(WordLemmaSlot(0, 4, "pes")))
            val bad = WordLemmaAlignment(1, second.contentHash, badSlots)
            val payloads =
                listOf(
                    LemmaInput(first.id, "pes .", wordLemmaAlignment = good),
                    LemmaInput(second.id, "kočka .", wordLemmaAlignment = bad),
                )
            val batch =
                FutureTask {
                    shouldThrow<LoadRefusedException> {
                        corpus.ingestion.loadLemmas("rejected", payloads)
                    }.slug
                }
            val reading = CountDownLatch(1)
            val concurrent =
                FutureTask {
                    reading.countDown()
                    val seen =
                        corpus.reads
                            .unit(first.id, ReadScope.Service)
                            .unit.contentLemmas
                    val written = corpus.ingestion.loadLemmas("accepted", listOf(LemmaInput(other.id, "kráva .")))
                    seen to written
                }
            val observer = Thread(concurrent, "alignment-read-and-write").apply { isDaemon = true }
            Thread(batch, "alignment-rejection").apply {
                isDaemon = true
                start()
            }
            val rawDuringValidation =
                try {
                    check(validating.await(10, SECONDS)) { "batch did not reach the second alignment" }
                    val raw = corpus.relational.getUnit(first.id)!!.contentLemmas
                    observer.start()
                    check(reading.await(10, SECONDS)) { "concurrent request did not start" }
                    // Drive the second request to completion on the old transactor or to its lock on the repaired one.
                    val deadline = System.nanoTime() + SECONDS.toNanos(5)
                    val blocked = setOf(Thread.State.WAITING, Thread.State.BLOCKED)
                    while (!concurrent.isDone && observer.state !in blocked) {
                        check(
                            System.nanoTime() < deadline,
                        ) { "concurrent request neither completed nor reached the lock" }
                        Thread.sleep(1)
                    }
                    raw
                } finally {
                    resumeValidation.countDown()
                }
            batch.get(10, SECONDS) shouldBe "lemmas/alignment"
            val (observed, acknowledgement) = concurrent.get(10, SECONDS)
            listOf(
                rawDuringValidation,
                observed,
                corpus.reads
                    .unit(first.id, ReadScope.Service)
                    .unit.contentLemmas,
                corpus.reads
                    .unit(second.id, ReadScope.Service)
                    .unit.contentLemmas,
                corpus.reads
                    .unit(other.id, ReadScope.Service)
                    .unit.contentLemmas,
                corpus.tx.read { corpus.fullText.search(FullTextQuery(text = "kráva"), null).map { it.partId } },
                acknowledgement,
            ) shouldBe listOf("", "", "", "", "kráva .", listOf(other.id), 1 to 0)
        }
    })
