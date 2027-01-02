// SPDX-License-Identifier: Apache-2.0
// Charon (Arrow data mover, strangler ④) — history-preserving transplant from kantheon (pin 860fd90),
// re-homed onto the platform build (PL-P3.S1.T2). Reworked off kantheon's shared:proto + published
// tatrman ktor/otel/logging helper libs onto :proto:hall-proto + inline micrometer (platform precedent);
// jib dropped (T6 packages via installDist + a house Dockerfile like radegast). Behavior-unchanged:
// the transplanted Kotest suites stay green; the Arrow --add-opens and the bench entry point are kept.
plugins {
    application
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.jib)
}

val osArch = System.getProperty("os.arch").lowercase()
val isArm64 = osArch.contains("aarch64") || osArch.contains("arm64")
val isCi = System.getenv("CI") != null

// CH-P1.T7 (CH-D4/D7): the server builds Kotlin service images with Jib (release-image.yml
// `./gradlew :path:jib`), the platform precedent — the platform's installDist + Dockerfile is
// dropped. Image named `charon` (CH-D7 ratified). Arrow's netty allocator needs the NIO
// opens at runtime, carried here as container jvmFlags (the installDist launcher's
// applicationDefaultJvmArgs above stays for `just`/local dist runs).
jib {
    from {
        image = "ghcr.io/collite/eclipse-temurin:21-jre" // mirror of the Docker official image (mirror-base-images.yml)
        platforms {
            if (isCi) {
                platform {
                    architecture = "arm64"
                    os = "linux"
                }
                platform {
                    architecture = "amd64"
                    os = "linux"
                }
            } else {
                platform {
                    architecture = if (isArm64) "arm64" else "amd64"
                    os = "linux"
                }
            }
        }
    }
    to {
        image = "charon:dev"
    }
    container {
        mainClass = "org.tatrman.charon.ApplicationKt"
        ports = listOf("7250", "7251")
        // Batches come and go outside the Java heap. With glibc's many pools that memory is not given back, and a
        // container of 1 GiB was killed after a few seconds of large moves, while Java stayed inside its own limits.
        // glibc also raises, by itself, the size from which a block goes back to the system when it is freed, up to
        // 32 MiB: it then keeps the blocks of large batches. A fixed 128 KiB, its own first value, ends that.
        environment = mapOf("MALLOC_ARENA_MAX" to "2", "MALLOC_MMAP_THRESHOLD_" to "131072")
        jvmFlags =
            listOf(
                "--add-opens=java.base/java.nio=ALL-UNNAMED",
                "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
            )
    }
}

application {
    mainClass.set("org.tatrman.charon.ApplicationKt")
    // Arrow's netty allocator uses NIO internals the JVM 9+ module system blocks — the installDist
    // launcher (the deployed image entrypoint) needs these opens or the first move crashes at runtime.
    applicationDefaultJvmArgs =
        listOf(
            "--add-opens=java.base/java.nio=ALL-UNNAMED",
            "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
        )
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
    // Arrow Java 18.x needs `--add-opens=java.base/java.nio=ALL-UNNAMED` for its Netty memory
    // allocator. Without it, the first `allocateNew` in a test crashes inside `MemoryUtil.<clinit>`
    // (arrow-memory-netty's allocator uses NIO internals the JVM 9+ module system blocks).
    jvmArgs(
        "--add-opens=java.base/java.nio=ALL-UNNAMED",
        "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
    )
    systemProperty("file.encoding", "UTF-8")
    // What the image will carry, for ImageEnvironmentSpec.
    systemProperty(
        "charon.image.environment",
        jib.container.environment.entries
            .joinToString("\n") { (name, value) -> "$name=$value" },
    )
}

// Charon move-core micro-bench. The bench lives on the test classpath
// (`src/test/.../bench/MovePipeBench.kt`); this gives it the single documented entry point
// `./gradlew :services:charon:bench`. Kept runnable, excluded from CI (PL-P3.S1.T2).
tasks.register<JavaExec>("bench") {
    group = "verification"
    description = "Run the Charon move-core micro-bench (rows/s + MB/s; network-free)."
    mainClass.set("org.tatrman.charon.bench.MovePipeBenchKt")
    classpath = sourceSets.test.get().runtimeClasspath
    jvmArgs(
        "--add-opens=java.base/java.nio=ALL-UNNAMED",
        "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
    )
}

