// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.grpc

import org.tatrman.query.client.TranslatorClient
import org.tatrman.query.client.TranslatorDetectClient

/** Translate as it answers today: every answer names its model. Without a name Query keeps no compiled plan. */
internal fun TranslatorClient.namingTheModel(identity: String = "m1"): TranslatorClient =
    TranslatorClient { parse(it).toBuilder().setModelIdentity(identity).build() }

internal fun TranslatorDetectClient.namingTheModel(identity: String = "m1"): TranslatorDetectClient =
    TranslatorDetectClient { detect(it).toBuilder().setModelIdentity(identity).build() }
