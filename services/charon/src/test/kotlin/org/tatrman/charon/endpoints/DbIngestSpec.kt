// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import org.tatrman.charon.core.ArrowPipe
import org.tatrman.charon.core.ConnectionHandle
import org.tatrman.charon.core.DbConnectionProvider
import org.tatrman.charon.core.DbWritePreconditionException
import org.tatrman.charon.core.Either
import org.tatrman.charon.core.HikariConnectionProvider
import org.tatrman.charon.core.Integrity
import org.tatrman.charon.core.LocationKind
import org.tatrman.charon.core.MoveRpc
import org.tatrman.charon.core.PipeOptions
import org.tatrman.charon.core.Source
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.apache.arrow.memory.RootAllocator
import org.apache.arrow.vector.BigIntVector
import org.apache.arrow.vector.VarCharVector
import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.ipc.ArrowReader
import org.apache.arrow.vector.ipc.ArrowStreamReader
import org.apache.arrow.vector.ipc.ArrowStreamWriter
import org.apache.arrow.vector.types.pojo.ArrowType
import org.apache.arrow.vector.types.pojo.Field
import org.apache.arrow.vector.types.pojo.FieldType
import org.apache.arrow.vector.types.pojo.Schema
import org.tatrman.transfer.v1.DbWriteMode
import org.tatrman.transfer.v1.Location
import org.tatrman.transfer.v1.MoveResult
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement

/** A connection whose prepared statements note how many rows each sending has. */
private fun countingInserts(
    connection: Connection,
    sent: MutableList<Int>,
): Connection {
    fun <T : Any> watch(
        type: Class<T>,
        real: T,
        after: (String, Any?) -> Any?,
    ): T =
        type.cast(
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                val answer =
                    try {
                        method.invoke(real, *(args ?: emptyArray()))
                    } catch (e: InvocationTargetException) {
                        throw e.targetException
                    }
                after(method.name, answer)
            },
        )
    return watch(Connection::class.java, connection) { name, answer ->
        if (name != "prepareStatement") return@watch answer
        var waiting = 0
        watch(PreparedStatement::class.java, answer as PreparedStatement) { step, result ->
            if (step == "addBatch") waiting++
            if (step == "executeBatch") {
                sent += waiting
                waiting = 0
            }
            result
        }
    }
}

/**
 * The Arrow → DB ingest path (charon/plan.md §4 Stage 2.2) — driven through the
 * real [ArrowPipe] into [JdbcAdbcWriter] over the H2 stand-in driver. Asserts
 * the write-mode contract (CREATE fail-if-exists, REPLACE transactional swap,
 * APPEND schema-compat), the no-partial-write rollback on a mid-commit fault,
 * and the extract∘ingest schema round-trip (fingerprint identity).
 */
