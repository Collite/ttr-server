// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.bundle.PreviewAccess
import org.tatrman.automation.bundle.PreviewPerson
import org.tatrman.automation.bundle.previewPerson
import org.tatrman.automation.identity.Caller

/** The preview at a slot, for the one person it is of; null for everybody else, and when there is none. */
fun interface PreviewSlots {
    fun at(
        slot: String,
        person: Caller,
    ): PreviewAccess?
}

/** What makes a run a trial: it is decided by the preview at [slot], and the [user] whose preview it is alone has it. */
data class Trial(
    val slot: String,
    val user: Caller,
    val person: PreviewPerson,
    val access: PreviewAccess,
) {
    /** Asked again right before the run is made: the preview is still there, and still this person's. */
    fun confirm() =
        try {
            access.confirm()
        } catch (e: AutomationException) {
            if (e.code == ErrorCode.BUNDLE_UNKNOWN) slotUnknown()
            throw e
        }
}

/**
 * Whose trial this is; null when it is none. A trial writes nothing and is sent to nobody, so it must be dry and have no
 * callback; it is looked at before anything is asked about the preview.
 */
internal fun RunRequest.triedBy(user: Caller?): PreviewPerson? {
    if (!trial) return null
    if (!dryRun) invalid("dryRun", "a request on a preview must be a dry run")
    if (callback != null) invalid("callback", "a request on a preview has no callback; its result is fetched")
    if (user == null) {
        throw RequestRefused(RequestErrorCode.USER_REQUIRED, "a request on a preview names the user the preview is of")
    }
    return user.previewPerson() ?: slotUnknown()
}

/** One answer for a slot that is not there and for somebody else's: nothing tells that a preview is there. */
internal fun slotUnknown(): Nothing =
    throw RequestRefused(RequestErrorCode.SLOT_UNKNOWN, "the slot names no preview of this user")

/** The preview that [request] is tried on. */
internal fun PreviewSlots.of(
    request: RunRequest,
    user: Caller?,
): Trial? {
    val person = request.triedBy(user) ?: return null
    val slot = checkNotNull(request.slot)
    val access = at(slot, checkNotNull(user)) ?: slotUnknown()
    if (request.bundleId != null && request.bundleId != access.bundle.id) {
        throw RequestRefused(
            RequestErrorCode.PREVIEW_MOVED,
            "the slot serves another bundle than the request expects",
            buildJsonObject { put("bundleId", access.bundle.id) },
        )
    }
    return Trial(slot, user, person, access)
}

private fun invalid(
    field: String,
    message: String,
): Nothing = throw RequestRefused(RequestErrorCode.TRIAL_INVALID, message, buildJsonObject { put("field", field) })
