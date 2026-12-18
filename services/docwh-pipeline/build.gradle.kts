// SPDX-License-Identifier: Apache-2.0
import org.apache.tools.ant.taskdefs.condition.Os
import org.gradle.api.tasks.testing.Test

plugins {
    base
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ktor)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.jib)
}

application {
    mainClass.set("org.tatrman.docwh.pipeline.ApplicationKt")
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
        image = "docwh-pipeline:dev"
    }
    container {
        mainClass = "org.tatrman.docwh.pipeline.ApplicationKt"
        // HTTP probes (7280) and the gRPC PipelineService (7281)
        ports = listOf("7280", "7281")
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

kotlin {
    jvmToolchain(21)
}

// The operator CLI over the Pipeline REST mirror.
tasks.register<JavaExec>("docwhCli") {
    group = "application"
    description = "docwh-cli: the operator CLI over the REST mirror"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("org.tatrman.docwh.pipeline.cli.MainKt")
    standardInput = System.`in`
}

val workerFixtures = rootProject.file("workers/worker-docproc/tests/fixtures")

fun Test.docwhFixtures() {
    useJUnitPlatform()
    systemProperty("file.encoding", "UTF-8")
    val contracts = workerFixtures.resolve("contracts")
    val pack = workerFixtures.resolve("packs/hartland-mini")
    val registry = rootProject.file("shared/proto/fixtures/dx")
    systemProperty("dx.fixtures", contracts.absolutePath)
    systemProperty("dx.pack.dir", pack.absolutePath)
    systemProperty("dx.registry.fixtures", registry.absolutePath)
    inputs.dir(contracts).withPropertyName("docwhContracts").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(pack).withPropertyName("docwhPack").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(registry.resolve("types")).withPropertyName("docwhTypes").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .dir(
            registry.resolve("schemas"),
        ).withPropertyName("docwhSchemas")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

tasks.test {
    docwhFixtures()
}

dependencies {
    // Shared libs (in-repo; every shared dep is a project ref).
    implementation(project(":shared:proto-docwh"))
    // The operator REST's Keycloak bearer (JWKS-verified in production), as iris-bff and golem read it
    implementation(project(":shared:libs:kotlin:docwh-operator-auth"))
    // docwh-cli, the operator CLI packaged in the same jar (org.tatrman.docwh.pipeline.cli.MainKt)
    implementation(libs.clikt)
    implementation(project(":shared:libs:kotlin:ktor-configurator"))
    implementation(project(":shared:libs:kotlin:otel-config"))
    implementation(project(":shared:libs:kotlin:logging-config"))

    // Kotlin / coroutines / serialization
    implementation(libs.kotlin.stdlib)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    // Ktor server (HTTP probes) + client (the docwh-store LoadApi write client).
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.opentelemetry)
    implementation(libs.micrometer.registry.prometheus)
    implementation(libs.otel.logback.appender)
    implementation(libs.slf4j.api)
    implementation(libs.logback.classic)

    // gRPC — PipelineService (NettyServerBuilder direct; charon precedent).
    implementation(libs.grpc.stub)
    implementation(libs.grpc.protobuf)
    implementation(libs.grpc.kotlin.stub)
    implementation(libs.grpc.netty.shaded)
    implementation(libs.grpc.services)

    // S3 client — SeaweedAssetStore (data-seaweedfs:8333). Reuse the Seaweed infra
    // Charon uses, not the Charon service.
    implementation(libs.aws.sdk.s3)

    // HOCON
    implementation(libs.typesafe.config)

    // YAML pipeline definitions (per-source binding).
    implementation(libs.kaml)

    // The pack: manifests, the type registry, the processing graph. The engine registry and the shared
    // schemas come through dx-protocol; the queue-name rule through pgmq-client. Pack YAML is read with SnakeYAML set
    // to PyYAML's resolvers (docproc's reader) and validated with networknt against the shared JSON Schemas.
    implementation(project(":shared:libs:kotlin:dx-protocol"))
    implementation(project(":shared:libs:kotlin:pgmq-client"))
    implementation(libs.json.schema.validator)
    implementation(libs.jackson.databind)

    // Processing state (the `pipeline` DB, pgmq beside it) and the durable catalogue (`docwh_catalogue`):
    // docwh-store's Exposed/Flyway/Hikari set. `split` cuts sections with docwh-store's parsers (doc-parser); the
    // catalogue keeps the proto messages' JSON (protobuf-java-util).
    implementation(project(":shared:libs:kotlin:doc-parser"))
    implementation(libs.exposed.core)
    implementation(libs.exposed.jdbc)
    implementation(libs.exposed.java.time)
    implementation(libs.exposed.json)
    implementation(libs.hikaricp)
    implementation(libs.postgresql)
    implementation(libs.flyway.core)
    implementation(libs.flyway.pgsql)
    implementation(libs.protobuf.java.util)

    testImplementation(libs.bundles.kotest)
    testImplementation(libs.mockk)
    testImplementation(libs.grpc.inprocess)
    // The /ready probe over a refused pack, and the POST /load/types client.
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.mock)
    // Wiremock — the LLM gateway chat stub for the WikiCompiler spec.
    testImplementation(libs.wiremock)

    // PipelineFlowSpec: postgres:18-alpine for the pipeline DB and the catalogue, WireMock for
    // docwh-store, the unit specs' doubles (TestPack, the in-memory state).
    "componentTestImplementation"(project(":shared:libs:kotlin:component-testkit"))
    "componentTestImplementation"(project(":shared:libs:kotlin:dx-protocol"))
    "componentTestImplementation"(project(":shared:libs:kotlin:pgmq-client"))
    "componentTestImplementation"(project(":shared:proto-docwh"))
    "componentTestImplementation"(sourceSets["test"].output)
    "componentTestImplementation"(libs.testcontainers.postgresql)
    "componentTestImplementation"(libs.postgresql)
    "componentTestImplementation"(libs.hikaricp)
    "componentTestImplementation"(libs.flyway.core)
    "componentTestImplementation"(libs.flyway.pgsql)
    // PipelineFlowSpec (n) boots the processing loop through main's wiring, on its config
    "componentTestImplementation"(libs.typesafe.config)
    "componentTestImplementation"(libs.exposed.core)
    "componentTestImplementation"(libs.exposed.jdbc)
    "componentTestImplementation"(libs.wiremock)
    "componentTestImplementation"(libs.ktor.client.core)
    "componentTestImplementation"(libs.ktor.client.cio)
    "componentTestImplementation"(libs.micrometer.registry.prometheus)
    "componentTestImplementation"(libs.kotlinx.serialization.json)
    "componentTestImplementation"(libs.protobuf.java.util)
    "componentTestImplementation"(libs.mockk)
    "componentTestImplementation"(libs.aws.sdk.s3)
}

tasks.named<Test>("componentTest") {
    docwhFixtures()
    testLogging { showStandardStreams = true }
}