class DbIngestSpec :
    StringSpec({

        val provider = HikariConnectionProvider()
        afterSpec { provider.close() }

        // (id: Int64 non-null, name: Utf8) — the canonical small ingest schema.
        val schema =
            Schema(
                listOf(
                    Field("id", FieldType(false, ArrowType.Int(64, true), null), null),
                    Field("name", FieldType(true, ArrowType.Utf8(), null), null),
                ),
            )

        fun ingest(
            handle: org.tatrman.charon.core.ConnectionHandle,
            table: String,
            mode: DbWriteMode,
            rows: List<Pair<Long, String?>>,
        ): Either<org.tatrman.charon.core.CharonError, MoveResult> {
            val alloc = RootAllocator()
            return try {
                val source = inMemoryArrowSource(schema, rows, alloc)
                val target = JdbcAdbcWriter(provider).target(handle, "public", table, mode)
                ArrowPipe.pipe(
                    MoveRpc.MATERIALIZE,
                    source,
                    target,
                    Location.getDefaultInstance(),
                    Location.getDefaultInstance(),
                    PipeOptions(),
                )
            } finally {
                alloc.close()
            }
        }

        fun rowCount(
            handle: org.tatrman.charon.core.ConnectionHandle,
            table: String,
        ): Int =
            H2TestSupport.open(provider, handle).use { conn ->
                conn.createStatement().use { st ->
                    st.executeQuery("SELECT COUNT(*) FROM public.$table").use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
            }

        "CREATE creates the table and inserts all rows" {
            val h = H2TestSupport.handle("ingest-create")
            val r = ingest(h, "made", DbWriteMode.CREATE, listOf(1L to "a", 2L to "b", 3L to null))
            r.shouldBeInstanceOf<Either.Right<MoveResult>>()
            (r as Either.Right).value.rowCount shouldBe 3L
            rowCount(h, "made") shouldBe 3
        }

        "wide rows are sent before many of them wait" {
            val h = H2TestSupport.handle("ingest-wide")
            val sent = mutableListOf<Int>()
            val watched =
                object : DbConnectionProvider by provider {
                    override fun open(handle: ConnectionHandle): Connection =
                        countingInserts(provider.open(handle), sent)
                }

            fun write(
                table: String,
                rows: Int,
                name: String,
            ) = RootAllocator().use { alloc ->
                val source = inMemoryArrowSource(schema, List(rows) { it.toLong() to name }, alloc)
                val target = JdbcAdbcWriter(watched).target(h, "public", table, DbWriteMode.CREATE)
                val here = Location.getDefaultInstance()
                ArrowPipe.pipe(MoveRpc.MATERIALIZE, source, target, here, here, PipeOptions())
            }
            write("wide", 250, "x".repeat(100_000))
            // 4 MiB hold 41 rows, the 42nd is over it.
            sent shouldBe List(5) { 42 } + 40
            rowCount(h, "wide") shouldBe 250
            sent.clear()
            write("narrow", 2_500, "a")
            sent shouldBe listOf(1_000, 1_000, 500)
            rowCount(h, "narrow") shouldBe 2_500
        }

        "CREATE on an existing table → DbWritePreconditionException (FAILED_PRECONDITION)" {
            val h = H2TestSupport.handle("ingest-create-exists")
            H2TestSupport.exec(provider, h, "CREATE TABLE public.dupe (id BIGINT, name TEXT)")
            shouldThrow<DbWritePreconditionException> {
                ingest(h, "dupe", DbWriteMode.CREATE, listOf(1L to "a"))
            }
        }

        "REPLACE drops + recreates + inserts (old rows gone, new rows present)" {
            val h = H2TestSupport.handle("ingest-replace")
            H2TestSupport.exec(
                provider,
                h,
                "CREATE TABLE public.swap (id BIGINT, name TEXT)",
                "INSERT INTO public.swap VALUES (99, 'old')",
            )
            val r = ingest(h, "swap", DbWriteMode.REPLACE, listOf(1L to "new1", 2L to "new2"))
            r.shouldBeInstanceOf<Either.Right<MoveResult>>()
            rowCount(h, "swap") shouldBe 2
            H2TestSupport.open(provider, h).use { conn ->
                conn.createStatement().use { st ->
                    st.executeQuery("SELECT COUNT(*) FROM public.swap WHERE name = 'old'").use { rs ->
                        rs.next()
                        rs.getInt(1) shouldBe 0
                    }
                }
            }
        }

        "APPEND adds to an existing compatible table" {
            val h = H2TestSupport.handle("ingest-append")
            ingest(h, "log", DbWriteMode.CREATE, listOf(1L to "a")).shouldBeInstanceOf<Either.Right<MoveResult>>()
            ingest(
                h,
                "log",
                DbWriteMode.APPEND,
                listOf(2L to "b", 3L to "c"),
            ).shouldBeInstanceOf<Either.Right<MoveResult>>()
            rowCount(h, "log") shouldBe 3
        }

        "APPEND onto a missing table → DbWritePreconditionException" {
            val h = H2TestSupport.handle("ingest-append-missing")
            shouldThrow<DbWritePreconditionException> {
                ingest(h, "absent", DbWriteMode.APPEND, listOf(1L to "a"))
            }
        }

        "APPEND with an incompatible existing schema → DbWritePreconditionException naming the column" {
            val h = H2TestSupport.handle("ingest-append-incompat")
            // Existing table has a different column type than the source schema.
            H2TestSupport.exec(provider, h, "CREATE TABLE public.bad (id BIGINT, name INTEGER)")
            val ex =
                shouldThrow<DbWritePreconditionException> {
                    ingest(h, "bad", DbWriteMode.APPEND, listOf(1L to "a"))
                }
            ex.message!!.contains("name") shouldBe true
        }

        "a mid-commit constraint fault rolls the whole transaction back (no partial write)" {
            val h = H2TestSupport.handle("ingest-rollback")
            // name is NOT NULL; the second row carries a null name → the batch
            // executeBatch at commit fails → ArrowPipe calls discard (ROLLBACK).
            H2TestSupport.exec(provider, h, "CREATE TABLE public.strict (id BIGINT, name TEXT NOT NULL)")
            val r = ingest(h, "strict", DbWriteMode.APPEND, listOf(1L to "ok", 2L to null))
            r.shouldBeInstanceOf<Either.Left<org.tatrman.charon.core.CharonError>>()
            // Rolled back: not even the first (valid) row landed.
            rowCount(h, "strict") shouldBe 0
        }

        "extract ∘ ingest is schema-stable (CREATE then re-extract fingerprints identically)" {
            val h = H2TestSupport.handle("ingest-roundtrip")
            ingest(
                h,
                "rt",
                DbWriteMode.CREATE,
                listOf(1L to "a", 2L to "b"),
            ).shouldBeInstanceOf<Either.Right<MoveResult>>()
            RootAllocator().use { alloc ->
                JdbcAdbcReader(provider, alloc).source(h, "public", "rt", 65536).open()!!.use { rd ->
                    Integrity.fingerprint(rd.vectorSchemaRoot.schema) shouldBe Integrity.fingerprint(schema)
                }
            }
        }
    })

// --- In-memory Arrow IPC source for the ingest pipe ---

private fun inMemoryArrowSource(
    schema: Schema,
    rows: List<Pair<Long, String?>>,
    alloc: RootAllocator,
): Source {
    val out = ByteArrayOutputStream()
    VectorSchemaRoot.create(schema, alloc).use { root ->
        val idVec = root.getVector("id") as BigIntVector
        val nameVec = root.getVector("name") as VarCharVector
        idVec.allocateNew(rows.size)
        nameVec.allocateNew()
        rows.forEachIndexed { i, (id, name) ->
            idVec.setSafe(i, id)
            if (name == null) nameVec.setNull(i) else nameVec.setSafe(i, name.toByteArray(Charsets.UTF_8))
        }
        root.rowCount = rows.size
        ArrowStreamWriter(root, null, out).use { w ->
            w.start()
            w.writeBatch()
            w.end()
        }
    }
    val bytes = out.toByteArray()
    return object : Source {
        override fun open(): ArrowReader = ArrowStreamReader(ByteArrayInputStream(bytes), alloc)

        override fun kind(): LocationKind = LocationKind.SEAWEED

        override fun ref(): String = "in-memory"
    }
}
