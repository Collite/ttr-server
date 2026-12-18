// SPDX-License-Identifier: Apache-2.0
plugins {
    base
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ktlint)
    `java-library`
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
    systemProperty("file.encoding", "UTF-8")
}

// The parser library provides document trees and section extraction to its consumers.
// Pipeline uses it for splitting, and Store uses it in its parser-backed test fixtures.
// `DocNode.theHtml` exposes a jsoup `Node`, so jsoup is part of the public API.
dependencies {
    implementation(libs.kotlin.stdlib)
    api(libs.jsoup) // HTML → DocNode
    implementation(libs.flexmark) // Markdown → DocNode
    implementation(libs.pdfbox) // PDF text extraction

    testImplementation(libs.bundles.kotest)
    testImplementation(libs.pdfbox) // PdfHandlerSpec builds its PDFs
}
