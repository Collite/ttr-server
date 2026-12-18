// SPDX-License-Identifier: Apache-2.0
plugins {
    base
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktlint)
    `java-library`
}

val fixtures = rootProject.layout.projectDirectory.dir("shared/proto/fixtures/dx")

tasks.test {
    useJUnitPlatform()
    inputs.dir(fixtures).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("dx.fixtures", fixtures.asFile.absolutePath)
}

tasks.processResources {
    from(fixtures.dir("types")) { into("dx/types") }
    from(fixtures.dir("schemas")) { into("dx/schemas") }
}

dependencies {
    api(libs.kotlinx.serialization.json)
    implementation(libs.kotlin.stdlib)
    implementation(libs.kaml)
    implementation(libs.snakeyaml.classic)

    testImplementation(libs.bundles.kotest)
}
