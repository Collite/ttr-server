// SPDX-License-Identifier: Apache-2.0
plugins {
    base
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ktor)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.jib)
}

application {
    mainClass.set("org.tatrman.metadata.ApplicationKt")
}

// ✅D-MW-86 (MW S4.1): Zip64 for the fat jar — at grammar 0.22.7 automation's shadowJar is 64 636 / 65 535 entries of
// legitimate library weight. The structural reductions are ttr-core's (`ttr-concept-cli` split; the `ttr-yaml` validator
// stack, S1.5.9 Found 3). Precedent: tools/query-mcp.
tasks.withType<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>().configureEach {
    isZip64 = true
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
        image = "metadata:dev"
    }
    container {
        mainClass = "org.tatrman.metadata.ApplicationKt"
        ports = listOf("7260", "7261")
    }
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
    // CN-P4 S4.2 — the conceptual tier's shared fixture estate (`shared/testdata/cn-estate`, one copy for metadata,
    // lex-matcher and the resolver). Declared as an input too: a system property naming a directory is not one.
    val cnEstate = rootProject.file("shared/testdata/cn-estate")
    inputs.dir(cnEstate).withPropertyName("cnEstate")
    systemProperty("cnEstate", cnEstate.absolutePath)
    // CN-P5 S5.3 — the candidate store promotes into ttr-concept's clinic golden world (`shared/testdata/cn-worlds`).
    val cnWorlds = rootProject.file("shared/testdata/cn-worlds")
    inputs.dir(cnWorlds).withPropertyName("cnWorlds")
    systemProperty("cnWorlds", cnWorlds.absolutePath)
    // How a binding may write what it names: one table of cases for translate, validate and metadata.
    val bindingWays = rootProject.file("shared/testdata/bindings/ways.tsv")
    inputs.file(bindingWays).withPropertyName("bindingWays")
    systemProperty("bindingWays", bindingWays.absolutePath)
}

// MetadataModelLoadComponentSpec reconciles the `model-seed` and `model-tpcds` fixture trees through
// the live ttr-metadata reconciler (LocalFsStorage → a real directory), so hand it their parent
// directory on disk.
// Metadata bundles no model (ttr-server#180): the model comes from the configured git source.
tasks.named<Test>("componentTest") {
    systemProperty(
        "metadata.modelRoot",
        layout.projectDirectory
            .dir("src/test/resources")
            .asFile.absolutePath,
    )
}

