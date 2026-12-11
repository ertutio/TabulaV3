package com.tabula.v3

import android.net.Uri
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.DeletionVerification
import com.tabula.v3.data.repository.matchVisibleRestoreRows
import com.tabula.v3.data.repository.mediaIdentityKey
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class RestoreDecisionTest {
    private val uri: Uri = Uri.parse("content://media/external/images/media/10")

    @Test
    fun unknownVerificationKeepsRecordInRecycleBin() {
        val verification = DeletionVerification(deleted = emptySet(), existing = emptySet(), unknown = setOf(uri))

        assertEquals(RestoreDecision.KEEP_UNKNOWN, decideRestoreAction(uri, verification))
    }

    @Test
    fun missingVerificationDropsDeadRecordWithoutTouchingGallery() {
        val verification = DeletionVerification(deleted = setOf(uri), existing = emptySet(), unknown = emptySet())

        assertEquals(RestoreDecision.DROP_MISSING, decideRestoreAction(uri, verification))
    }

    @Test
    fun presentVerificationProceedsWithRestore() {
        val verification = DeletionVerification(deleted = emptySet(), existing = setOf(uri), unknown = emptySet())

        assertEquals(RestoreDecision.PROCEED_RESTORE, decideRestoreAction(uri, verification))
    }

    @Test
    fun incompleteProbeDoesNotCountAsPresent() {
        assertEquals(RestoreDecision.KEEP_UNKNOWN,
            decideRestoreAction(uri, DeletionVerification(emptySet(), emptySet(), emptySet())))
    }

    private fun photo(volume: String?, id: Long = 10) = ImageFile(
        id, Uri.parse("content://media/${volume ?: "external"}/images/media/$id"),
        "fixture.jpg", 1, 123, 100, 120, "Screenshots", volumeName = volume
    )

    @Test
    fun visibleRowMustMatchTheCorrectVolumeAndUri() {
        val primary = photo("external_primary")
        val sd = photo("sd")
        val stale = primary.copy(uri = sd.uri)
        assertEquals(emptyMap<String, ImageFile>(), matchVisibleRestoreRows(listOf(primary), listOf(sd)))
        assertEquals(emptyMap<String, ImageFile>(), matchVisibleRestoreRows(listOf(stale), listOf(primary)))
        val result = matchVisibleRestoreRows(listOf(primary, sd, photo("sd", 11)), listOf(primary, sd))
        assertEquals(mapOf(primary.mediaIdentityKey() to primary, sd.mediaIdentityKey() to sd), result)
    }

    @Test
    fun legacyAlbumRowCanRecoverOnlyAnUnambiguousVisibleImage() {
        val legacy = photo(null)
        val sd = photo("sd")
        val primary = photo("external_primary")
        val both = listOf(primary, sd)
        assertEquals(emptyMap<String, ImageFile>(), matchVisibleRestoreRows(listOf(legacy), both))
        assertEquals(emptyMap<String, ImageFile>(), matchVisibleRestoreRows(listOf(legacy), emptyList()))
        assertEquals(primary, matchVisibleRestoreRows(listOf(legacy), listOf(primary))[legacy.mediaIdentityKey()])
        val known = legacy.copy(volumeName = "sd")
        assertEquals(sd, matchVisibleRestoreRows(listOf(known), both)[known.mediaIdentityKey()])
    }
}
