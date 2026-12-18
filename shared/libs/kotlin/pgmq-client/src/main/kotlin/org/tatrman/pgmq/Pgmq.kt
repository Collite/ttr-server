// SPDX-License-Identifier: Apache-2.0
package org.tatrman.pgmq

import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import javax.sql.DataSource

/** A message as pgmq hands it out (`pgmq.message_record`), the body kept as its JSON text. */
data class PgmqMessage(
    val msgId: Long,
    val readCount: Int,
    val enqueuedAt: OffsetDateTime,
    val visibleAt: OffsetDateTime,
    val body: String,
)

data class QueueMetrics(
    val queueName: String,
    val queueLength: Long,
    val visibleLength: Long,
    val totalMessages: Long,
    val oldestMessageAgeSeconds: Int?,
)

/**
 * Plain JDBC access to functions in the `pgmq` schema. [PgmqMigrations.LOCATION]
 * supplies the SQL-only install. The client follows Server Automation's queue implementation
 * and lets consumers own their transaction boundaries.
 *
 * Every verb takes an optional [Connection]: pass the caller's open transaction to
 * make a `send` commit with the state write that announces it (or not at all);
 * omit it and the verb borrows a connection from the [dataSource] and runs in
 * autocommit.
 *
 * Queue consumers read with `vt = budget.timeout_s + 30`. [setVt] resets visibility to
 * now plus the supplied duration. Consumers use [archive] after exhausting retries and
 * [delete] after completing the work.
 */
class Pgmq(
    private val dataSource: DataSource,
) {
    /** Sends [json] to [queue], visible after [delaySeconds]; answers the message id. */
    fun send(
        queue: String,
        json: String,
        delaySeconds: Int = 0,
        conn: Connection? = null,
    ): Long =
        call(conn, "SELECT pgmq.send(?, ?::jsonb, ?::integer)", {
            setString(1, Queues.checked(queue))
            setString(2, json)
            setInt(3, delaySeconds)
        }) { rs -> rs.single { getLong(1) } }

    /** Reads up to [qty] visible messages and hides them for [vtSeconds]; a reader that dies lets them come back. */
    fun read(
        queue: String,
        vtSeconds: Int,
        qty: Int = 1,
        conn: Connection? = null,
    ): List<PgmqMessage> =
        call(conn, "SELECT msg_id, read_ct, enqueued_at, vt, message FROM pgmq.read(?, ?::integer, ?::integer)", {
            setString(1, Queues.checked(queue))
            setInt(2, vtSeconds)
            setInt(3, qty)
        }) { rs -> rs.messages() }

    /**
     * The `_hi` lane first: reads [family]'s `work_<family>_hi` and only when it
     * yields nothing reads `work_<family>`. Reprocessing uses the regular queue so
     * live traffic keeps priority.
     */
    fun readPreferHi(
        family: String,
        vtSeconds: Int,
        qty: Int = 1,
        conn: Connection? = null,
    ): List<PgmqMessage> {
        val hi = read(Queues.work(family, hi = true), vtSeconds, qty, conn)
        return hi.ifEmpty { read(Queues.work(family), vtSeconds, qty, conn) }
    }

    /** The heartbeat: the message stays invisible until now + [vtSeconds]. False when it is gone. */
    fun setVt(
        queue: String,
        msgId: Long,
        vtSeconds: Int,
        conn: Connection? = null,
    ): Boolean =
        call(conn, "SELECT msg_id FROM pgmq.set_vt(?, ?::bigint, ?::integer)", {
            setString(1, Queues.checked(queue))
            setLong(2, msgId)
            setInt(3, vtSeconds)
        }) { rs -> rs.next() }

    /** Moves a message to the queue's archive `pgmq.a_<queue>` — the DLQ. False when there was none. */
    fun archive(
        queue: String,
        msgId: Long,
        conn: Connection? = null,
    ): Boolean = boolCall(conn, "SELECT pgmq.archive(?, ?::bigint)", queue, msgId)

    /** Deletes a handled message. False when there was none. */
    fun delete(
        queue: String,
        msgId: Long,
        conn: Connection? = null,
    ): Boolean = boolCall(conn, "SELECT pgmq.delete(?, ?::bigint)", queue, msgId)

    /** Queue depth and age — `queue_length` is also what the KEDA PostgreSQL scaler reads later. */
    fun metrics(
        queue: String,
        conn: Connection? = null,
    ): QueueMetrics =
        call(
            conn,
            "SELECT queue_name, queue_length, queue_visible_length, total_messages, oldest_msg_age_sec FROM pgmq.metrics(?)",
            { setString(1, Queues.checked(queue)) },
        ) { rs ->
            rs.single {
                QueueMetrics(
                    queueName = getString(1),
                    queueLength = getLong(2),
                    visibleLength = getLong(3),
                    totalMessages = getLong(4),
                    oldestMessageAgeSeconds = getInt(5).takeUnless { wasNull() },
                )
            }
        }

    fun listQueues(conn: Connection? = null): List<String> =
        call(conn, "SELECT queue_name FROM pgmq.list_queues()", {}) { rs ->
            buildList { while (rs.next()) add(rs.getString(1)) }
        }

    /** Creates [queue] unless it exists; answers whether it had to. Idempotent. */
    fun ensureQueue(
        queue: String,
        conn: Connection? = null,
    ): Boolean {
        if (Queues.checked(queue) in listQueues(conn)) return false
        call(conn, "SELECT pgmq.create(?)", { setString(1, queue) }) { }
        return true
    }

    private fun boolCall(
        conn: Connection?,
        sql: String,
        queue: String,
        msgId: Long,
    ): Boolean =
        call(conn, sql, {
            setString(1, Queues.checked(queue))
            setLong(2, msgId)
        }) { rs -> rs.next() && rs.getBoolean(1) }

    private fun <T> call(
        conn: Connection?,
        sql: String,
        bind: java.sql.PreparedStatement.() -> Unit,
        read: (ResultSet) -> T,
    ): T {
        fun run(c: Connection): T = c.prepareStatement(sql).use { ps -> ps.bind().let { ps.executeQuery().use(read) } }
        return if (conn != null) run(conn) else dataSource.connection.use { run(it) }
    }

    private fun ResultSet.messages(): List<PgmqMessage> =
        buildList {
            while (next()) {
                add(
                    PgmqMessage(
                        msgId = getLong("msg_id"),
                        readCount = getInt("read_ct"),
                        enqueuedAt = getObject("enqueued_at", OffsetDateTime::class.java),
                        visibleAt = getObject("vt", OffsetDateTime::class.java),
                        body = getString("message"),
                    ),
                )
            }
        }

    private fun <T> ResultSet.single(map: ResultSet.() -> T): T {
        check(next()) { "pgmq answered no row" }
        return map()
    }
}

/** pgmq names must be identifiers. Queue families use underscores in place of dashes. */
object Queues {
    const val DONE = "done"
    private val NAME = Regex("[a-z][a-z0-9_]*")

    fun work(
        family: String,
        hi: Boolean = false,
    ): String = checked("work_" + family.lowercase().replace('-', '_').replace('.', '_') + if (hi) "_hi" else "")

    /** pgmq caps a queue name at 47 characters (its partitioned-table prefix needs the rest of 63). */
    fun checked(queue: String): String {
        require(NAME.matches(queue)) { "invalid pgmq queue name '$queue'" }
        require(queue.length <= 47) { "pgmq queue name '$queue' is longer than 47 characters" }
        return queue
    }
}
