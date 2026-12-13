// SPDX-License-Identifier: Apache-2.0
plugins {
    base
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ktlint)
}

kotlin {
    jvmToolchain(21)
}

// Shared support for the **component** test tier (testing arc, Phase 1 Stage 1.2):
// pinned Testcontainers factories, a WireMock admin-API helper (the runtime
// fixture-load protocol the integration tier reuses), and the CI-gating
// condition for the amd64-only MSSQL image. Consumers wire it into their own
// `componentTest` source set:  `"componentTestImplementation"(project(...))`.
//
// Testcontainers + the Kotest framework API are `api` so they land on the
// consumer's componentTest compile classpath transitively.
dependencies {
    api(libs.testcontainers)
    api(libs.testcontainers.mssqlserver)
    api(libs.testcontainers.postgresql)
    // Kotest runner as `api` — carries the framework API (Condition/@Tags/Spec)
    // the testkit compiles against, and the engine consumers run specs with.
    api(libs.kotest.runner.junit5)

    // OpenApiDrift reads a running application's routing tree: every consumer is a Ktor service and
    // brings ktor-server-core itself, so the testkit only compiles against it.
    compileOnly(libs.ktor.server.core)

    implementation(libs.kotlin.stdlib)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.slf4j.api)

    testImplementation(libs.bundles.kotest)
    testImplementation(libs.ktor.server.core)
    testImplementation(libs.ktor.server.test.host)
}

tasks.test {
    useJUnitPlatform()
}
