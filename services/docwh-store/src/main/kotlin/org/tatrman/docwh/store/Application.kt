// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store

import com.typesafe.config.ConfigFactory
import io.ktor.http.ContentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.slf4j.LoggerFactory
import org.tatrman.docwh.store.http.adminRoutes
import org.tatrman.docwh.store.http.browseRoutes
import org.tatrman.docwh.store.http.dxLoadRoutes
import org.tatrman.docwh.store.http.graphAdminRoutes
import org.tatrman.docwh.store.http.lemmaAdminRoutes
import org.tatrman.docwh.store.http.loadRoutes
import org.tatrman.docwh.store.http.notebookRoutes
import org.tatrman.docwh.store.http.searchRoutes
import org.tatrman.docwh.store.http.runStateRoutes
import org.tatrman.docwh.store.http.vectorRoutes
import org.tatrman.docwh.store.http.unitRoutes
import shared.ktor.serveUntilStopped

private val log = LoggerFactory.getLogger("org.tatrman.docwh.store.Application")

/**
 * Bootstrap. The `App.kt` does only wiring.
 *
 * Two Ktor servers (`docwh.store.{http.port=7261, probe.port=7260}`):
 *  - probe server (7260): `/health`, `/ready`, `/status`, `/metrics`.
 *  - API server (7261): the REST corpus surface.
 *
 * The corpus planes are selected by `docwh.store.storage.profile` ([CorpusStores]):
 * `memory` (the default — pod runs with no DB; ingest→query round-trips in-process)
 * or `postgres` (deploy). `/ready` reports 200 once the stores wire.
 *
 * The concept mirror's first refresh is asynchronous: it is the poll's first tick, started after the
 * API server and beside the probe server. Until it commits, the mirror holds what the database held at boot — a load
 * that names a concept it does not hold yet writes no edge, and the refresh links it when the concept arrives.
 */
fun main() {
    val config = ConfigFactory.load()
    val httpPort = config.getInt("docwh.store.http.port")
    val probePort = config.getInt("docwh.store.probe.port")

    val meterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    val stores = CorpusStores.fromConfig(config)
    log.info("docwh-store corpus stores wired (profile={})", stores.profile)

    val services = CorpusServices.of(stores, config, meterRegistry)

    embeddedServer(Netty, port = httpPort, host = "0.0.0.0", module = {
        apiModule(services)
    }).start(wait = false)
    log.info("docwh-store REST API started on :{}", httpPort)

    // the concept mirror's poll, its first refresh at once and off this thread: with the late link
    // it may scan every active Mention, so it must not hold back the probe server below — the liveness probe would
    // kill the pod mid-scan. A failure is logged, and the mirror keeps what it holds.
    services.conceptMirror?.poll(CoroutineScope(SupervisorJob() + Dispatchers.IO), services.snapshotPoll)

    embeddedServer(Netty, port = probePort, host = "0.0.0.0", module = {
        probeModule(meterRegistry, stores.profile)
    }).serveUntilStopped(ports = listOf(probePort, httpPort))
}

fun Application.apiModule(services: CorpusServices) {
    install(ContentNegotiation) { json() }
    routing {
        searchRoutes(services.queries, services.context)
        notebookRoutes(services.notebooks, services.identity)
        browseRoutes(services.browse, services.identity)
        graphAdminRoutes(services.conceptMirror, services.graphMigration, services.identity)
        loadRoutes(services.ingestion, services.pageLoad, services.identity)
        dxLoadRoutes(
            services.annotationLoad,
            services.ingestion,
            services.identity,
            services.withdraw,
            services.graphArm,
        )
        unitRoutes(services.reads, services.identity)
        adminRoutes(services.pageEmbedding, services.identity)
        lemmaAdminRoutes(services.lemmas, services.identity)
        vectorRoutes(services.vectorLoad, services.identity)
        runStateRoutes(services.annotationLoad, services.identity)
    }
    monitor.subscribe(ApplicationStopping) { log.info("docwh-store API shutting down") }
}

fun Application.probeModule(
    meterRegistry: PrometheusMeterRegistry,
    storageProfile: String,
) {
    install(ContentNegotiation) { json() }
    routing {
        get("/health") { call.respond(buildJsonObject { put("status", "UP") }) }
        // Ready once the corpus planes are wired. The vector/AGE extension checks
        // could join this gate later.
        get("/ready") {
            call.respond(
                buildJsonObject {
                    put("status", "UP")
                    put("profile", storageProfile)
                },
            )
        }
        get("/status") {
            call.respond(
                buildJsonObject {
                    put("service", "docwh-store")
                    put("profile", storageProfile)
                    put("planes", "relational + fulltext + vector + graph")
                },
            )
        }
        get("/metrics") { call.respondText(meterRegistry.scrape(), ContentType.Text.Plain) }
    }
}
