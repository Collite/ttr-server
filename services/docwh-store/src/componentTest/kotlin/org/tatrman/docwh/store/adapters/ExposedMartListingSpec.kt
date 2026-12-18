// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import com.zaxxer.hikari.HikariDataSource
import io.kotest.core.annotation.Tags
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.tatrman.docwh.store.adapters.exposed.ExposedNotebookAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedRelationalAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedTransactor

/**
 * The mart listings' contract ([martListingContract]) on the Exposed adapters over the `docwh-postgres`
 * image, every Flyway migration applied as the service applies them: the order is the database's (`COLLATE "C"`, the
 * kind rank), the same as the memory profile's.
 */
@Tags("component")
@ApplyExtension(DocwhImageGate::class)
class ExposedMartListingSpec :
    FunSpec({
        val pg = DocwhPg.container()
        lateinit var ds: HikariDataSource
        lateinit var arm: ListingArm

        beforeSpec {
            pg.start()
            DocwhPg.provision(pg)
            ds = DocwhPg.pool(pg)
            Flyway
                .configure()
                .dataSource(ds)
                .load()
                .migrate()
            arm =
                ListingArm(
                    ExposedRelationalAdapter(),
                    ExposedNotebookAdapter(),
                    ExposedTransactor(Database.connect(ds)),
                )
        }
        afterSpec {
            ds.close()
            pg.stop()
        }

        martListingContract("postgres") { arm }
    })
