// SPDX-License-Identifier: Apache-2.0
import org.apache.tools.ant.taskdefs.condition.Os
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ktor)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.jib)
}

application {
    mainClass.set("org.tatrman.docwh.store.ApplicationKt")
}

val osArch = System.getProperty("os.arch").lowercase()
val isArm64 = osArch.contains("aarch64") || osArch.contains("arm64")
val isCi = System.getenv("CI") != null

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
        image = "docwh-store:dev"
    }
    container {
        mainClass = "org.tatrman.docwh.store.ApplicationKt"
        // probes (7260) and the REST API (7261)
        ports = listOf("7260", "7261")
    }
    dockerClient {
        executable = "docker"
        val targetSocket =
            System.getenv("DOCKER_HOST") ?: if (Os.isFamily(Os.FAMILY_MAC)) {
                "unix://${System.getProperty("user.home")}/.rd/docker.sock"
            } else {
                "npipe:////./pipe/docker_engine"
            }
        environment = mapOf("DOCKER_HOST" to targetSocket)
    }
}

// The DX fixtures have one source: the contracts at the top of shared/proto/fixtures/dx, the pack below.
val dxFixtures = rootProject.file("shared/proto/fixtures/dx")
val dxContracts = dxFixtures

tasks.test {
    useJUnitPlatform()
    systemProperty("file.encoding", "UTF-8")

    val pack = dxFixtures.resolve("packs/hartland-mini")
    inputs.dir(dxContracts).withPropertyName("dxFixtures").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(pack).withPropertyName("dxPack").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("dx.fixtures", dxContracts.absolutePath)
    systemProperty("dx.pack.dir", pack.absolutePath)

    providers.gradleProperty("docwh.library.fixtures").orNull?.let { path ->
        val library = rootProject.file(path)
        inputs.dir(library).withPropertyName("dxLibraryFixtures").withPathSensitivity(PathSensitivity.RELATIVE)
        systemProperty("dx.library.fixtures", library.absolutePath)
    }
}

tasks.named<Test>("componentTest") {
    inputs
        .files(
            dxContracts.resolve("loadSource.json"),
            dxContracts.resolve("loadAnnotations.json"),
            dxContracts.resolve("loadLemmas.json"),
        ).withPropertyName("dxFixtures")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("dx.fixtures", dxContracts.absolutePath)

    providers.gradleProperty("docwh.postgres.image").orNull?.let { systemProperty("docwh.postgres.image", it) }
    // Without an image the database specs are skipped; this flag makes a missing image fail them instead.
    val requireImage =
        providers
            .gradleProperty("docwh.store.requireImage")
            .orElse(providers.environmentVariable("DOCWH_STORE_REQUIRE_IMAGE"))
    systemProperty("docwh.store.requireImage", requireImage.getOrElse("false"))
    providers.gradleProperty("docwh.store.bench").orNull?.let { systemProperty("docwh.store.bench", it) }
    providers.gradleProperty("docwh.store.bench.scale").orNull?.let { systemProperty("docwh.store.bench.scale", it) }
    providers.gradleProperty("docwh.store.bench.out").orNull?.let { systemProperty("docwh.store.bench.out", it) }
    testLogging {
        showStandardStreams = true
        events("skipped")
    }
}

dependencies {
    implementation(project(":shared:proto-docwh"))
    implementation(project(":shared:proto"))
    implementation(project(":shared:libs:kotlin:dx-protocol"))
    implementation(project(":shared:libs:kotlin:ktor-configurator"))
    implementation(project(":shared:libs:kotlin:otel-config"))
    implementation(project(":shared:libs:kotlin:logging-config"))
    implementation(project(":shared:libs:kotlin:mcp-identity"))

    implementation(libs.kotlin.stdlib)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.opentelemetry)
    implementation(libs.micrometer.registry.prometheus)
    implementation(libs.otel.logback.appender)
    implementation(libs.slf4j.api)
    implementation(libs.logback.classic)
    implementation(libs.typesafe.config)
    implementation(libs.auth0.java.jwt)

    implementation(libs.exposed.core)
    implementation(libs.exposed.jdbc)
    implementation(libs.exposed.java.time)
    implementation(libs.exposed.json)
    implementation(libs.hikaricp)
    implementation(libs.postgresql)
    implementation(libs.flyway.core)
    implementation(libs.flyway.pgsql)
    implementation(libs.json.schema.validator)
    implementation(libs.tatrman.ttr.lexicon)
    implementation(libs.tatrman.ttr.snapshot)
    implementation(libs.pgvector)

    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.grpc.kotlin.stub)
    implementation(libs.grpc.netty.shaded)
    implementation(libs.protobuf.java.util)

    testImplementation(project(":shared:libs:kotlin:doc-parser"))
    testImplementation(libs.bundles.kotest)
    testImplementation(libs.grpc.inprocess)
    testImplementation(libs.mockk)
    testImplementation(libs.wiremock)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.tatrman.ttr.lexicon.compile)
    testImplementation(libs.tatrman.ttr.metadata)

    "componentTestImplementation"(project(":shared:libs:kotlin:component-testkit"))
    "componentTestImplementation"(project(":shared:libs:kotlin:dx-protocol"))
    "componentTestImplementation"(project(":shared:proto-docwh"))
    "componentTestImplementation"(sourceSets["test"].output)
    "componentTestImplementation"(libs.postgresql)
    "componentTestImplementation"(libs.hikaricp)
    "componentTestImplementation"(libs.flyway.core)
    "componentTestImplementation"(libs.flyway.pgsql)
    "componentTestImplementation"(libs.exposed.jdbc)
    "componentTestImplementation"(libs.exposed.json)
    "componentTestImplementation"(libs.typesafe.config)
    "componentTestImplementation"(libs.ktor.server.test.host)
    "componentTestImplementation"(libs.ktor.server.core)
    "componentTestImplementation"(libs.micrometer.registry.prometheus)
    "componentTestImplementation"(libs.protobuf.java.util)
}
