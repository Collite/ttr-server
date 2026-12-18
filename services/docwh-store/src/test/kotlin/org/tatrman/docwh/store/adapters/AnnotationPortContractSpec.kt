// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import io.kotest.core.spec.style.FunSpec
import org.tatrman.docwh.store.TestCorpus

/** The `AnnotationPort` contract on the in-memory adapter (the unit gate); componentTest runs it on PG. */
class AnnotationPortContractSpec :
    FunSpec({
        annotationPortContract("memory") {
            val c = TestCorpus()
            AnnotationArm(c.relational, c.annotations, c.tx)
        }
    })
