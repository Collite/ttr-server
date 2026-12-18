// SPDX-License-Identifier: Apache-2.0
package org.tatrman.pgmq

/**
 * The vendored pgmq 1.13.0 SQL-only install lives at `db/pgmq/V2__pgmq_1_13_0.sql`.
 * The owning service includes this location in its Flyway configuration alongside its own migrations.
 * Pipeline, for example, supplies `V1__pipeline.sql` and `V3__queues.sql` from its service location.
 *
 * ```kotlin
 * Flyway.configure().dataSource(ds).locations("classpath:db/pipeline", PgmqMigrations.LOCATION).load().migrate()
 * ```
 */
object PgmqMigrations {
    const val LOCATION: String = "classpath:db/pgmq"
    const val VERSION: String = "1.13.0"
}
