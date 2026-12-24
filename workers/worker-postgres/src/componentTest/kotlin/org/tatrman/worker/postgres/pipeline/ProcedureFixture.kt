// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.postgres.pipeline

import io.kotest.matchers.shouldBe
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.ipc.ArrowStreamReader
import org.apache.arrow.vector.util.Text
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProcedureArg
import org.tatrman.plan.v1.ProcedureCall
import org.tatrman.plan.v1.ProcedureOut
import org.tatrman.testkit.containers.Containers
import org.tatrman.worker.postgres.connection.ConnectionConfig
import org.tatrman.worker.v1.ExecuteRequest
import org.tatrman.worker.v1.ExecutionOptions
import org.tatrman.worker.v1.ResultBatch
import org.testcontainers.postgresql.PostgreSQLContainer
import java.io.ByteArrayInputStream
import java.sql.DriverManager

/**
 * One PostgreSQL with stored procedures to call.
 *
 * Every procedure counts itself in its FIRST statement, by a sequence: a rollback does not undo that, so [runs] is the
 * number of executions, also of those whose transaction was undone. What a call left behind is [calls].
 */
class ProcedureFixture : AutoCloseable {
    val pg: PostgreSQLContainer =
        Containers.postgres().withCreateContainerCmdModifier {
            it.hostConfig!!.withMemory(ONE_GIB).withMemorySwap(ONE_GIB)
        }

    fun start() {
        pg.start()
        execute(PROCEDURES)
    }

    fun reset() =
        execute(
            "TRUNCATE sales.calls, sales.orders, sales.late; ALTER SEQUENCE sales.runs RESTART; " +
                "INSERT INTO sales.orders VALUES (1), (2)",
        )

    override fun close() = pg.stop()

    fun execute(vararg sql: String) {
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { c ->
            c.createStatement().use { s -> sql.forEach { s.execute(it) } }
        }
    }

    fun number(sql: String): Long =
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { c ->
            c.createStatement().use { s ->
                s.executeQuery(sql).use { rs ->
                    rs.next()
                    rs.getLong(1)
                }
            }
        }

    fun runs(): Long = number("SELECT CASE WHEN is_called THEN last_value ELSE 0 END FROM sales.runs")

    fun calls(): Long = number("SELECT count(*) FROM sales.calls")

    /** Sessions executing a call now. */
    fun calling(): Long = sessions("query ILIKE 'CALL %'")

    /** Sessions inside a commit now. */
    fun committing(): Long = sessions("query ILIKE 'COMMIT%'")

    fun sessions(what: String): Long =
        number("SELECT count(*) FROM pg_stat_activity WHERE pid <> pg_backend_pid() AND state = 'active' AND $what")

    fun connection(
        id: String = "writer",
        urlSuffix: String = "",
        readOnly: Boolean = false,
        requiresTenantId: Boolean = false,
    ) = ConnectionConfig(
        id = id,
        jdbcUrl = pg.jdbcUrl + urlSuffix,
        username = pg.username,
        password = pg.password,
        database = pg.databaseName,
        readOnly = readOnly,
        requiresTenantId = requiresTenantId,
        maxPoolSize = 4,
    )

