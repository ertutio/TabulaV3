package com.tabula.v3.data.intent

import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.model.ImageFile

internal fun resumeLocalIntentChecks(
    checked: Collection<IntentCandidate>,
    currentImages: List<ImageFile>,
    nowMillis: Long
): List<IntentCandidate> {
    val accessible = currentImages.associateBy(::cleanupIdentityKey)
    return checked.mapNotNull { previous ->
        val fresh = accessible[cleanupIdentityKey(previous.image)] ?: return@mapNotNull null
        val verdict = previous.verdict
        val deadlinePassed = verdict.expiry == ExpiryState.STILL_VALID &&
            verdict.deadlineMillis?.let { it <= nowMillis } == true
        val recheckDue = verdict.recheckAtMillis?.let { it <= nowMillis } == true
        if (verdict.assistantUsed || deadlinePassed || recheckDue ||
            previous.image.dateAdded != fresh.dateAdded ||
            IntentCommitGuard.contentDigest(previous.image) != IntentCommitGuard.contentDigest(fresh)
        ) return@mapNotNull null
        previous.copy(image = fresh, verdict = verdict.withCurrentProtection())
    }
}
