// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import com.typesafe.config.ConfigFactory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.annotation.Tags
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.flywaydb.core.api.FlywayException
import org.tatrman.docwh.store.CorpusStores
import org.tatrman.docwh.store.adapters.age.AgeGraphAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedGraphAdapter

/**
 * `docwh.store.storage.graph = age` on a docwh-pg-shaped database: the service refuses
 * at startup, naming what is missing, instead of failing every ingest. Flyway's V6_1 creates the graph where the
 * `age` extension exists and refuses by name where the role lacks the `ag_catalog` grant; where the extension came
 * after the migration (V6_1 skipped), the age arm's startup check names V6_1 as the repair. One container, the
 * prerequisites added one by one.
 */
@ApplyExtension(DocwhImageGate::class)
@Tags("component")
class AgeStartupSpec :
    StringSpec({
        val pg = DocwhPg.container()

        beforeSpec {
            pg.start()
            DocwhPg.provision(pg, grantAgCatalog = false)
            // a second database the extension reaches only after its first migrate
            DocwhPg.connect(pg).use { su ->
                su.createStatement().use { it.execute("CREATE DATABASE late OWNER ${DocwhPg.APP_ROLE}") }
            }
            DocwhPg.connect(pg, "late").use { su ->
                su.createStatement().use { it.execute("CREATE EXTENSION IF NOT EXISTS vector") }
            }
        }
        afterSpec { pg.stop() }

        fun start(
            db: String = DocwhPg.APP_DB,
            graph: String = "age",
        ) = CorpusStores.fromConfig(
            ConfigFactory.parseString(
                """
                docwh.store.storage.profile = postgres
                docwh.store.storage.graph = $graph
                docwh.store.db.url = "${DocwhPg.url(pg, db)}"
                docwh.store.db.user = ${DocwhPg.APP_ROLE}
                docwh.store.db.password = ${DocwhPg.APP_ROLE}
                """.trimIndent(),
            ),
        )

        "the age extension without the grant → V6_1 refuses the migration, naming the grant" {
            val e = shouldThrow<FlywayException> { start() }
            e.message shouldContain "has no USAGE on schema ag_catalog"
            e.message shouldContain "GRANT USAGE ON SCHEMA ag_catalog TO ${DocwhPg.APP_ROLE}"
            // the adjacency arm cannot start on it either: the migration is the database's, not the arm's
            shouldThrow<FlywayException> { start(graph = "adjacency") }
        }

        "the grant → V6_1 creates the graph and the AGE arm starts" {
            DocwhPg.connect(pg, DocwhPg.APP_DB).use { su ->
                su.createStatement().use { it.execute("GRANT USAGE ON SCHEMA ag_catalog TO ${DocwhPg.APP_ROLE}") }
            }
            start().graph.shouldBeInstanceOf<AgeGraphAdapter>()
        }

        "no extension at migrate time → V6_1 skips; the extension later → the age arm names V6_1 as the repair" {
            start(db = "late", graph = "adjacency").graph.shouldBeInstanceOf<ExposedGraphAdapter>()
            DocwhPg.connect(pg, "late").use { su ->
                su.createStatement().use {
                    it.execute("CREATE EXTENSION age")
                    it.execute("GRANT USAGE ON SCHEMA ag_catalog TO ${DocwhPg.APP_ROLE}")
                }
            }
            val e = shouldThrow<IllegalStateException> { start(db = "late") }
            e.message shouldContain "the graph 'docwh_graph' (MISSING"
            e.message shouldContain "run db/migration/V6_1__age_graph.sql again as '${DocwhPg.APP_ROLE}'"

            // the repair, as the message says
            CorpusStores
                .pool(
                    jdbcUrl = DocwhPg.url(pg, "late"),
                    user = DocwhPg.APP_ROLE,
                    password = DocwhPg.APP_ROLE,
                    maximumPoolSize = 1,
                    connectionInitSql = null,
                ).use { ds -> ds.connection.use { DocwhPg.runScript(it, "db/migration/V6_1__age_graph.sql") } }
            start(db = "late").graph.shouldBeInstanceOf<AgeGraphAdapter>()
        }
    })
