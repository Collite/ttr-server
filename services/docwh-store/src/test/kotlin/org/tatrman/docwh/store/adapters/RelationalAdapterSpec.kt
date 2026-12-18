// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.docwh.store.adapters.relational.InMemoryRelationalAdapter
import org.tatrman.docwh.store.adapters.relational.NewPage
import org.tatrman.docwh.store.adapters.relational.NewSource
import org.tatrman.docwh.store.adapters.relational.NewUnit
import org.tatrman.docwh.store.adapters.relational.UnitTree
import org.tatrman.docwh.store.corpus.UnitKind
import org.tatrman.docwh.store.corpus.contentHashOf
import org.tatrman.docwh.store.model.MetadataSingle

/**
 * The relational port contract (id allocation, the unit tree, retrieval by id)
 * exercised against the in-memory adapter; the Exposed adapter runs the same tree in `ExposedAnnotationAdapterSpec`.
 */
@Suppress("DEPRECATION") // the v1 part wrappers are pinned here until they go
class RelationalAdapterSpec :
    StringSpec({
        fun tree(vararg sections: String) =
            listOf(NewUnit(-1, null, 0, UnitKind.DOCUMENT, "")) +
                sections.mapIndexed { i, t -> NewUnit(-(i + 2L), -1, i, UnitKind.SECTION, t) }

        "ids are DB-generated and globally unique across sources + units + pages" {
            val a = InMemoryRelationalAdapter()
            val s = a.insertSource(NewSource(title = "Doc"))
            val units = a.insertUnits(s.id, tree("p0", "p1"))
            val pages = a.insertPages(listOf(NewPage("ENTITY", "E", "# E")))

            val allIds = listOf(s.id) + units.map { it.id } + pages.map { it.id }
            allIds.toSet().size shouldBe allIds.size // all distinct (one shared sequence)
            allIds shouldContainExactly listOf(1L, 2L, 3L, 4L, 5L) // monotone across families
        }

        "a tree is inserted parents first and returned in input order, local parents resolved" {
            val a = InMemoryRelationalAdapter()
            val s = a.insertSource(NewSource(title = "Doc"))
            // the section names its parent before the parent appears in the input
            val units =
                a.insertUnits(
                    s.id,
                    listOf(NewUnit(-2, -1, 0, UnitKind.SECTION, "hello"), NewUnit(-1, null, 0, UnitKind.DOCUMENT, "")),
                )
            units.map { it.kind } shouldContainExactly listOf(UnitKind.SECTION, UnitKind.DOCUMENT)
            units[0].parentId shouldBe units[1].id
            units[0].contentHash shouldBe contentHashOf("hello")
            units[0].contentHash shouldContain "sha256:"
        }

        "unitsOfSource is document order; the v1 wrappers see the sections as parts" {
            val a = InMemoryRelationalAdapter()
            val s = a.insertSource(NewSource(title = "Doc"))
            val units = a.insertUnits(s.id, tree("hello", "world"))

            a.unitsOfSource(s.id).map { it.kind } shouldContainExactly
                listOf(UnitKind.DOCUMENT, UnitKind.SECTION, UnitKind.SECTION)
            a.getPart(units[1].id)!!.contentText shouldBe "hello"
            a.getPart(units[0].id).shouldBeNull() // the DOCUMENT root is no part
            a.partsOfSource(s.id).map { it.idx } shouldContainExactly listOf(0, 1)
            a.partsOfSource(s.id).map { it.kind }.toSet() shouldBe setOf("section")
        }

        "lemmas are written with their metadata keys merged in" {
            val a = InMemoryRelationalAdapter()
            val s = a.insertSource(NewSource(title = "Doc"))
            val section = a.insertUnits(s.id, tree("Konvice nefunguje"))[1]
            a.updateLemmas(section.id, "konvice fungovat", mapOf("lang" to MetadataSingle("cs")))
            val after = a.getUnit(section.id).shouldNotBeNull()
            after.contentLemmas shouldBe "konvice fungovat"
            after.metadata["lang"] shouldBe MetadataSingle("cs")
        }

        "sourcesOfDocument matches documentId (+ version), newest recordedAt first" {
            val a = InMemoryRelationalAdapter()

            fun src(
                version: String,
                at: String,
            ) = a.insertSource(
                NewSource(
                    title = "v$version",
                    metadata =
                        mapOf(
                            "documentId" to MetadataSingle("doc-1"),
                            "version" to MetadataSingle(version),
                            "recordedAt" to MetadataSingle(at),
                        ),
                ),
            )
            val v1 = src("1", "2026-10-01T00:00:00Z")
            val v2 = src("2", "2026-10-02T00:00:00Z")
            a.insertSource(NewSource(title = "other", metadata = mapOf("documentId" to MetadataSingle("doc-2"))))

            a.sourcesOfDocument("doc-1", null).map { it.id } shouldContainExactly listOf(v2.id, v1.id)
            a.sourcesOfDocument("doc-1", "1").map { it.id } shouldContainExactly listOf(v1.id)
            a.sourcesOfDocument("doc-9", null) shouldBe emptyList()
        }

        "the tree rules: negative unique ids, one parentless DOCUMENT, parents inside, no CHUNK, no cycle" {
            UnitTree.check(tree("a", "b")).shouldBeNull()
            UnitTree.check(emptyList()) shouldBe "no units"
            UnitTree.check(listOf(NewUnit(1, null, 0, UnitKind.DOCUMENT, ""))) shouldBe
                "local unit ids must be negative"
            UnitTree.check(tree("a") + NewUnit(-2, -1, 1, UnitKind.SECTION, "dup")) shouldBe "local unit ids repeat"
            UnitTree.check(listOf(NewUnit(-1, null, 0, UnitKind.SECTION, "a")))!! shouldContain "exactly one DOCUMENT"
            UnitTree.check(tree("a") + NewUnit(-9, -7, 0, UnitKind.SECTION, "x"))!! shouldContain
                "parent not in the tree"
            val refusal = UnitTree.check(tree("a") + NewUnit(-9, -1, 0, UnitKind.CHUNK, "x"))!!
            refusal shouldContain "a chunk is a Chunk annotation"
            UnitTree.check(
                tree() + NewUnit(-2, -3, 0, UnitKind.SECTION, "a") + NewUnit(-3, -2, 0, UnitKind.SECTION, "b"),
            )!! shouldContain "cycle"
            UnitTree.check(tree() + NewUnit(-2, -1, -1, UnitKind.SECTION, "a"))!! shouldContain "idx < 0"
        }

        "missing ids return null" {
            val a = InMemoryRelationalAdapter()
            a.getSource(999).shouldBeNull()
            a.getUnit(999).shouldBeNull()
            a.getPart(999).shouldBeNull()
            a.getPage(999).shouldBeNull()
        }
    })
