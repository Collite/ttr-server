// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import org.tatrman.docwh.store.adapters.age.AgeGraphAdapter
import org.tatrman.docwh.store.adapters.age.AgeSession
import org.tatrman.docwh.store.adapters.concept.InMemoryConceptAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedGraphAdapter
import org.tatrman.docwh.store.bench.GraphArm
import org.tatrman.docwh.store.tx.Transactor

/**
 * What `migrateGraph` refuses before it reads or writes anything: a copy into the live arm, and
 * a database that cannot serve AGE — no grant or graph, a `LOAD 'age'` the role may not run, or a probe `cypher()`
 * that fails (AGE not loaded) — each a 409, after at most the one readiness transaction.
 */
class GraphMigrationServiceSpec :
    FunSpec({
        class Counting : Transactor {
            var transactions = 0

            override fun <T> inTransaction(block: () -> T): T {
                transactions++
                return block()
            }
        }

        fun session(
            ready: Boolean,
            probe: AgeSession.ProbeFailure?,
        ) = mockk<AgeSession> {
            every { graph } returns AgeSession.GRAPH
            every { useInThisTransaction(any()) } just runs
            every { ready() } returns ready
            every { probe(any()) } returns probe
        }

        fun service(
            session: AgeSession,
            tx: Transactor,
            live: GraphArm = GraphArm.ADJACENCY,
            loadAge: Boolean = false,
        ) = GraphMigrationService(
            ExposedGraphAdapter(),
            AgeGraphAdapter(session),
            session,
            InMemoryConceptAdapter(),
            tx,
            live,
            loadAge,
        )

        test("a copy into the live arm is a 409, before any transaction") {
            val tx = Counting()
            shouldThrow<LoadRefusedException> {
                service(session(true, null), tx, live = GraphArm.AGE).migrate(GraphArm.AGE)
            }.let {
                it.status shouldBe 409
                it.slug shouldBe "graph/migrate-into-live"
                it.detail shouldContain "standby"
            }
            tx.transactions shouldBe 0
        }

        test("a probe cypher() that fails is a 409 graph/age-unavailable naming load-library; nothing is written") {
            val tx = Counting()
            val s = session(true, AgeSession.ProbeFailure(load = false, "unhandled cypher(cstring) function call"))
            shouldThrow<LoadRefusedException> { service(s, tx).migrate(GraphArm.AGE) }.let {
                it.status shouldBe 409
                it.slug shouldBe "graph/age-unavailable"
                it.detail shouldContain "unhandled cypher(cstring)"
                it.detail shouldContain "docwh.store.storage.age.load-library"
            }
            tx.transactions shouldBe 1 // the readiness check, and nothing after it
            verify(exactly = 1) { s.probe(false) }
        }

        test(
            "with load-library, a LOAD 'age' the role may not run is a 409 naming the LOAD, not a 500",
        ) {
            val tx = Counting()
            val s = session(true, AgeSession.ProbeFailure(load = true, "access to library \"age\" is not allowed"))
            shouldThrow<LoadRefusedException> { service(s, tx, loadAge = true).migrate(GraphArm.AGE) }.let {
                it.status shouldBe 409
                it.slug shouldBe "graph/age-unavailable"
                it.detail shouldContain "LOAD 'age' failed: access to library \"age\" is not allowed"
                it.detail shouldContain "shared_preload_libraries"
            }
            tx.transactions shouldBe 1
            // the LOAD is the probe's, behind its savepoint — never the readiness transaction's own statement
            verify(exactly = 1) { s.probe(true) }
            verify(exactly = 0) { s.useInThisTransaction(true) }
        }

        test("no grant or graph is a 409 graph/age-unavailable, without probing; in both directions") {
            for ((to, live) in listOf(GraphArm.AGE to GraphArm.ADJACENCY, GraphArm.ADJACENCY to GraphArm.AGE)) {
                val tx = Counting()
                val s = session(false, null)
                shouldThrow<LoadRefusedException> { service(s, tx, live).migrate(to) }.let {
                    it.slug shouldBe "graph/age-unavailable"
                    it.detail shouldContain "USAGE on ag_catalog"
                }
                tx.transactions shouldBe 1
                verify(exactly = 0) { s.probe(any()) }
            }
        }
    })
