package com.tabula.v3.data.preferences

import android.content.Context
import android.net.Uri
import com.tabula.v3.data.intent.IntentAssistService
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.mediaIdentityKey
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class OrganizerBackupTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = AppPreferences(app)

    @Test
    fun roundTripMergesOnlySelectedLocalRecordsAndKeepsProtectionSettings() {
        val source = prefs
        val service = IntentAssistService.entries.first()
        source.setPersistentIntentAssistPermission(service, true)
        source.showDeleteConfirm = false
        source.themeMode = ThemeMode.DARK
        source.tagSelectionMode = TagSelectionMode.LIST_POPUP
        source.smartSortConsecutiveDecay = 0.5f
        source.totalReviewedCount = 25
        source.totalDeletedCount = 18
        source.pinnedAlbumNames = setOf("private-album")
        source.stagedCleanupRetainedIdentityKeys = setOf("old-volume|12")
        source.stagedCleanupSourceKeys = setOf("old-volume|private-path")
        val store = source.backupStore()
        val initial = store.snapshot()
        val bytes = initial.copy(pins = setOf(initial.albumHash("private-album"))).encode()
        for (forbidden in listOf("intent_assist", "private-", "old-volume", "delete", "consent")) {
            assertFalse(bytes.decodeToString().contains(forbidden))
        }

        val target = prefs
        target.themeMode = ThemeMode.LIGHT
        target.tagSelectionMode = TagSelectionMode.FIXED_TAP
        target.smartSortConsecutiveDecay = 1f
        target.totalReviewedCount = 30
        target.totalDeletedCount = 10
        target.showDeleteConfirm = true
        target.setPersistentIntentAssistPermission(service, false)
        target.pinnedAlbumNames = setOf("local")
        target.stagedCleanupRetainedIdentityKeys = setOf("local|4")
        val file = store.read(bytes.inputStream())
        assertEquals(ThemeMode.LIGHT, prefs.themeMode)
        store.restore(file, emptySet(), emptySet())
        assertEquals(setOf("local"), prefs.pinnedAlbumNames)
        assertEquals(setOf("local|4"), prefs.stagedCleanupRetainedIdentityKeys)
        assertEquals(30L, prefs.totalReviewedCount)
        target.totalReviewedCount = 4
        repeat(2) { store.restore(file, setOf("private-album"), setOf("new-volume|84")) }

        val reloaded = prefs
        assertEquals(ThemeMode.DARK, reloaded.themeMode)
        assertEquals(TagSelectionMode.LIST_POPUP, reloaded.tagSelectionMode)
        assertEquals(0.5f, reloaded.smartSortConsecutiveDecay, 0f)
        assertEquals(25L, reloaded.totalReviewedCount)
        assertEquals(10L, reloaded.totalDeletedCount)
        assertEquals(setOf("local", "private-album"), reloaded.pinnedAlbumNames)
        assertEquals(setOf("local|4", "new-volume|84"), reloaded.stagedCleanupRetainedIdentityKeys)
        assertTrue(reloaded.showDeleteConfirm)
        assertFalse(reloaded.hasPersistentIntentAssistPermission(service))
    }

    @Test
    fun damagedUnsupportedOrUnsafeFilesCannotReachRestore() {
        val store = prefs.backupStore()
        val file = store.snapshot()
        val json = file.encode().decodeToString()
        val invalid = listOf(
            json.dropLast(1),
            json.replace("tabula-organizer/1", "tabula-organizer/2"),
            json.replace("SYSTEM", "DARK"),
            json + "{}",
            "[".repeat(100_000),
            " ".repeat(1_048_577),
            file.copy(settings = file.settings + ("delete_confirm" to "false")).encode().decodeToString(),
            file.copy(settings = file.settings + ("batch_size" to "500")).encode().decodeToString(),
            file.copy(settings = file.settings + ("theme_mode" to "UNKNOWN")).encode().decodeToString(),
            file.copy(kept = setOf("external_primary|12")).encode().decodeToString()
        )
        invalid.forEach { assertThrows(Exception::class.java) { store.read(it.byteInputStream()) } }
        assertEquals(file.settings, store.snapshot().settings)
    }

    @Test
    fun failedCommitRollsBackEvenWhenEditorAlreadyChangedMemory() {
        val store = prefs.backupStore()
        val file = store.snapshot()
        prefs.themeMode = ThemeMode.DARK
        prefs.totalReviewedCount = 42
        val raw = app.getSharedPreferences("tabula_prefs", Context.MODE_PRIVATE)
        val before = raw.all
        var attempted = false
        assertThrows(IllegalStateException::class.java) {
            store.restore(file, setOf("added"), setOf("local|42")) { editor ->
                editor.commit()
                attempted = true
                false
            }
        }
        assertTrue(attempted)
        assertEquals(before, raw.all)
    }

    @Test
    fun contentFollowsNewVolumeButNeverAnOldIdDuplicateOrShortRead() = runBlocking {
        val photo = ImageFile(5, Uri.EMPTY, "example", 0, 3, 1, 1, "Camera", volumeName = "old")
        val moved = photo.copy(id = 10, volumeName = "new")
        val duplicate = moved.copy(id = 11)
        suspend fun fingerprint(row: ImageFile, bytes: String) =
            photoFingerprint(row, "salt") { bytes.byteInputStream() }
        val wanted = requireNotNull(fingerprint(photo, "abc"))
        assertNull(fingerprint(photo, "ab"))
        assertNull(fingerprint(photo.copy(volumeName = null), "abc"))
        assertNotEquals(wanted, fingerprint(photo, "def"))
        val unique = uniquePhotoMatches(setOf(wanted), listOf(photo, moved)) {
            fingerprint(it, if (it == photo) "def" else "abc")
        }
        assertEquals("new|10", unique.getValue(wanted).mediaIdentityKey())
        assertTrue(uniquePhotoMatches(setOf(wanted), listOf(moved, duplicate)) {
            fingerprint(it, "abc")
        }.isEmpty())
        assertTrue(uniquePhotoMatches(setOf(wanted), listOf(moved, duplicate)) {
            if (it == duplicate) null else fingerprint(it, "abc")
        }.isEmpty())
    }
}
