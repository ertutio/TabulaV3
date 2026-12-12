package com.tabula.v3.ui.cleanup

import android.net.Uri
import org.robolectric.RuntimeEnvironment
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.data.repository.RecycleBinPersistenceException
import com.tabula.v3.data.repository.RecycleBinStorage
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class StagedCleanupStateTest {
    private val prefs = AppPreferences(RuntimeEnvironment.getApplication())
    private val photos = listOf("external_primary", "sd").map { volume ->
        ImageFile(8L, Uri.parse("content://media/$volume/images/media/8"), "shot.jpg",
            1L, 512L, 100, 100, "Screenshots", volumeName = volume,
            relativePath = "Pictures/Screenshots/", dateAdded = 10_000L)
    }
    private val both = photos.mapTo(hashSetOf(), ::cleanupIdentityKey)
    private val a = photos.first()
    private val b = photos.last()

    private fun chosen(): StagedCleanupState {
        prefs.stagedCleanupSourceKeys = photos.mapTo(hashSetOf()) { "${it.volumeName}|${it.relativePath}" }
        prefs.hasStagedCleanupSourceChoice = true
        return StagedCleanupState(prefs).apply {
            open(photos, emptyList())
            selectedKeys = both
        }
    }

    @Test fun relayRefreshKeepsTheOtherVolumeAndDoesNotReselectOnRestore() {
        val state = chosen()
        state.refresh(photos, listOf(a))
        assertEquals(listOf(b), state.selection!!.allCandidateImages)
        assertEquals(setOf(cleanupIdentityKey(b)), state.selectedKeys)
        state.refresh(photos, emptyList())
        assertEquals(listOf(b), state.selectedImages())
        state.refresh(listOf(a), emptyList())
        assertTrue(state.selectedKeys.isEmpty())
    }

    @Test fun replacingAPhotoUnderTheSameIdRequiresASecondSelection() {
        val state = chosen()
        state.refresh(listOf(a.copy(dateModified = 2), b), emptyList())
        assertEquals(listOf(b), state.selectedImages())
        assertEquals(2, state.selection!!.allCandidateImages.size)
    }

    @Test fun sourceDraftAndPhotoKeysNeverOverwriteOneAnother() {
        val state = StagedCleanupState(prefs)
        state.open(photos, emptyList())
        assertEquals(2, state.sourceDraft!!.size)
        val draft = setOf(state.sourceDraft!!.first())
        state.sourceDraft = draft
        state.refresh(listOf(b), listOf(a))
        assertEquals(draft, state.sourceDraft)
        assertEquals(1, state.sources.size)
        assertTrue(state.selectedKeys.isEmpty())
        assertNull(state.selection)
        val edited = chosen()
        edited.editSources(photos)
        edited.sourceDraft = draft
        edited.refresh(listOf(b), listOf(a))
        assertEquals(draft, edited.sourceDraft)
        assertEquals(listOf(b), edited.selectedImages())
    }

    @Test fun releaseOneRetainedPhotoAfterRecreationDoesNotSelectOrForgetOtherVolumes() {
        chosen().retain(both)
        val recreated = StagedCleanupState(AppPreferences(RuntimeEnvironment.getApplication()))
        recreated.open(photos, emptyList())
        assertTrue(recreated.selection!!.isEmpty)
        recreated.release(b)
        recreated.refresh(photos, emptyList())
        assertEquals(listOf(b), recreated.selection!!.allCandidateImages)
        assertTrue(recreated.selectedKeys.isEmpty())
        assertEquals(setOf(cleanupIdentityKey(a)), prefs.stagedCleanupRetainedIdentityKeys)
        assertEquals(0L, prefs.totalDeletedCount)
    }

    private class Storage : RecycleBinStorage {
        var json: String? = null
        var reject = false
        override fun read() = json
        override fun write(content: String) {
            if (reject) throw IOException("storage full")
            json = content
        }
    }

    @Test fun countsUseReceiptsEvenWhenAnotherEntryPointWonTheRace() = runBlocking {
        val state = chosen()
        val bin = RecycleBinManager(Storage(), Storage())
        bin.addToRecycleBin(a)
        val result = state.moveToBin(state.selectedImages(), bin)
        assertEquals(listOf(cleanupIdentityKey(b)), result.added.map(::cleanupIdentityKey))
        assertEquals(2, result.records.size)
        assertTrue(state.moveToBin(photos, bin).added.isEmpty())
        assertEquals(1L, prefs.totalReviewedCount)
        assertEquals(1L, prefs.totalDeletedCount)
    }

    @Test fun writeFailurePreservesSelectionsAndCounters() = runBlocking {
        val state = chosen()
        val bin = RecycleBinManager(Storage().apply { reject = true }, Storage())
        val failure = runCatching { state.moveToBin(state.selectedImages(), bin) }.exceptionOrNull()
        assertTrue(failure is RecycleBinPersistenceException)
        assertEquals(both, state.selectedKeys)
        assertEquals(0L, prefs.totalDeletedCount)
        assertEquals(0L, prefs.totalReviewedCount)
    }
}