dependencies {
    // The ④ transfer proto: transfer.v1 (CharonService) + metis.v1 (the worker-session
    // endpoint's wire — CharonMetisInteropSpec / MetisWorkerGateway) + org.tatrman.common.v1.
    // CH-P1/CH-D2: both now ride the server's :shared:proto umbrella (published as
    // server-proto) beside worker.v1/plan.v1/etc.; the platform-only :proto:hall-proto is
    // left behind (charon carries only transfer.v1 + metis.v1, its own two protos).
    implementation(project(":shared:proto"))
    // CH-D5 — the published transfer seam (MoveExecutor + Plan + Either + CharonError +
    // MoveRpc + LocationKind), extracted from core/ so radegast embeds it in-process at
    // CH-P2 without depending on this whole service. `api` because the service's own core
    // (CharonMoveExecutor, MovePlanner, the legality matrix) references these types in
    // public signatures. Same package `org.tatrman.charon.core` — a deliberate split.
    api(project(":shared:libs:kotlin:transfer-core"))
    // CH-D4 house bootstrap: the shared ktor base (ContentNegotiation/CORS/CallLogging/
    // ForwardedHeaders) via installKtorServerBase — charon was the last service hand-rolling
    // its Ktor module; this aligns it with the 9 siblings. (logging-config/otel-config +
    // KtorServerBootstrap engine adoption deferred — see Application.kt: charon keeps its
    // Netty probe server + prometheus /metrics; no unwired otel spans, no logback conflict.)
    implementation(project(":shared:libs:kotlin:ktor-configurator"))

    implementation(libs.kotlinx.coroutines.core)

    // Ktor — HTTP probes/status/metrics/refresh only (the real surface is the gRPC service).
    implementation(platform(libs.ktor.bom))
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.json)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.call.logging)
    // Metrics — Prometheus scrape. Observability is inline micrometer (no otel transplant; platform precedent).
    implementation(libs.micrometer.registry.prometheus)
    implementation(libs.slf4j.api)
    implementation(libs.logback.classic)

    // gRPC — NettyServerBuilder direct (charon idiom). Stubs come via :proto:hall-proto's `api`.
    implementation(libs.grpc.stub)
    implementation(libs.grpc.protobuf)
    implementation(libs.grpc.kotlin.stub)
    implementation(libs.grpc.netty.shaded)
    implementation(libs.grpc.services)

    // Arrow — the universal exchange format (IPC reader/writer ship inside arrow-vector in 18.x).
    implementation(libs.arrow.vector)
    implementation(libs.arrow.memory.netty)

    // Object-store + DB edges: Seaweed(S3), Redis, PG/MSSQL JDBC behind a Hikari pool per connection.
    implementation(libs.aws.sdk.s3)
    implementation(libs.lettuce.core)
    implementation(libs.postgresql)
    implementation(libs.mssql.jdbc)
    implementation(libs.hikaricp)
    // Connection-registry YAML. NOTE: the file-based registry is replaced by the secret-store SPI at
    // PL-P3.S1.T5 (per-transfer resolution); jackson-yaml stays until that lands.
    implementation(libs.jackson.databind)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson.dataformat.yaml)

    // HOCON
    implementation(libs.typesafe.config)

    testImplementation(libs.bundles.kotest)
    testImplementation(libs.mockk)
    // In-process Ktor host for the HTTP probe/status route specs.
    testImplementation(libs.ktor.server.test.host)
    // In-process gRPC server for the component suite (the five RPCs over an in-process channel).
    testImplementation(libs.grpc.inprocess)
    // H2 in-memory DB — the unit-test stand-in JDBC driver for the DB-edge round-trips (real PG/MSSQL
    // dialect fidelity is the separate integration suite).
    testImplementation(libs.h2)
    // Testcontainers PG — the real query source for the T3 frozen contract tests (postgres:16-alpine,
    // the platform services' image).
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(project(":shared:libs:kotlin:component-testkit"))

    // Component tier: tables of a real PostgreSQL and a real SQL Server.
    "componentTestImplementation"(project(":shared:libs:kotlin:component-testkit"))
    "componentTestImplementation"(project(":shared:proto"))
    "componentTestImplementation"(libs.mockk)
    "componentTestImplementation"(libs.arrow.vector)
    "componentTestImplementation"(libs.arrow.memory.netty)
    "componentTestImplementation"(libs.aws.sdk.s3)
    "componentTestImplementation"(libs.grpc.protobuf)
    "componentTestImplementation"(libs.micrometer.registry.prometheus)
}

tasks.named<Test>("componentTest") {
    jvmArgs(
        "--add-opens=java.base/java.nio=ALL-UNNAMED",
        "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
    )
    System.getProperty("mssqlLocal")?.let { systemProperty("mssqlLocal", it) }
}
