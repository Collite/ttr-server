// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.annotation.Tags
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.sql.Connection
import java.sql.SQLException

/**
 * The privilege and session facts the deployment and Flyway tasks
 * build on, pinned against the real image (AGE 1.8.0, PG18). Each case states a
 * fact.
 */
@ApplyExtension(DocwhImageGate::class)
@Tags("component")
class AgePrivilegeSpec :
    StringSpec({
        val preloaded = DocwhPg.container(preload = true)
        val plain = DocwhPg.container(preload = false)

        beforeSpec {
            preloaded.start()
            plain.start()
            DocwhPg.provision(preloaded, grantAgCatalog = false)
            DocwhPg.provision(plain, grantAgCatalog = true)
        }
        afterSpec {
            preloaded.stop()
            plain.stop()
        }

        "CREATE EXTENSION age needs a superuser — the cluster's postInit, not the app's Flyway" {
            DocwhPg.connect(preloaded).use { su -> su.exec("CREATE DATABASE fresh OWNER ${DocwhPg.APP_ROLE}") }
            DocwhPg.connect(preloaded, "fresh", DocwhPg.APP_ROLE).use { app ->
                shouldThrow<SQLException> { app.exec("CREATE EXTENSION age") }.message shouldContain "Must be superuser"
            }
        }

        "the app role cannot LOAD 'age' — with AGE preloaded it does not need to" {
            DocwhPg.connect(preloaded, DocwhPg.APP_DB, DocwhPg.APP_ROLE).use { app ->
                shouldThrow<SQLException> { app.exec("LOAD 'age'") }.message shouldContain
                    "access to library \"age\" is not allowed"
            }
        }

        "without GRANT USAGE ON SCHEMA ag_catalog the app role cannot reach AGE at all" {
            DocwhPg.connect(preloaded, DocwhPg.APP_DB, DocwhPg.APP_ROLE).use { app ->
                shouldThrow<SQLException> {
                    app.exec(
                        "SELECT ag_catalog.create_graph('g_nogrant')",
                    )
                }.message shouldContain
                    "permission denied for schema ag_catalog"
            }
            DocwhPg.connect(preloaded, DocwhPg.APP_DB).use { su ->
                su.exec("GRANT USAGE ON SCHEMA ag_catalog TO ${DocwhPg.APP_ROLE}")
            }
        }

        "with the grant: ag_catalog must be on the search_path, and LAST keeps DDL in public" {
            DocwhPg.connect(preloaded, DocwhPg.APP_DB, DocwhPg.APP_ROLE).use { app ->
                shouldThrow<SQLException> {
                    app.exec(
                        "SELECT ag_catalog.create_graph('g_nopath')",
                    )
                }.message shouldContain
                    "graphid_ops"
            }
            DocwhPg.connect(preloaded, DocwhPg.APP_DB, DocwhPg.APP_ROLE).use { app ->
                app.exec("SET search_path = \"\$user\", public, ag_catalog")
                app.exec("SELECT ag_catalog.create_graph('g_path')")
                app.exec(
                    "SELECT * FROM ag_catalog.cypher('g_path', \$\$ CREATE (:Unit {id: 1}) \$\$) AS (v ag_catalog.agtype)",
                )
                app.exec("CREATE TABLE probe_after_age (x int)")
                app.scalar("SELECT schemaname FROM pg_tables WHERE tablename = 'probe_after_age'") shouldBe "public"
                // the app role owns the graph schema it created
                app.scalar("SELECT nspowner::regrole::text FROM pg_namespace WHERE nspname = 'g_path'") shouldBe
                    DocwhPg.APP_ROLE
            }
        }

        "without preload a superuser session works once LOAD 'age' ran (the per-connection preamble)" {
            DocwhPg.connect(plain, DocwhPg.APP_DB).use { su ->
                su.exec("LOAD 'age'")
                su.exec("SET search_path = \"\$user\", public, ag_catalog")
                su.exec("SELECT create_graph('g_plain')")
                su.scalar("SELECT * FROM cypher('g_plain', \$\$ RETURN 1 \$\$) AS (v agtype)") shouldBe "1"
            }
        }

        "without preload and without LOAD the parser hook is missing" {
            DocwhPg.connect(plain, DocwhPg.APP_DB).use { su ->
                su.exec("SET search_path = \"\$user\", public, ag_catalog")
                shouldThrow<SQLException> {
                    su.scalar("SELECT * FROM cypher('g_plain', \$\$ RETURN 1 \$\$) AS (v agtype)")
                }.message shouldContain "unhandled cypher(cstring) function call"
            }
        }

        "AGE pitfall: a skipped CREATE EXTENSION IF NOT EXISTS age poisons the transaction's ROLLBACK" {
            // Pinned AGE 1.8.0/PG18 behaviour, the reason V6 carries no CREATE EXTENSION.
            // If this case starts failing, AGE fixed it.
            DocwhPg.connect(preloaded, DocwhPg.APP_DB).use { su ->
                su.autoCommit = false
                su.exec("CREATE EXTENSION IF NOT EXISTS age")
                shouldThrow<SQLException> { su.exec("SELECT 1/0") }
                shouldThrow<SQLException> { su.rollback() }.message shouldContain "ResourceOwnerEnlarge"
            }
        }

        "a cypher write rolls back cleanly with the transaction (no poisoning without CREATE EXTENSION)" {
            DocwhPg.connect(preloaded, DocwhPg.APP_DB, DocwhPg.APP_ROLE).use { app ->
                app.exec("SET search_path = \"\$user\", public, ag_catalog")
                app.autoCommit = false
                app.exec("INSERT INTO probe_after_age VALUES (1)")
                app.exec("SELECT * FROM cypher('g_path', \$\$ CREATE (:Unit {id: 2}) \$\$) AS (v agtype)")
                shouldThrow<SQLException> {
                    app.exec("SELECT * FROM cypher('g_path', \$\$ CREATE (:Unit {id: 1 / 0}) \$\$) AS (v agtype)")
                }
                app.rollback()
                app.autoCommit = true
                app.scalar("SELECT count(*) FROM probe_after_age") shouldBe "0"
                app.scalar(
                    "SELECT * FROM cypher('g_path', \$\$ MATCH (n:Unit) RETURN count(n) \$\$) AS (v agtype)",
                ) shouldBe
                    "1"
            }
        }
    })

private fun Connection.exec(sql: String) {
    createStatement().use { it.execute(sql) }
}

private fun Connection.scalar(sql: String): String? =
    createStatement().use { st ->
        st.executeQuery(sql).use { rs ->
            rs.next()
            rs.getString(1)
        }
    }
