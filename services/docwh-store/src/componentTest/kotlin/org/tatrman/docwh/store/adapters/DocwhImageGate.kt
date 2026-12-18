// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import io.kotest.core.descriptors.Descriptor
import io.kotest.core.extensions.EnabledExtension
import io.kotest.core.test.Enabled

/**
 * Skips every test of a database spec when no image is selected, so the run reports them as skipped rather than as
 * passed or as construction failures. Apply with `@ApplyExtension(DocwhImageGate::class)`. With
 * [DocwhPg.requireImage] the gate stays open and a missing image fails the spec.
 */
class DocwhImageGate : EnabledExtension {
    override suspend fun isEnabled(descriptor: Descriptor): Enabled =
        if (DocwhPg.selectedImage != null || DocwhPg.requireImage) {
            Enabled.enabled
        } else {
            Enabled.disabled("no -Pdocwh.postgres.image: this spec needs PostgreSQL with pgvector and Apache AGE")
        }
}
