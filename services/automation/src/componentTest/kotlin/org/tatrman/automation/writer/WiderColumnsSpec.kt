// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.writer

import ch.qos.logback.classic.Level
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.comparables.shouldBeLessThan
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
import org.tatrman.automation.journal.query
import org.tatrman.automation.workflow.await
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

        /** [of], but its entity [name] has these types for its key `order_number` and for a new column `pieces`. */
        fun shaped(
            key: String,
            pieces: String,
            name: String = VERDICT,
            of: Bundle = bundle,
        ): Bundle {
            val er = of.model.schemas.getValue("er") as ErSchema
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
            val schemas = of.model.schemas + ("er" to er.copy(entities = er.entities + (entity.qname to changed)))
            return of.copy(model = of.model.copy(schemas = schemas))
        }

        /** The tables of two recipes, both with `pieces`. */
        fun two(type: String) = shaped("int", type, OTHER, shaped("int", type))

        val us = Ddl(ds, { listOf("us") }, inUse = Duration.ofMillis(300))

        fun types(
            schema: String = "us",
            table: String = VERDICT,
        ) = strings(
            "SELECT format_type(atttypid, atttypmod) FROM pg_attribute WHERE attrelid = '$schema.$table'::regclass " +
                "AND attname IN ('order_number', 'pieces') ORDER BY attname",
        )

        /** Runs [block], and counts the tables that were written anew meanwhile. No rollback takes a count back. */
        fun rewritten(block: () -> Unit): Int {
            admin("CREATE SCHEMA counted")
            admin("CREATE SEQUENCE counted.rewrites MINVALUE 0")
            admin(
                "CREATE FUNCTION counted.one() RETURNS event_trigger LANGUAGE plpgsql SECURITY DEFINER AS " +
                    "'BEGIN PERFORM nextval(''counted.rewrites''); END'",
            )
            admin("CREATE EVENT TRIGGER counted ON table_rewrite EXECUTE FUNCTION counted.one()")
            try {
                block()
                return LedgerTestDb.db.getDataSource().connection.use { c ->
                    c.query("SELECT nextval('counted.rewrites')") { it.getInt(1) }.single()
                }
            } finally {
                admin("DROP SCHEMA counted CASCADE")
            }
        }

        fun waits(on: String) =
            strings("SELECT 1 FROM pg_locks WHERE NOT granted AND $on").isNotEmpty().takeIf { it }

        /** As the service has it: what is not said otherwise runs in REPEATABLE READ. */
        fun servicePool() =
            HikariDataSource(
                HikariConfig().apply {
                    dataSource = ds
                    maximumPoolSize = 3
                    isAutoCommit = false
                    transactionIsolation = "TRANSACTION_REPEATABLE_READ"
                },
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
                    strings(
                        "SELECT attname FROM pg_stats WHERE schemaname = 'us' AND tablename = '$VERDICT' " +
                            "AND attname IN ('order_number', 'pieces') ORDER BY attname",
                    ) shouldBe listOf("order_number", "pieces")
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
            e.message!! shouldBe
                "the column us.$VERDICT.pieces has to become bigint and is integer, and is used by: " +
                "materialized view reports.a_day, view reports.pieces. Drop that, refresh, and create it again"
            types() shouldBe listOf("integer", "integer")
            sql("DROP VIEW reports.pieces")
            sql("DROP MATERIALIZED VIEW reports.a_day")
            us.refresh(shaped("bigint", "bigint"))
            types() shouldBe listOf("bigint", "bigint")
            strings("SELECT count::text FROM reports.by_route") shouldBe listOf("1")
        }

        "a trigger and a policy that read the column refuse the refresh as well" {
            us.refresh(shaped("int", "int"))
            sql(
                "CREATE TRIGGER told BEFORE INSERT ON us.$VERDICT FOR EACH ROW WHEN (NEW.pieces > 5) " +
                    "EXECUTE FUNCTION us.automation_verdict_immutable()",
            )
            sql("CREATE POLICY few ON us.$VERDICT USING (pieces < 5)")
            val e = shouldThrow<AutomationException> { us.refresh(shaped("bigint", "bigint")) }
            e.code shouldBe ErrorCode.BUNDLE_INVALID
            // The key becomes wider too, and nothing uses it.
            e.message!! shouldBe
                "the column us.$VERDICT.pieces has to become bigint and is integer, and is used by: " +
                "policy few on table us.$VERDICT, trigger told on table us.$VERDICT. Drop that, refresh, " +
                "and create it again"
            types() shouldBe listOf("integer", "integer")
        }

        "what only the database knows of refuses the refresh with the database's own words" {
            us.refresh(shaped("int", "int"))
            sql("CREATE SCHEMA reports")
            sql("CREATE TABLE reports.kept (of us.$VERDICT)")
            val (e, said) =
                Logged(Level.INFO).use {
                    shouldThrow<AutomationException> { us.refresh(shaped("int", "bigint")) } to it.of(Ddl::class.java)
                }
            said.shouldBeEmpty()
            e.code shouldBe ErrorCode.BUNDLE_INVALID
            e.message!! shouldContain "the table us.$VERDICT has to become wider, and the database does not change it"
            e.message!! shouldContain "kept.of"
            e.message!! shouldNotContain "\n"
            types() shouldBe listOf("integer", "integer")
        }

        "whatever is in the way of one table is found before another is written anew, and all of it is named" {
            for ((free, viewed) in listOf(VERDICT to OTHER, OTHER to VERDICT)) {
                withClue("a view over $viewed") {
                    for (schema in listOf("us", "reports")) admin("DROP SCHEMA IF EXISTS $schema CASCADE")
                    us.refresh(two("int"))
                    sql("CREATE SCHEMA reports")
                    sql("CREATE VIEW reports.first AS SELECT pieces FROM us.$viewed")
                    rewritten {
                        shouldThrow<AutomationException> { us.refresh(two("bigint")) }
                            .message!! shouldContain "us.$viewed.pieces"
                    } shouldBe 0
                    sql("CREATE VIEW reports.second AS SELECT pieces FROM us.$free")
                    val both = shouldThrow<AutomationException> { us.refresh(two("bigint")) }.message!!
                    for (name in listOf("us.$viewed.pieces", "reports.first", "us.$free.pieces", "reports.second")) {
                        both shouldContain name
                    }
                    sql("DROP SCHEMA reports CASCADE")
                    rewritten { us.refresh(two("bigint")) } shouldBe 2
                    for (table in listOf(free, viewed)) types(table = table).last() shouldBe "bigint"
                }
            }
        }

        "whatever is in use costs no work: another table that grows, and the view of the approvals" {
            us.refresh(two("int"))
            for (used in listOf(VERDICT, OTHER, "approvals")) {
                withClue(used) {
                    ds.connection.use { reader ->
                        reader.autoCommit = false
                        reader.createStatement().use { it.executeQuery("SELECT * FROM us.$used").close() }
                        rewritten {
                            val e = shouldThrow<AutomationException> { us.refresh(two("bigint")) }
                            e.code shouldBe ErrorCode.REFRESH_IN_PROGRESS
                            e.message!! shouldContain "us.$used has to change and is in use"
                        } shouldBe 0
                        reader.rollback()
                    }
                }
            }
            rewritten { us.refresh(two("bigint")) } shouldBe 2
        }

        "a table that is in use refuses the refresh for now, and nothing of it has changed" {
            us.refresh(shaped("int", "int"))
            row(1, 2)
            ds.connection.use { reader ->
                reader.autoCommit = false
                reader.createStatement().use { it.executeQuery("SELECT * FROM us.$VERDICT").close() }
                val began = System.nanoTime()
                val e = shouldThrow<AutomationException> { us.refresh(shaped("bigint", "bigint")) }
                withClue("it waits as long as it is told") {
                    Duration.ofNanos(System.nanoTime() - began) shouldBeLessThan Duration.ofSeconds(5)
                }
                e.code shouldBe ErrorCode.REFRESH_IN_PROGRESS
                e.message!! shouldContain "us.$VERDICT"
                e.message!! shouldNotContain "ALTER"
                reader.rollback()
            }
            types() shouldBe listOf("integer", "integer")
            us.refresh(shaped("bigint", "bigint"))
            types() shouldBe listOf("bigint", "bigint")
        }

        "an obligation is written while a table is written anew" {
            us.refresh(shaped("int", "int"))
            sql("CREATE SCHEMA reports")
            sql(
                "CREATE TABLE reports.kept (run text, number integer, route text, " +
                    "FOREIGN KEY (run, number, route) REFERENCES us.$VERDICT (run, order_number, route))",
            )
            ds.connection.use { reader ->
                reader.autoCommit = false
                reader.createStatement().use { it.executeQuery("SELECT * FROM reports.kept").close() }
                val refresh =
                    CompletableFuture.runAsync {
                        Ddl(ds, { listOf("us") }, inUse = Duration.ofSeconds(20)).refresh(shaped("bigint", "bigint"))
                    }
                // The change itself asks for the table with the foreign key, after everything else of the refresh.
                await("the refresh waits in the change") { waits("relation = 'reports.kept'::regclass") }
                sql(
                    "SET lock_timeout = '2s'; INSERT INTO us.obligation " +
                        "(id, recipe, run, entity, key, kind, due, state, created_at) VALUES " +
                        "('1', 'r', 'run', 'order', '{}', 'inbound', current_date, 'open', now())",
                )
                withClue("the refresh still waits") { refresh.isDone shouldBe false }
                reader.rollback()
                refresh.get(20, TimeUnit.SECONDS)
            }
            types() shouldBe listOf("bigint", "bigint")
            strings("SELECT id FROM us.obligation") shouldBe listOf("1")
        }

        "a refresh and a report that wait for each other: the refresh is refused for now" {
            us.refresh(two("int"))
            val patient = Ddl(ds, { listOf("us") }, inUse = Duration.ofSeconds(20))
            // The refresh is to find out first, so the report does not look for a while; only a superuser may set it.
            LedgerTestDb.dataSource("automation", "automation", "automation").connection.use { report ->
                report.autoCommit = false
                report.createStatement().use { sql ->
                    sql.execute("SET deadlock_timeout = '15s'")
                    val (first, second) =
                        bundle.recipes.values
                            .mapNotNull { it.recipe.verdictSchema?.entity }
                            .filter { it == VERDICT || it == OTHER }
                    sql.executeQuery("SELECT * FROM us.$second").close()
                    val refresh =
                        CompletableFuture.supplyAsync {
                            shouldThrow<AutomationException> { patient.refresh(two("bigint")) }
                        }
                    await("the refresh waits for us.$second") { waits("relation = 'us.$second'::regclass") }
                    sql.executeQuery("SELECT * FROM us.$first").close()
                    val e = refresh.get(20, TimeUnit.SECONDS)
                    e.code shouldBe ErrorCode.REFRESH_IN_PROGRESS
                    e.message!! shouldContain "us.$second has to change and is in use"
                }
                report.rollback()
            }
            us.refresh(two("bigint"))
        }

        "a refresh that waited behind another one sees what that one changed, on the service's kind of pool" {
            for ((was, wanted) in listOf("int" to "bigint", "smallint" to "int")) {
                withClue("$was, which the other one makes bigint, and $wanted is wanted") {
                    admin("DROP SCHEMA IF EXISTS us CASCADE")
                    us.refresh(shaped(was, was))
                    row(1, 2)
                    servicePool().use { pool ->
                        ds.connection.use { other ->
                            other.autoCommit = false
                            other.createStatement().use { it.execute("SELECT pg_advisory_xact_lock(1096107092)") }
                            Logged(Level.INFO).use { logged ->
                                val refresh =
                                    CompletableFuture.runAsync {
                                        Ddl(pool, { listOf("us") }).refresh(shaped(wanted, wanted))
                                    }
                                await("the refresh waits") { waits("locktype = 'advisory'") }
                                other.createStatement().use {
                                    it.execute(
                                        "ALTER TABLE us.$VERDICT ALTER COLUMN order_number TYPE bigint, " +
                                            "ALTER COLUMN pieces TYPE bigint",
                                    )
                                }
                                other.commit()
                                refresh.get(20, TimeUnit.SECONDS)
                                logged.of(Ddl::class.java).shouldBeEmpty()
                            }
                        }
                    }
                    types() shouldBe listOf("bigint", "bigint")
                    rows() shouldBe listOf("1 2 release")
                }
            }
        }

        "statistics that cannot be made anew are told, and the refresh is done" {
            us.refresh(shaped("int", "int"))
            row(1, 2)
            ds.connection.use { reader ->
                reader.autoCommit = false
                reader.createStatement().use { it.executeQuery("SELECT * FROM us.$VERDICT").close() }
                ds.connection.use { next ->
                    next.autoCommit = false
                    Logged().use { logged ->
                        val refresh =
                            CompletableFuture.runAsync {
                                Ddl(ds, { listOf("us") }, inUse = Duration.ofSeconds(4))
                                    .refresh(shaped("bigint", "bigint"))
                            }
                        val table = "relation = 'us.$VERDICT'::regclass"
                        await("the refresh waits") { waits(table) }
                        // Gets the table right behind the refresh, keeps it, and lets everybody read and write.
                        val taken =
                            CompletableFuture.runAsync {
                                next.createStatement().use {
                                    it.execute("LOCK TABLE us.$VERDICT IN SHARE UPDATE EXCLUSIVE MODE")
                                }
                            }
                        await("the next one waits") { waits("$table AND mode = 'ShareUpdateExclusiveLock'") }
                        reader.rollback()
                        taken.get(20, TimeUnit.SECONDS)
                        refresh.get(20, TimeUnit.SECONDS)
                        logged.of(Ddl::class.java).single() shouldContain "us.$VERDICT has no statistics"
                    }
                    next.rollback()
                }
            }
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

/** Another recipe's table. */
private const val OTHER = "settle_verdict"
