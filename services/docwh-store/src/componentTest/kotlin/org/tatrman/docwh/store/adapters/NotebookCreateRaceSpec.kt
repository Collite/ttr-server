// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import com.zaxxer.hikari.HikariDataSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.annotation.Tags
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.tatrman.docwh.store.adapters.exposed.ExposedNotebookAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedTransactor
import org.tatrman.docwh.store.adapters.notebook.NewNotebook
import org.tatrman.docwh.store.adapters.notebook.NotebookExistsException

/**
 * Two creates of one mart that overlap, as two pods' MartSync can: the second waits on the
 * first's uncommitted row, and once that commits it inserts nothing and is [NotebookExistsException] — the 409
 * `notebook/exists` — where a plain insert's unique violation was a 500. The mart stays the first create's.
 *
 * Deterministic: the first create pauses before its commit; the second starts, the spec waits until it waits on the
 * first's transaction (`pg_locks`), then lets the first commit.
 */
@ApplyExtension(DocwhImageGate::class)
@Tags("component")
class NotebookCreateRaceSpec :
    FunSpec({
        val pg = DocwhPg.container()
        lateinit var ds: HikariDataSource
        lateinit var tx: ExposedTransactor
        val notebooks = ExposedNotebookAdapter()

        beforeSpec {
            pg.start()
            DocwhPg.provision(pg)
            val (d, db) = DocwhPg.appDatabase(pg)
            ds = d
            tx = ExposedTransactor(db)
        }
        afterSpec {
            ds.close()
            pg.stop()
        }

        /** Backends waiting on another transaction right now (a row lock or an uncommitted unique key). */
        fun transactionWaiters(): Int =
            DocwhPg.connect(pg).use { c ->
                c
                    .createStatement()
                    .executeQuery("SELECT count(*) FROM pg_locks WHERE locktype = 'transactionid' AND NOT granted")
                    .use {
                        it.next()
                        it.getInt(1)
                    }
            }

        fun first(id: String) = NewNotebook(id, "First", "a", listOf("r-a"))

        fun second(id: String) = NewNotebook(id, "Second", "b", listOf("r-b"))

        fun shouldBeFirst(id: String) =
            tx.inTransaction { notebooks.get(id) }!!.let {
                it.displayName shouldBe "First"
                it.ownerUserId shouldBe "a"
                it.visibilityRoles shouldBe listOf("r-a")
            }

        test("a create racing another of the same id is NotebookExistsException, and the mart is the first's") {
            val created = CountDownLatch(1)
            val commit = CountDownLatch(1)
            var firstError: Throwable? = null
            var secondError: Throwable? = null
            val one =
                thread {
                    runCatching {
                        tx.inTransaction {
                            notebooks.create(first("Race"))
                            created.countDown()
                            check(commit.await(30, TimeUnit.SECONDS)) { "the spec never let the first create commit" }
                        }
                    }.onFailure {
                        firstError = it
                        created.countDown()
                    }
                }
            val two: Thread
            try {
                check(created.await(30, TimeUnit.SECONDS)) { "the first create never ran" }
                two =
                    thread {
                        secondError =
                            runCatching { tx.inTransaction { notebooks.create(second("Race")) } }.exceptionOrNull()
                    }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (two.isAlive && transactionWaiters() == 0 && System.nanoTime() < deadline) Thread.sleep(20)
                // The loop also ends on its deadline, and the case would then pass sequentially
                withClue("the second create waits on the first's uncommitted row") {
                    two.isAlive shouldBe true
                    transactionWaiters() shouldBeGreaterThan 0
                }
            } finally {
                commit.countDown() // never leave the first transaction open for afterSpec's pool close
            }
            one.join(30_000)
            two.join(30_000)
            firstError?.let { throw it }
            withClue("not the unique violation a plain insert answers") {
                secondError.shouldBeInstanceOf<NotebookExistsException>().id shouldBe "Race"
            }
            shouldBeFirst("Race")
        }

        test("a create of an id committed before is NotebookExistsException") {
            tx.inTransaction { notebooks.create(first("Twice")) }
            shouldThrow<NotebookExistsException> { tx.inTransaction { notebooks.create(second("Twice")) } }
            shouldBeFirst("Twice")
        }
    })
