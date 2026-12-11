package com.tabula.v3.data.intent

import android.net.Uri
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.model.ImageFile
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class IntentScanTest {
    private fun photo(id: Long, volume: String = "primary") = ImageFile(
        id = id, uri = Uri.parse("content://media/$volume/images/media/$id"),
        displayName = "sample-$id", dateModified = 10, dateAdded = 5, width = 128, height = 128, size = 100,
        bucketDisplayName = "test", volumeName = volume
    )

    private val local = IntentVerdict(IntentCategory.UNCERTAIN, IntentRecommendation.UNCERTAIN,
        ExpiryState.UNKNOWN, "待确认")
    private fun checked(image: ImageFile) = IntentCandidate(image, local, image.dateAdded)
    private fun scan(images: List<ImageFile>, pending: List<ImageFile>) = IntentScan(
        images, 100L, TimeZone.getTimeZone("UTC"), emptySet(), false, null,
        pendingSelections = pending.associate { cleanupIdentityKey(it) to IntentSelectionSnapshot(it) }
    )

    @Test
    fun aSelectionWaitingForTheNextSegmentStaysPendingUntilTheSamePhotoIsRechecked() {
        val images = listOf(photo(1), photo(1, "usb"), photo(2), photo(3))
        val initial = scan(images, images.drop(1) + photo(4))
        val first = initial.resolveSelections(images.take(2).map(::checked), setOf("primary|1"))
        assertEquals(setOf("primary|1", "usb|1"), first.keys)
        assertEquals(setOf("primary|2", "primary|3"), first.pending.keys)
        assertEquals(1, first.removed)
        val late = initial.copy(pendingSelections = first.pending)
        val final = late.resolveSelections(
            images.take(2).map(::checked) + checked(images[2].copy(dateAdded = 11)) +
                checked(images[3].copy(size = 14)), first.keys
        )
        assertEquals(first.keys, final.keys)
        assertEquals(2, final.removed)
        assertTrue(final.pending.isEmpty())
    }

    @Test
    fun protectedReplyRemovesOnlyTheAffectedSelectionAndNeverPersistsANewVersion() {
        val a = photo(1)
        val b = photo(2)
        val c = photo(3)
        val visible = applyRecoveredIntentReviews(listOf(checked(a), checked(b)),
            mapOf("primary|1" to local.copy(assistantUsed = true, recommendation = IntentRecommendation.KEEP)))
        val state = scan(listOf(a, b, c.copy(dateModified = 11)), listOf(c)).copy(checked = visible)
        val result = state.resolveSelections(visible, setOf("primary|1", "primary|2"))
        assertEquals(1, result.removed)
        assertEquals(mapOf("primary|2" to b), state.selectionImages(result.keys))
        assertEquals(setOf("primary|2"), result.keys)
    }
}
