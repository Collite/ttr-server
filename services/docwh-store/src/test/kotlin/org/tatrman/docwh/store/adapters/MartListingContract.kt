// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.store.adapters.notebook.NewNotebook
import org.tatrman.docwh.store.adapters.notebook.NotebookPort
import org.tatrman.docwh.store.adapters.relational.NewPage
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.PageKey
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.adapters.relational.SourceKey
import org.tatrman.docwh.store.corpus.NodeKind
import org.tatrman.docwh.store.insertSections
import org.tatrman.docwh.store.tx.Transactor
import java.util.UUID

/** One adapter pair under the listing contract: its relational plane, its notebooks plane, its transaction. */
class ListingArm(
    val relational: RelationalPort,
    val notebooks: NotebookPort,
    val tx: Transactor,
)

/**
 * The two mart listings of the relational port, written once and run on both adapters:
 * `MartListingContractSpec` (in-memory, the unit gate) and `ExposedMartListingSpec` (Postgres, componentTest). Every
 * case makes its own marts, so the arms may share one database.
 *
 * The titles hold the cases where orders part: a tie (two "Item"), Czech letters past ASCII (`Čaj` after `Zebra` by
 * code point) and a character past the BMP (`😀`, U+1F600) against one below it (`Ａ`, U+FF21) — UTF-16 order puts the
 * emoji first, code point order (and Postgres' `COLLATE "C"`) puts it last.
 */
