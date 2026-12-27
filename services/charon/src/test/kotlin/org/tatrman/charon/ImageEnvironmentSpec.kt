// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainAll

/**
 * The image must tell the C library to give memory back. Without either line nothing fails at once: the container is
 * killed under steady large moves. The underscore at the end belongs to the name; glibc passes over the name without it.
 */
class ImageEnvironmentSpec :
    StringSpec({
        "the image keeps the C library from holding memory that moves have given back" {
            System.getProperty("charon.image.environment").orEmpty().lines() shouldContainAll
                listOf("MALLOC_ARENA_MAX=2", "MALLOC_MMAP_THRESHOLD_=131072")
        }
    })