    companion object {
        private const val ONE_GIB = 1024L * 1024 * 1024

        val released = listOf("released_at" to "datetime")

        private fun arg(
            name: String,
            value: Any?,
        ): ProcedureArg {
            val literal = Literal.newBuilder()
            when (value) {
                null -> literal.setIsNull(true)
                is Long -> literal.setIntValue(value)
                is Double -> literal.setFloatValue(value)
                is Boolean -> literal.setBoolValue(value)
                else -> literal.setStringValue(value.toString())
            }
            return ProcedureArg
                .newBuilder()
                .setName(name)
                .setValue(literal)
                .build()
        }

        fun call(
            procedure: String,
            args: List<Pair<String, Any?>> = listOf("p_order" to 1L, "p_action_id" to "a-1"),
            outs: List<Pair<String, String>> = released,
            codeOut: String = "result_code",
            connection: String = "writer",
            timeoutSeconds: Long = 0,
        ): ExecuteRequest {
            val node =
                ProcedureCall
                    .newBuilder()
                    .setConnection(connection)
                    .setProcedure(procedure)
                    .setCodeOut(codeOut)
                    .addAllArgs(args.map { (name, value) -> arg(name, value) })
            outs.forEach { (name, type) -> node.addOuts(ProcedureOut.newBuilder().setName(name).setType(type)) }
            return ExecuteRequest
                .newBuilder()
                .setConnectionId("writer")
                .setContext(PipelineContext.newBuilder().setUserId("clerk"))
                .setOptions(ExecutionOptions.newBuilder().setTimeoutSeconds(timeoutSeconds))
                .setPlan(PlanNode.newBuilder().setProcedureCall(node))
                .build()
        }

        /** The one row of the one batch: column name to value, in order. */
        fun row(batches: List<ResultBatch>): List<Pair<String, Any?>> {
            val batch = batches.single()
            batch.messagesList shouldBe emptyList()
            batch.isFirst shouldBe true
            batch.isLast shouldBe true
            batch.batchRowCount shouldBe 1L
            return RootAllocator().use { allocator ->
                ArrowStreamReader(ByteArrayInputStream(batch.arrowIpc.toByteArray()), allocator).use { reader ->
                    reader.loadNextBatch() shouldBe true
                    val root = reader.vectorSchemaRoot
                    root.rowCount shouldBe 1
                    root.fieldVectors.map { v ->
                        v.name to v.getObject(0).let { if (it is Text) it.toString() else it }
                    }
                }
            }
        }

        private const val D = "\$\$"
        private const val Q = "\""
        private const val HEAD = "LANGUAGE plpgsql AS $D\n#variable_conflict use_variable"

        private val PROCEDURES =
            """
            CREATE SCHEMA sales;
            CREATE SEQUENCE sales.runs;
            CREATE TABLE sales.orders (order_id bigint PRIMARY KEY, released_at timestamptz);
            CREATE TABLE sales.calls (action_id text PRIMARY KEY, result_code int NOT NULL, released_at timestamptz);

            -- 0: released, 1: already released, 2: no such order. A second call with the key gets the first one's answer.
            CREATE PROCEDURE sales.release_order(p_order bigint, p_action_id text,
                                                 OUT result_code int, OUT released_at timestamptz)
            $HEAD
            DECLARE v_first sales.calls%ROWTYPE;
            BEGIN
                PERFORM nextval('sales.runs');
                PERFORM pg_advisory_xact_lock(hashtextextended(p_action_id, 0));
                SELECT c.* INTO v_first FROM sales.calls c WHERE c.action_id = p_action_id;
                IF FOUND THEN
                    result_code := v_first.result_code;
                    released_at := v_first.released_at;
                    RETURN;
                END IF;
                SELECT o.released_at INTO released_at FROM sales.orders o WHERE o.order_id = p_order FOR UPDATE;
                IF NOT FOUND THEN
                    result_code := 2;
                ELSIF released_at IS NOT NULL THEN
                    result_code := 1;
                ELSE
                    result_code := 0;
                    released_at := clock_timestamp();
                    UPDATE sales.orders o SET released_at = clock_timestamp() WHERE o.order_id = p_order;
                END IF;
                PERFORM pg_sleep(0.3);
                INSERT INTO sales.calls VALUES (p_action_id, result_code, released_at);
            END $D;

            CREATE PROCEDURE sales.slow(p_order bigint, p_action_id text,
                                        OUT result_code int, OUT released_at timestamptz)
            $HEAD
            BEGIN
                PERFORM nextval('sales.runs');
                INSERT INTO sales.calls VALUES (p_action_id, 0, NULL);
                PERFORM pg_sleep(p_order);
                result_code := 0;
            END $D;

            -- It takes a cancellation for a cue to finish early, and returns as if nothing had happened.
            CREATE PROCEDURE sales.swallows_cancel(p_order bigint, p_action_id text,
                                                   OUT result_code int, OUT released_at timestamptz)
            $HEAD
            BEGIN
                PERFORM nextval('sales.runs');
                BEGIN
                    PERFORM pg_sleep(p_order);
                EXCEPTION WHEN query_canceled THEN
                    NULL;
                END;
                INSERT INTO sales.calls VALUES (p_action_id, 0, NULL);
                result_code := 0;
            END $D;

            CREATE PROCEDURE sales.raises(p_state text, OUT result_code int)
            $HEAD
            BEGIN
                PERFORM nextval('sales.runs');
                INSERT INTO sales.calls VALUES ('raises', 0, NULL);
                RAISE EXCEPTION 'order 1 is locked by the warehouse' USING ERRCODE = p_state;
            END $D;

            CREATE PROCEDURE sales.commits_inside(OUT result_code int)
            $HEAD
            BEGIN
                PERFORM nextval('sales.runs');
                INSERT INTO sales.calls VALUES ('commits', 0, NULL);
                COMMIT;
                result_code := 0;
            END $D;

            CREATE PROCEDURE sales.ends_its_session(OUT result_code int)
            $HEAD
            BEGIN
                PERFORM nextval('sales.runs');
                PERFORM pg_terminate_backend(pg_backend_pid());
                PERFORM pg_sleep(5);
                result_code := 0;
            END $D;

            CREATE PROCEDURE sales.no_outputs(p_code int)
            $HEAD
            BEGIN
                PERFORM nextval('sales.runs');
                INSERT INTO sales.calls VALUES ('no-outputs', 0, NULL);
            END $D;

            CREATE PROCEDURE sales.no_code(OUT result_code int)
            $HEAD
            BEGIN
                PERFORM nextval('sales.runs');
                INSERT INTO sales.calls VALUES ('no-code', 0, NULL);
            END $D;

            -- What it writes is checked when the transaction commits: slowly, or with a refusal.
            CREATE TABLE sales.late (seconds int NOT NULL);
            CREATE FUNCTION sales.at_commit() RETURNS trigger LANGUAGE plpgsql AS $D
            BEGIN
                IF NEW.seconds = -2 THEN
                    RAISE EXCEPTION 'refused at commit' USING ERRCODE = '26000';
                ELSIF NEW.seconds < 0 THEN
                    RAISE EXCEPTION 'refused at commit' USING ERRCODE = '23503';
                END IF;
                PERFORM pg_sleep(NEW.seconds);
                RETURN NULL;
            END $D;
            CREATE CONSTRAINT TRIGGER late_check AFTER INSERT ON sales.late
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION sales.at_commit();
            CREATE PROCEDURE sales.late_commit(p_order bigint, p_action_id text,
                                               OUT result_code int, OUT released_at timestamptz)
            $HEAD
            BEGIN
                PERFORM nextval('sales.runs');
                INSERT INTO sales.calls VALUES (p_action_id, 0, NULL);
                INSERT INTO sales.late VALUES (p_order);
                result_code := 0;
            END $D;

            CREATE PROCEDURE sales.types(p_int int, p_numeric numeric(18,4), p_date date, p_flag boolean, p_text text,
                                         p_none text, INOUT p_count bigint,
                                         OUT "Code" int, OUT o_numeric numeric, OUT o_date date, OUT o_flag boolean,
                                         OUT o_text text, OUT o_none text, OUT o_float double precision,
                                         OUT o_local timestamp, OUT o_zoned timestamptz)
            $HEAD
            BEGIN
                PERFORM nextval('sales.runs');
                INSERT INTO sales.calls VALUES ('types', 0, NULL);
                "Code" := p_int;
                p_count := p_count + 1;
                o_numeric := p_numeric;
                o_date := p_date;
                o_flag := p_flag;
                o_text := p_text;
                o_none := p_none;
                o_float := 0.5;
                o_local := '2026-03-01 10:00:00.123456';
                o_zoned := '2026-03-01 10:00:00.123456+02';
            END $D;

            CREATE SCHEMA "Odd ""Schema""$Q;
            CREATE PROCEDURE "Odd ""Schema""$Q."what? ' {call} $1"(p_text text, OUT "result ""?""$Q int, OUT o_text text)
            $HEAD
            BEGIN
                PERFORM nextval('sales.runs');
                o_text := p_text;
                "result ""?""$Q := 0;
            END $D;
            """.trimIndent()
    }
}
