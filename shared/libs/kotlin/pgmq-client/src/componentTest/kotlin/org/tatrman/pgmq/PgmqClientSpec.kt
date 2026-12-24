// SPDX-License-Identifier: Apache-2.0
package org.tatrman.pgmq

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import org.tatrman.testkit.containers.withMemoryLimit

/** Stock `postgres:16-alpine` supports the vendored SQL-only pgmq install without an extension. */
internal fun pgmqPostgres(): PostgreSQLContainer =
    PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine")).withMemoryLimit()

internal fun migratedPool(pg: PostgreSQLContainer): HikariDataSource {
    val ds =
        HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = pg.jdbcUrl
                username = pg.username
                password = pg.password
                maximumPoolSize = 4
            },
        )
    Flyway
        .configure()
        .dataSource(ds)
        .locations(PgmqMigrations.LOCATION)
        .load()
        .migrate()
    return ds
}

/**
 * Exercises the plain JDBC queue operations on vendored pgmq 1.13.0 with stock `postgres:16-alpine`,
 * including metrics, queue creation and priority draining.
 */
@Tags("component")
class PgmqClientSpec :
    StringSpec({
        val pg = pgmqPostgres()
        lateinit var ds: HikariDataSource
        lateinit var q: Pgmq

        beforeSpec {
            pg.start()
            ds = migratedPool(pg)
            q = Pgmq(ds)
        }
        afterSpec {
            ds.close()
            pg.stop()
        }

        "ensureQueue is idempotent" {
            q.ensureQueue("work_split") shouldBe true
            q.ensureQueue("work_split") shouldBe false
            q.listQueues().count { it == "work_split" } shouldBe 1
        }

        "read hides a message for its vt; after vt it comes back with read_ct 2" {
            q.ensureQueue("work_vt")
            val id = q.send("work_vt", """{"n": 1}""")
            // Keep the item hidden if a GC pause or a throttled runner delays the check.
            val vt = 5
            val first = q.read("work_vt", vtSeconds = vt).single()
            first.msgId shouldBe id
            first.readCount shouldBe 1
            q.read("work_vt", vtSeconds = vt).shouldBeEmpty()
            Thread.sleep(vt * 1_000L + 500)
            val again = q.read("work_vt", vtSeconds = 30).single()
            again.msgId shouldBe id
            again.readCount shouldBe 2
            q.delete("work_vt", id) shouldBe true
            q.delete("work_vt", id) shouldBe false
        }

        "setVt is the heartbeat: it keeps a message invisible past its first vt" {
            q.ensureQueue("work_hb")
            val id = q.send("work_hb", """{"n": 2}""")
            q.read("work_hb", vtSeconds = 1).single().msgId shouldBe id
            q.setVt("work_hb", id, vtSeconds = 60) shouldBe true
            Thread.sleep(1_500)
            q.read("work_hb", vtSeconds = 1).shouldBeEmpty()
            q.setVt("work_hb", 999_999, 60) shouldBe false
        }

        "archive moves a message to pgmq.a_<queue> — the DLQ" {
            q.ensureQueue("work_dlq")
            val id = q.send("work_dlq", """{"n": 3}""")
            q.archive("work_dlq", id) shouldBe true
            q.archive("work_dlq", id) shouldBe false
            q.read("work_dlq", 30).shouldBeEmpty()
            ds.connection.use { c ->
                c.createStatement().use { st ->
                    st.executeQuery("SELECT count(*) FROM pgmq.a_work_dlq WHERE msg_id = $id").use {
                        it.next()
                        it.getLong(1)
                    }
                }
            } shouldBe 1L
        }

        "metrics report queue_length and oldest_msg_age_sec" {
            q.ensureQueue("work_metrics")
            q.metrics("work_metrics").queueLength shouldBe 0L
            q.metrics("work_metrics").oldestMessageAgeSeconds shouldBe null
            repeat(3) { q.send("work_metrics", """{"n": $it}""") }
            Thread.sleep(1_100)
            val m = q.metrics("work_metrics")
            m.queueLength shouldBe 3L
            m.oldestMessageAgeSeconds.shouldNotBeNull() shouldBeGreaterThanOrEqual 1
        }

        "readPreferHi drains work_<family>_hi before work_<family>" {
            q.ensureQueue(Queues.work("review-extract"))
            q.ensureQueue(Queues.work("review-extract", hi = true))
            val lo = q.send(Queues.work("review-extract"), """{"lane": "lo"}""")
            val hi = q.send(Queues.work("review-extract", hi = true), """{"lane": "hi"}""")
            q.readPreferHi("review-extract", 30).single().msgId shouldBe hi
            q.readPreferHi("review-extract", 30).single().msgId shouldBe lo
            q.readPreferHi("review-extract", 30).shouldBeEmpty()
        }

        "a send inside a transaction that rolls back never happened" {
            q.ensureQueue("work_tx")
            shouldThrow<IllegalStateException> {
                ds.connection.use { c ->
                    c.autoCommit = false
                    try {
                        q.send("work_tx", """{"n": 4}""", conn = c)
                        error("the state write after it failed")
                    } finally {
                        c.rollback()
                    }
                }
            }
            q.metrics("work_tx").queueLength shouldBe 0L
        }

        // Report the duration in every run. Enforce the threshold only with `-Pdx.bench=true`.
        "read p95 < 50 ms with 10 000 messages queued" {
            q.ensureQueue("work_load")
            ds.connection.use { c ->
                c.autoCommit = false
                c
                    .prepareStatement(
                        "SELECT pgmq.send_batch('work_load', array_agg(jsonb_build_object('n', g))) " +
                            "FROM generate_series(1, 10000) g",
                    ).use {
                        it.executeQuery().close()
                    }
                c.commit()
            }
            q.metrics("work_load").queueLength shouldBe 10_000L
            repeat(20) { q.read("work_load", 30) } // warm-up
            val times =
                DoubleArray(500) {
                    val t0 = System.nanoTime()
                    q.read("work_load", 30).size shouldBe 1
                    (System.nanoTime() - t0) / 1_000_000.0
                }.sorted()
            val p50 = times[times.size / 2]
            val p95 = times[(times.size * 95) / 100]
            println(
                "pgmq read at 10k queued: p50=${"%.2f".format(
                    p50,
                )} ms p95=${"%.2f".format(p95)} ms max=${"%.2f".format(times.last())} ms",
            )
            if (System.getProperty("dx.bench") == "true") p95 shouldBeLessThan 50.0
        }
    })