dependencies {
    // TTR metadata library (third-party, Collite/ttr-core) — Metadata runs on this
    // after the M4.1 swap (MD2): typed model, sources, reconcile, resolve, graph,
    // search, registry, refresher mechanism, world resolution. It re-exports
    // ttr-parser/writer/semantics as `api`, so those three are NOT declared here
    // (MetadataExportRoutes still imports them — they arrive transitively).
    implementation(libs.tatrman.ttr.metadata)
    // MW S4.2 review-380: ttr-metadata's POM has ttr-profile at runtime only; the yaml source's cap and the
    // promotion guard read declarations (DeclarationReader, FileSelector) as the loader does. Same version as its POM.
    implementation(libs.tatrman.ttr.profile)
    implementation(libs.tomlj)
    // #272: YAML validity and JSON projection only; no report renderer dependency.
    implementation(libs.snakeyaml.engine)
    // ttr-metadata-git's POM exposes jgit only at runtime; direct SHA blob reads need it at compile time.
    // Keep this version equal to jgit in that POM (6.8.0.202311291450-r). Remove with ttr-core#314's readAt API.
    implementation(libs.jgit)
    // GitArchiveStorage behind the ModelStorage SPI (MD3).
    implementation(libs.tatrman.ttr.metadata.git)
    // `erp-sql-metadata` was a declared-but-unused dep in the predecessor platform's build (no `shared.erp.*`
    // imports in any source). Dropped from the kantheon fork.
    implementation(project(":shared:libs:kotlin:ktor-configurator"))
    implementation(project(":shared:libs:kotlin:otel-config"))
    implementation(project(":shared:libs:kotlin:logging-config"))
    // Section F query-parse worker parses stored queries in-process against the model (SQL → PlanNode).
    implementation(libs.tatrman.ttr.translator)
    // MV-T1 — member vocabularies render through the query path's own adapter + the RG-* registry.
    implementation(project(":shared:libs:kotlin:translate-snapshot"))
    implementation(project(":shared:libs:kotlin:diagnostics"))
    implementation(project(":shared:proto"))
    // CN-P5 S5.3 — the candidate store (cn contracts §6): ttr-concept's candidate reader, producer registry and
    // promotion patch (S5.2), and its definition renderer for a phase's pull request; the verified bearer
    // (mcp-identity's JWKS verifier); the store's Postgres (the BI receipts pattern: Hikari, Flyway on first use).
    implementation(libs.tatrman.ttr.concept)
    implementation(project(":shared:libs:kotlin:mcp-identity"))
    implementation(libs.hikaricp)
    implementation(libs.postgresql)
    implementation(libs.flyway.core)
    implementation(libs.flyway.pgsql)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.grpc.kotlin.stub)
    implementation(libs.grpc.netty.shaded)
    implementation(libs.grpc.services)

    // jgrapht (ModelGraph) rides ttr-metadata transitively.

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.opentelemetry)

    // commons-compress: used DIRECTLY by the kept MetadataExportRoutes (tar bundle);
    // it also rides ttr-metadata-git transitively (runtime), but the export routes
    // need it at compile time, so it stays a direct dep.
    implementation(libs.apache.commons.compress)
    implementation(libs.kotlinx.coroutines.core)
    // VL-P2 — the layout routes encode their bodies with kotlinx (LayoutRoutes.kt: encodeDefaults + explicitNulls)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.typesafe.config)
    // Prometheus `/metrics` endpoint.
    implementation(libs.micrometer.registry.prometheus)
    implementation(libs.slf4j.api)
    implementation(libs.logback.classic)
    implementation(libs.logstash.logback.encoder)
    api(libs.otel.logback.appender)

    testImplementation(libs.bundles.kotest)
    testImplementation(libs.tatrman.ttr.metadata.cli)
    // MW S4.2 — specs write a `.ttrm` fixture as canonical YAML through the library's own writer.
    testImplementation(libs.tatrman.ttr.yaml)
    testImplementation(libs.mockk)
    // In-process gRPC server (review-004 R3.2 — live GetPrompts round-trip).
    testImplementation(libs.grpc.inprocess)
    // Ktor testApplication host — drives MetadataReadRoutes over HTTP (the llm-gateway pattern).
    testImplementation(libs.ktor.server.test.host)

    // Component tier (WS-C1 T4) — loads the whole `model-tpcds/` and `model-seed/` fixture trees
    // (TPC-DS, and the Hartland returns slice, each with its area) through the live ttr-metadata
    // reconciler and asserts the TPC-DS curated queries + areas resolve. Needs the metadata library (FileBasedSource / reconciler / registry /
    // graph) and the protos on the componentTest compile classpath (both `implementation` in main,
    // so not visible to the suite transitively).
    "componentTestImplementation"(libs.tatrman.ttr.metadata)
    "componentTestImplementation"(project(":shared:proto"))
    // CN-P5 S5.3 — the candidate store on a real Postgres (Testcontainers; `src/componentTest`, so the unit gate stays
    // Docker-free).
    "componentTestImplementation"(libs.tatrman.ttr.concept)
    "componentTestImplementation"(libs.testcontainers.postgresql)
    "componentTestImplementation"(project(":shared:libs:kotlin:component-testkit"))
    "componentTestImplementation"(libs.postgresql)
    // The whole service with its database away at the start.
    "componentTestImplementation"(libs.ktor.server.test.host)
    "componentTestImplementation"(libs.ktor.server.core)
    "componentTestImplementation"(libs.typesafe.config)
    // One entity through the real translate and validate to PostgreSQL. Their classes only: their resources
    // (application.conf) would merge into metadata's. The path is apart, for the catalog takes a project that is written
    // out for a dependency of the service.
    "componentTestImplementation"(libs.tatrman.ttr.translator)
    "componentTestImplementation"(project(":shared:libs:kotlin:translate-snapshot"))
    for (service in listOf("translate", "validate")) {
        val path = ":services:$service"
        val classes =
            rootProject
                .project(path)
                .layout.buildDirectory
                .dir("classes/kotlin/main")
        "componentTestImplementation"(files(classes).builtBy("$path:compileKotlin"))
    }
}