fun FunSpec.martListingContract(
    label: String,
    arm: () -> ListingArm,
) {
    fun mart(a: ListingArm): String {
        val id = "m-${UUID.randomUUID()}"
        a.tx.inTransaction { a.notebooks.create(NewNotebook(id = id, displayName = id, ownerUserId = "u")) }
        return id
    }

    fun ListingArm.page(
        mart: String,
        kind: String,
        title: String,
        conceptRef: String? = null,
    ): Long =
        tx.inTransaction {
            val p = relational.insertPages(listOf(NewPage(kind, title, "# $title", conceptRef))).single()
            notebooks.addMember(mart, NodeKind.PAGE, p.id)
            p.id
        }

    fun ListingArm.source(
        mart: String,
        title: String,
    ): Long =
        tx.inTransaction {
            val s = relational.insertSource(NewSource(title = title))
            notebooks.addMember(mart, NodeKind.SOURCE, s.id)
            s.id
        }

    test("$label: pagesOfMart lists the mart's pages kind · title · id, never another mart's") {
        val a = arm()
        val m = mart(a)
        val other = mart(a)
        val summary = a.page(m, "SUMMARY", "Shrnutí")
        val zebra = a.page(m, "ENTITY", "Zebra")
        val item2 = a.page(m, "ENTITY", "Item")
        val caj = a.page(m, "ENTITY", "Čaj")
        val item1 = a.page(m, "ENTITY", "Item")
        val emoji = a.page(m, "CONCEPT", "😀")
        val wide = a.page(m, "CONCEPT", "Ａ")
        val overview = a.page(m, "OVERVIEW", "Přehled")
        val odd = a.page(m, "legacy", "Old") // a stored kind outside PageKind ranks last
        a.page(other, "ENTITY", "Alpha") // another mart's: never listed
        val shared = a.page(other, "ENTITY", "Both")
        a.tx.inTransaction { a.notebooks.addMember(m, NodeKind.PAGE, shared) } // in both marts: listed in each

        val all = a.tx.read { a.relational.pagesOfMart(m, null, null, 100) }
        // the two "Item" pages tie on title: id decides (item2 was written first)
        (item2 < item1) shouldBe true
        all.map { it.id } shouldContainExactly
            listOf(shared, item2, item1, zebra, caj, wide, emoji, summary, overview, odd)
        all.first { it.id == zebra }.let {
            it.kind shouldBe "ENTITY"
            it.title shouldBe "Zebra"
        }
        a.tx.read { a.relational.pagesOfMart(other, null, null, 100) }.map { it.title } shouldContainExactly
            listOf("Alpha", "Both")
    }

    test("$label: pagesOfMart filters by kind and carries the concept ref, no content") {
        val a = arm()
        val m = mart(a)
        val ref = """{"entityType":"concept","entityId":"cn.Item","displayLabel":"Item","metadataQname":"cn.Item"}"""
        val concept = a.page(m, "CONCEPT", "Item", ref)
        a.page(m, "ENTITY", "Lamp")
        val got = a.tx.read { a.relational.pagesOfMart(m, "CONCEPT", null, 100) }
        got.map { it.id } shouldContainExactly listOf(concept)
        // jsonb may re-space the object: compare the parsed ref
        kotlinx.serialization.json.Json
            .parseToJsonElement(got.single().conceptRef!!) shouldBe
            kotlinx.serialization.json.Json
                .parseToJsonElement(ref)
        a.tx.read { a.relational.pagesOfMart(m, "SUMMARY", null, 100) }.shouldBeEmpty()
    }

    test("$label: pagesOfMart resumes after a key and stops at the limit") {
        val a = arm()
        val m = mart(a)
        val ids = listOf("D", "B", "A", "C").map { a.page(m, "ENTITY", it) }
        val first = a.tx.read { a.relational.pagesOfMart(m, null, null, 2) }
        first.map { it.title } shouldContainExactly listOf("A", "B")
        val last = first.last()
        val rest = a.tx.read { a.relational.pagesOfMart(m, null, PageKey(last.kind, last.title, last.id), 2) }
        rest.map { it.title } shouldContainExactly listOf("C", "D")
        a.tx
            .read { a.relational.pagesOfMart(m, null, PageKey("ENTITY", "D", ids[0]), 2) }
            .shouldBeEmpty()
        // a key in a kind the mart has no page of (CONCEPT ranks after ENTITY) resumes at the next kind it has
        val s = a.page(m, "SUMMARY", "A")
        a.tx
            .read {
                a.relational.pagesOfMart(m, null, PageKey("CONCEPT", "zzz", 0), 10)
            }.map { it.kind to it.title } shouldContainExactly
            listOf("SUMMARY" to "A")
        a.tx
            .read {
                a.relational.pagesOfMart(
                    m,
                    null,
                    PageKey("ENTITY", "D", ids[0]),
                    10,
                )
            }.map { it.id } shouldContainExactly
            listOf(s)
    }

    test("$label: sourcesOfMart lists the mart's sources title · id, resumes after a key") {
        val a = arm()
        val m = mart(a)
        val other = mart(a)
        val z = a.source(m, "Zápis")
        val r2 = a.source(m, "Recenze")
        val r1 = a.source(m, "Recenze")
        val e = a.source(m, "😀")
        val w = a.source(m, "Ａ")
        a.source(other, "Alpha")
        val (lo, hi) = listOf(r1, r2).sorted()

        val all = a.tx.read { a.relational.sourcesOfMart(m, null, 100) }
        all.map { it.id } shouldContainExactly listOf(lo, hi, z, w, e)
        all.first { it.id == z }.title shouldBe "Zápis"
        a.tx.read { a.relational.sourcesOfMart(m, null, 2) }.map { it.id } shouldContainExactly listOf(lo, hi)
        a.tx.read { a.relational.sourcesOfMart(m, SourceKey("Recenze", lo), 2) }.map { it.id } shouldContainExactly
            listOf(hi, z)
        a.tx.read { a.relational.sourcesOfMart(m, SourceKey("😀", e), 2) }.shouldBeEmpty()
        a.tx.read { a.relational.sourcesOfMart(other, null, 100) }.map { it.title } shouldContainExactly listOf("Alpha")
    }

    test("$label: a mart with no members lists nothing") {
        val a = arm()
        val m = mart(a)
        a.tx.read { a.relational.pagesOfMart(m, null, null, 100) }.shouldBeEmpty()
        a.tx.read { a.relational.sourcesOfMart(m, null, 100) }.shouldBeEmpty()
    }

    test("$label: countUnitsOfSources counts what unitIdsOfSources reads, without reading it") {
        val a = arm()
        val m = mart(a)
        val one = a.source(m, "Jedna")
        val two = a.source(m, "Dvě")
        val elsewhere = a.source(mart(a), "Jinde")
        a.tx.inTransaction {
            a.relational.insertSections(one, "A.", "B.", "C.")
            a.relational.insertSections(two, "D.")
            a.relational.insertSections(elsewhere, "E.", "F.")
        }
        a.tx.read {
            val sources = listOf(one, two, one) // a repeated source counts once
            a.relational.countUnitsOfSources(sources) shouldBe
                a.relational
                    .unitIdsOfSources(sources)
                    .size
                    .toLong()
            a.relational.countUnitsOfSources(sources) shouldBe 4
            a.relational.countUnitsOfSources(emptyList()) shouldBe 0
        }
    }
}
