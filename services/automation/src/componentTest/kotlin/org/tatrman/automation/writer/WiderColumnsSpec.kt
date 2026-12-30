// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.writer

import ch.qos.logback.classic.Level
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.postgresql.ds.PGSimpleDataSource
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.Logged
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.ApprovalFixture
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.BundleKind
import org.tatrman.automation.bundle.Checkout
import org.tatrman.automation.bundle.RecipeLoader
import org.tatrman.automation.bundle.completeWriterCatalogs
import org.tatrman.automation.identity.AuthorMap
import org.tatrman.ttr.metadata.model.ErSchema
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** What a refresh does to a verdict table whose whole numbers have another width than the catalog's. */
class WiderColumnsSpec :
    StringSpec({
        val owner = "au_wider_owner"
        LedgerTestDb.ready()
        LedgerTestDb.asSuperuser { sql ->
            sql.execute(
                "DO $$ BEGIN CREATE ROLE $owner LOGIN PASSWORD 'writer-test'; " +
                    "EXCEPTION WHEN duplicate_object THEN NULL; END $$",
            )
            sql.execute("GRANT CREATE ON DATABASE automation TO $owner")
        }

        fun admin(text: String) =
            LedgerTestDb.db.getDataSource().connection.use { c ->
                c.autoCommit = true
                c.createStatement().use { it.execute(text) }
            }
        admin("GRANT USAGE ON SCHEMA automation TO $owner")
        admin("GRANT SELECT ON automation.approvals TO $owner")
        val ds = LedgerTestDb.dataSource("automation", owner, "writer-test")

        fun sql(text: String) =
            ds.connection.use { c ->
                c.autoCommit = true
                c.createStatement().use { it.execute(text) }
            }

        fun strings(text: String): List<String?> =
            ds.connection.use { c ->
                c.createStatement().use { s ->
                    s.executeQuery(text).use { r -> buildList { while (r.next()) add(r.getString(1)) } }
                }
            }

        val root = ApprovalFixture.copyTo(tempdir().toPath().resolve("bundle"))
        completeWriterCatalogs(root)
        val bundle =
            RecipeLoader(AuthorMap(emptyMap()))
                .load(Checkout(root, "master", "0123456789abcdef", "po", "po@example.org"), BundleKind.SERVED)

        /** The bundle whose entity [name] has these types for its key `order_number` and for a new column `pieces`. */
        fun shaped(
            key: String,
            pieces: String,
            name: String = VERDICT,
        ): Bundle {
            val er = bundle.model.schemas.getValue("er") as ErSchema
            val entity = er.entities.values.single { it.qname.name == name }
            val added =
                entity.attributes.first().copy(
                    internalId = "pieces",
                    qname = entity.qname.copy(name = "$name.pieces"),
                    type = pieces,
                    nullable = true,
                    isKey = false,
                )
            val attributes =
                entity.attributes.map { if (it.qname.name.endsWith(".order_number")) it.copy(type = key) else it }
            val changed = entity.copy(attributes = attributes + added)
            val schemas = bundle.model.schemas + ("er" to er.copy(entities = er.entities + (entity.qname to changed)))
            return bundle.copy(model = bundle.model.copy(schemas = schemas))
        }

        val us = Ddl(ds, { listOf("us") }, inUse = Duration.ofMillis(300))

        fun types(
            schema: String = "us",
            table: String = VERDICT,
        ) = strings(
            "SELECT format_type(atttypid, atttypmod) FROM pg_attribute WHERE attrelid = '$schema.$table'::regclass " +
                "AND attname IN ('order_number', 'pieces') ORDER BY attname",
        )

        fun row(
            number: Any,
            pieces: Any,
            schema: String = "us",
        ) = sql(
            "INSERT INTO $schema.$VERDICT VALUES " +
                "('r', now(), $number, 'release', 'ok', 'fp', 'caller', now(), $pieces)",
        )

        fun rows(schema: String = "us") =
            strings("SELECT order_number || ' ' || pieces || ' ' || route FROM $schema.$VERDICT ORDER BY order_number")

        beforeEach { for (schema in listOf("us", "cz", "reports")) admin("DROP SCHEMA IF EXISTS $schema CASCADE") }
        afterSpec { for (schema in listOf("us", "cz", "reports")) admin("DROP SCHEMA IF EXISTS $schema CASCADE") }

        "a whole number becomes wider, in the key and beside it, and every row stays" {
            for ((from, to, most) in listOf(
                Triple("smallint" to "smallint", "int" to "integer", Short.MAX_VALUE),
                Triple("smallint" to "smallint", "bigint" to "bigint", Short.MAX_VALUE),
                Triple("int" to "integer", "bigint" to "bigint", Int.MAX_VALUE),
            )) {
                withClue("${from.first} to ${to.first}") {
                    admin("DROP SCHEMA IF EXISTS us CASCADE")
                    us.refresh(shaped(from.first, from.first))
                    types() shouldBe listOf(from.second, from.second)
                    row(1, -most.toLong())
                    row(most, most)
                    val before = rows()
                    val said =
                        Logged(Level.INFO).use {
                            us.refresh(shaped(to.first, to.first))
                            it.of(Ddl::class.java)
                        }
                    types() shouldBe listOf(to.second, to.second)
                    rows() shouldBe before
                    said shouldBe
                        listOf("order_number", "pieces").map {
                            "automation: us.$VERDICT.$it is ${to.second} now and was ${from.second}"
                        }
                    // The key and the trigger are those of before.
                    shouldThrow<SQLException> { row(1, 1) }.sqlState shouldBe "23505"
                    shouldThrow<SQLException> { sql("UPDATE us.$VERDICT SET route = 'hold'") }
                        .message!! shouldContain "immutable"
                }
            }
        }

        "a wider column is taken as it is, so an older bundle loads again and the newer one after it" {
            us.refresh(shaped("int", "smallint"))
            us.refresh(shaped("bigint", "int"))
            row(3_000_000_000, 100_000)
            val said =
                Logged(Level.INFO).use {
                    us.refresh(shaped("int", "smallint"))
                    types() shouldBe listOf("bigint", "integer")
                    row(3_000_000_001, 100_001)
                    us.refresh(shaped("bigint", "int"))
                    it.of(Ddl::class.java)
                }
            said.shouldBeEmpty()
            types() shouldBe listOf("bigint", "integer")
            rows() shouldBe listOf("3000000000 100000 release", "3000000001 100001 release")
        }

        "every other change of a type is refused as before" {
            val others =
                listOf(
                    "int" to "text",
                    "text" to "int",
                    "text" to "bigint",
                    "int" to "decimal",
                    "decimal" to "bigint",
                    "bigint" to "decimal(12,2)",
                    "int" to "float",
                    "real" to "float",
                    "bool" to "int",
                    "date" to "timestamp",
                    "varchar(10)" to "varchar(20)",
                )
            for ((from, to) in others) {
                withClue("$from to $to") {
                    admin("DROP SCHEMA IF EXISTS us CASCADE")
                    us.refresh(shaped("int", from))
                    val before = types()
                    val e = shouldThrow<AutomationException> { us.refresh(shaped("bigint", to)) }
                    e.code shouldBe ErrorCode.BUNDLE_INVALID
                    e.message!! shouldContain "destructive column change us.$VERDICT.pieces"
                    types() shouldBe before
                }
            }
        }

        "a table that is no recipe's keeps the width of its columns" {
            us.refresh(shaped("int", "int", "state_history"))
            val e = shouldThrow<AutomationException> { us.refresh(shaped("int", "bigint", "state_history")) }
            e.message!! shouldContain "destructive column change us.state_history.pieces (integer -> bigint)"
            types(table = "state_history") shouldBe listOf("integer")
        }

        "a view over the column refuses the refresh, and is named; without it the refresh goes on" {
            us.refresh(shaped("int", "int"))
            row(1, 2)
            sql("CREATE SCHEMA reports")
            sql("CREATE VIEW reports.by_route AS SELECT route, count(*) FROM us.$VERDICT GROUP BY route")
            sql("CREATE VIEW reports.pieces AS SELECT sum(pieces) FROM us.$VERDICT")
            sql("CREATE MATERIALIZED VIEW reports.a_day AS SELECT as_of, pieces FROM us.$VERDICT")
            val e = shouldThrow<AutomationException> { us.refresh(shaped("bigint", "bigint")) }
            e.code shouldBe ErrorCode.BUNDLE_INVALID
            e.message!! shouldContain
                "the column us.$VERDICT.pieces has to become bigint and is integer, and the view reports.a_day, " +
                "reports.pieces reads it"
            types() shouldBe listOf("integer", "integer")
            sql("DROP VIEW reports.pieces")
            sql("DROP MATERIALIZED VIEW reports.a_day")
            us.refresh(shaped("bigint", "bigint"))
            types() shouldBe listOf("bigint", "bigint")
            strings("SELECT count::text FROM reports.by_route") shouldBe listOf("1")
        }

        "a trigger that reads the column refuses the refresh as well" {
            us.refresh(shaped("int", "int"))
            sql(
                "CREATE TRIGGER told BEFORE INSERT ON us.$VERDICT FOR EACH ROW WHEN (NEW.pieces > 5) " +
                    "EXECUTE FUNCTION us.automation_verdict_immutable()",
            )
            val e = shouldThrow<AutomationException> { us.refresh(shaped("int", "bigint")) }
            e.code shouldBe ErrorCode.BUNDLE_INVALID
            e.message!! shouldContain "the column us.$VERDICT.pieces has to become bigint"
            e.message!! shouldContain "trigger told"
            e.message!! shouldNotContain "\n"
            types() shouldBe listOf("integer", "integer")
        }

        "a table that is in use refuses the refresh for now, and nothing of it has changed" {
            us.refresh(shaped("int", "int"))
            row(1, 2)
            ds.connection.use { reader ->
                reader.autoCommit = false
                reader.createStatement().use { it.executeQuery("SELECT * FROM us.$VERDICT").close() }
                val e = shouldThrow<AutomationException> { us.refresh(shaped("bigint", "bigint")) }
                e.code shouldBe ErrorCode.REFRESH_IN_PROGRESS
                e.message!! shouldContain "us.$VERDICT"
                e.message!! shouldNotContain "ALTER"
                reader.rollback()
            }
            types() shouldBe listOf("integer", "integer")
            us.refresh(shaped("bigint", "bigint"))
            types() shouldBe listOf("bigint", "bigint")
        }

        "a change that takes longer than the connection may be silent is carried out" {
            us.refresh(shaped("int", "int"))
            row(1, 2)
            // The pool of the service has such a limit too, a longer one.
            val impatient = LedgerTestDb.dataSource("automation", owner, "writer-test") as PGSimpleDataSource
            impatient.socketTimeout = 1
            ds.connection.use { reader ->
                reader.autoCommit = false
                reader.createStatement().use { it.executeQuery("SELECT * FROM us.$VERDICT").close() }
                val refresh =
                    CompletableFuture.runAsync {
                        Ddl(impatient, { listOf("us") }, inUse = Duration.ofSeconds(20))
                            .refresh(shaped("bigint", "bigint"))
                    }
                Thread.sleep(2_500)
                withClue("it still waits") { refresh.isDone shouldBe false }
                // This one stands behind the refresh, and must not take the new table for an empty one.
                val next = CompletableFuture.supplyAsync { rows() }
                Thread.sleep(500)
                withClue("the reader waits for the refresh") { next.isDone shouldBe false }
                reader.rollback()
                refresh.get(20, TimeUnit.SECONDS)
                next.get(20, TimeUnit.SECONDS) shouldBe listOf("1 2 release")
            }
            types() shouldBe listOf("bigint", "bigint")
        }

        "when one world's table cannot change, no world's does" {
            val both = Ddl(ds, { listOf("us", "cz") })
            both.refresh(shaped("int", "int"))
            row(1, 2)
            sql("CREATE VIEW cz.pieces AS SELECT pieces FROM cz.$VERDICT")
            val said =
                Logged(Level.INFO).use {
                    shouldThrow<AutomationException> { both.refresh(shaped("bigint", "bigint")) }
                        .message!! shouldContain "cz.pieces"
                    it.of(Ddl::class.java)
                }
            said.shouldBeEmpty()
            for (schema in listOf("us", "cz")) types(schema) shouldBe listOf("integer", "integer")
            sql("DROP VIEW cz.pieces")
            both.refresh(shaped("bigint", "bigint"))
            for (schema in listOf("us", "cz")) types(schema) shouldBe listOf("bigint", "bigint")
            rows() shouldBe listOf("1 2 release")
        }
    })

private const val VERDICT = "release_order_verdict"
