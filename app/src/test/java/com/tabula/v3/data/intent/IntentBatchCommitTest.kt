package com.tabula.v3.data.intent

import android.net.Uri
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.RecycleBinManager.BatchAddition
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class IntentBatchCommitTest {
    private val sources = setOf("external_primary|dcim/test")
    private val photos = (1L..5L).map { id ->
        ImageFile(id, Uri.parse("content://media/external_primary/images/media/$id"), "sample-$id",
            dateModified = 10, dateAdded = 20, width = 128, height = 128, size = 123,
            bucketDisplayName = "test", volumeName = "external_primary", relativePath = "DCIM/test/")
    }
    private val keys = photos.map(::cleanupIdentityKey)
    private val candidates = photos.map {
        IntentCandidate(it, IntentVerdict(IntentCategory.EXPIRED_COUPON,
            IntentRecommendation.UNCERTAIN, ExpiryState.EXPIRED, "已过期"), it.dateAdded)
    }
    private val all = checkNotNull(IntentBatchCommit.freeze(candidates, keys.toSet(), keys.toSet(), 0))

    @Test
    fun onlyWaitingSelectionsBlockAndUncheckingMustWinOverAnOldScreen() {
        val progress = IntentBatchProgress.ReviewingText(1, 2, setOf(keys[1]), 0)
        assertEquals(0, waitingSelections(candidates, setOf(keys[0]), progress, true))
        assertEquals(1, waitingSelections(candidates, keys.toSet(), progress, true))
        assertEquals(0, waitingSelections(candidates, keys.toSet(), IntentBatchProgress.Stopped, true))
        assertNull(IntentBatchCommit.freeze(candidates, keys.toSet(), keys.toSet(), 1))
        val commit = IntentBatchCommit.freeze(candidates, keys.take(2).toSet(), setOf(keys[0], keys[2]), 0)
        assertEquals(listOf(candidates[0]), commit?.selected)
        val protected = candidates[0].let { it.copy(verdict = it.verdict.copy(expiry = ExpiryState.STILL_VALID)) }
        assertNull(IntentBatchCommit.freeze(listOf(protected), keys.toSet(), keys.toSet(), 0))
    }

    @Test
    fun onlyTheExactAddedRowsBecomeTheUndoReceiptEvenIfTheScreenDisappearsAfterClaim() = runBlocking {
        val prior = photos[0].copy(deletedAt = 10)
        val changed = photos.toMutableList().apply { set(1, photos[1].copy(size = 456)) }
        val report = all.review(changed, listOf(prior), setOf(keys[2]), sources)
        assertEquals(photos.takeLast(2), report.eligible)
        assertEquals(3, report.skipped.size)
        val added = photos[3].copy(deletedAt = 50)
        var receipt: IntentBatchCommit.Receipt? = null
        launch {
            val host = this
            all.write(report, { true }, { items, claim ->
                assertEquals(report.eligible, items)
                assertTrue(claim())
                host.cancel()
                BatchAddition(listOf(added), listOf(prior, added))
            }) { receipt = it }
        }.join()
        val saved = checkNotNull(receipt)
        assertEquals(listOf(added), saved.confirmed)
        assertEquals(setOf(keys[3]), saved.confirmedKeys)
        assertEquals(1, saved.notConfirmed)
        assertTrue(saved.message.contains("跳过 3 张"))
        assertTrue(saved.message.contains("1 张未能移入回收站"))
    }

    @Test
    fun noEligibleRowsOrStaleClaimNeverPublishAnUndo() = runBlocking {
        val empty = all.review(emptyList(), emptyList(), emptySet(), sources)
        val report = all.review(photos, emptyList(), emptySet(), sources)
        assertFalse(all.write(empty, { true }, { _, _ -> error("empty") }) { error("empty") })
        assertFalse(all.write(report, { false }, { _, _ -> error("stale") }) { error("stale") })
        var current = true
        assertFalse(all.write(report, { current }, { _, claim ->
            current = false
            assertFalse(claim())
            BatchAddition(emptyList(), emptyList(), stale = true)
        }) { error("unclaimed") })
    }

    @Test
    fun storageFailureCannotCreateASuccessReceipt() = runBlocking {
        val report = all.review(photos, emptyList(), emptySet(), sources)
        val error = runCatching {
            all.write(report, { true }, { _, _ -> throw java.io.IOException("disk") }) { error("not stored") }
        }.exceptionOrNull()
        assertTrue(error is java.io.IOException)
    }
}
