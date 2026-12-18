// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import com.zaxxer.hikari.HikariDataSource
import io.kotest.core.annotation.Tags
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.FunSpec
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.tatrman.docwh.store.adapters.exposed.ExposedAnnotationAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedRelationalAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedTransactor
import org.tatrman.docwh.store.engineTypeRecords

/**
 * The `AnnotationPort` contract (`AnnotationPortContract`, written once) on the Exposed adapter over
 * the `docwh-postgres` image, Flyway V1–V5 applied as the service applies them. One database for every case; each
 * case makes its own source and runs.
 */
@ApplyExtension(DocwhImageGate::class)
@Tags("component")
class ExposedAnnotationAdapterSpec :
    FunSpec({
        val pg = DocwhPg.container()
        lateinit var ds: HikariDataSource
        lateinit var arm: AnnotationArm

        beforeSpec {
            pg.start()
            DocwhPg.provision(pg)
            ds = DocwhPg.pool(pg)
            Flyway
                .configure()
                .dataSource(ds)
                .load()
                .migrate()
            val tx = ExposedTransactor(Database.connect(ds))
            val annotations = ExposedAnnotationAdapter()
            tx.inTransaction { annotations.upsertTypes(engineTypeRecords()) }
            arm = AnnotationArm(ExposedRelationalAdapter(), annotations, tx)
        }
        afterSpec {
            ds.close()
            pg.stop()
        }

        annotationPortContract("postgres") { arm }
    })
