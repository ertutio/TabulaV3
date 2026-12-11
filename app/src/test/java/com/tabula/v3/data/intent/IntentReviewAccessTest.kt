package com.tabula.v3.data.intent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IntentReviewAccessTest {
    private val direct = IntentAssistService.DEEPSEEK
    private val go = IntentAssistService.OPENCODE_GO
    private val keys = mutableSetOf(direct, go)
    private val permitted = mutableSetOf<IntentAssistService>()
    private val access = IntentReviewAccess(direct, keys::contains, permitted::contains)

    @Test
    fun switchAndReturnInvalidatesOldReplyAndRestoresOnlyProviderSpecificSummary() {
        permitted += direct
        access.reset(restorePersistent = true)
        assertTrue(access.acknowledged)
        access.detail(true)
        val first = access.request(7)
        assertTrue(access.current(first, 7))
        assertFalse(access.select(direct))
        assertTrue(access.current(first, 7))
        assertTrue(access.select(go))
        assertFalse(access.detailed)
        assertFalse(access.acknowledged)
        assertFalse(access.request(7).allowed)
        assertTrue(access.select(direct))
        val fresh = access.request(7)
        assertTrue(fresh.allowed)
        assertFalse(fresh.detailed)
        assertFalse(access.current(first, 7))
        assertFalse(access.current(fresh, 8))
    }

    @Test
    fun retryCannotEnableTheNextRequestOrBypassAMissingKey() {
        val retry = access.request(4, retry = true)
        assertTrue(access.current(retry, 4))
        assertFalse(access.enabled)
        assertFalse(access.request(5).allowed)
        keys.clear()
        permitted += direct
        access.reset(restorePersistent = true)
        assertFalse(access.request(5, retry = true).allowed)
        assertFalse(access.enabled)
    }

    @Test
    fun closingDetailOrTogglingOffAndOnNeverRevalidatesAnOldReply() {
        access.acknowledge()
        access.toggle(true)
        val summary = access.request(3)
        access.toggle(false)
        access.toggle(true)
        assertFalse(access.current(summary, 3))
        access.detail(true)
        val detail = access.request(3)
        access.clearDetail()
        assertFalse(access.current(detail, 3))
        assertFalse(access.request(3).detailed)
        access.detail(false)
        assertFalse(access.request(3).allowed)
        access.reset()
        assertFalse(access.acknowledged)
    }
}
