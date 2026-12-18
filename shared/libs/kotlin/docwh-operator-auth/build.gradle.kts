// SPDX-License-Identifier: Apache-2.0
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ktlint)
    `java-library`
}

tasks.test {
    useJUnitPlatform()
}

dependencies {
    api(libs.kotlinx.serialization.json)
    testImplementation(libs.bundles.kotest)
}
