package com.tabula.v3.data.repository

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.tabula.v3.data.model.Album
import com.tabula.v3.permission.MediaPermissionPolicy
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AlbumDisplayNameTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val metadata get() = File(app.filesDir, "albums_metadata.json")
    private val cameraPath = "DCIM/Camera/"
    private lateinit var media: EvidenceTestProvider

    @Before
    fun setUp() {
        metadata.delete()
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        val sourceUri = Uri.parse("content://media/external_primary/images/media/10")
        val sourceFile = File(app.cacheDir, "album-display-camera.jpg").apply {
            writeBytes(byteArrayOf(10, 31, 57))
        }
        media = EvidenceTestProvider(
            app, sourceFile, sourceUri, sourceUri.buildUpon().appendQueryParameter("alias", "source").build(),
            Uri.parse("content://media/external_primary/files/10")
        )
        ShadowContentResolver.registerProviderInternal("media", media)
        media.rows.clear()
        addPhoto(10L, "Camera", cameraPath, sourceFile)
    }

    // Uses only the original public API. Before the fix it accepts the new name as a second record.
    @Test
    fun updateAlbumRejectsNameChangeWithoutWritingMetadata() = runBlocking {
        val manager = openManager()
        val camera = manager.album("Camera")
        val rejection = runCatching { manager.updateAlbum(camera.copy(name = "Trip")) }.exceptionOrNull()

        val ids = openManager().albums.value.map { it.id }
        assertTrue("Expected IllegalArgumentException, got $rejection, reopened IDs: $ids",
            rejection is IllegalArgumentException)
        assertEquals(listOf("Camera"), ids)
        assertFalse(metadata.exists())
        assertNoMediaMutation()
    }

    // The remaining tests exercise the new app-only label interface.
    @Test
    fun displayNamePersistsForTheSameLocationAndResetPreservesLegacyMetadata() = runBlocking {
        metadata.writeText(
            """[{"name":"Camera","order":4,"createdAt":123,"isHidden":true,
                "isExcludedFromRecommend":true,"coverImageId":11,"coverVolumeName":"external_primary"}]"""
        )
        addPhoto(11L, "Camera", cameraPath)
        val manager = openManager()
        val before = manager.album("Camera")
        assertEquals("Camera", before.displayName)
        assertEquals(4, before.order)
        assertEquals(11L, before.coverImageId)
        assertEquals("external_primary", before.coverVolumeName)
        assertTrue(before.isHidden)
        assertTrue(manager.isAlbumExcludedFromRecommend("Camera"))
        val originalPhotos = snapshotRows()

        assertTrue(manager.setDisplayName(before, "Rainy Walk"))
        assertEquals("Rainy Walk", manager.album("Camera").displayName)
        val restarted = openManager()
        val renamed = restarted.album("Camera")
        assertEquals("Rainy Walk", renamed.displayName)
        assertEquals(before.id, renamed.id)
        assertEquals(before.name, renamed.name)
        assertEquals(before.copyTarget, renamed.copyTarget)
        assertEquals(before.order, renamed.order)
        assertEquals(before.createdAt, renamed.createdAt)
        assertEquals(before.coverImageId, renamed.coverImageId)
        assertEquals(before.coverVolumeName, renamed.coverVolumeName)
        assertEquals(before.isHidden, renamed.isHidden)
        assertTrue(restarted.isAlbumExcludedFromRecommend("Camera"))

        assertTrue(restarted.setDisplayName(renamed, before.name))
        assertEquals(before, openManager().album("Camera"))
        assertRowsUnchanged(originalPhotos)
    }

    @Test
    fun aSecondSameNameLocationHidesTheAliasAndRejectsWrites() = runBlocking {
        val manager = openManager()
        val original = manager.album("Camera")
        assertTrue(manager.setDisplayName(original, "Rainy Walk"))
        addPhoto(12L, "Camera", "Pictures/Other/Camera/")
        val current = openManager()
        val ambiguous = current.album("Camera")
        assertTrue(ambiguous.copyTarget?.ambiguous == true)
        assertEquals("Camera", ambiguous.displayName)
        val photos = snapshotRows()

        assertFalse(current.setDisplayName(ambiguous, "Wrong Location"))
        assertFalse(current.setDisplayName(original, "Stale Location"))
        assertEquals("Camera", openManager().album("Camera").displayName)
        assertRowsUnchanged(photos)
    }

    @Test
    fun movedSameNameBucketDoesNotInheritAliasOrAcceptAnOldSelection() = runBlocking {
        val manager = openManager()
        val original = manager.album("Camera")
        assertTrue(manager.setDisplayName(original, "Rainy Walk"))
        media.rows.getValue(10L).relativePath = "Pictures/Moved/Camera/"
        val current = openManager()
        val moved = current.album("Camera")
        assertEquals("Pictures/Moved/Camera", moved.systemAlbumPath?.trimEnd('/'))
        assertEquals("Camera", moved.displayName)
        val photos = snapshotRows()

        assertFalse(current.setDisplayName(original, "Stale Location"))
        assertEquals("Camera", openManager().album("Camera").displayName)
        assertRowsUnchanged(photos)
    }

    @Test
    fun rejectsCaseInsensitiveCollisionsWithBucketNamesAndExistingLabels() = runBlocking {
        addPhoto(12L, "Archive", "Pictures/Archive/")
        val manager = openManager()
        val archive = manager.album("Archive")
        val camera = manager.album("Camera")
        val photos = snapshotRows()

        assertFalse(manager.setDisplayName(camera, "aRcHiVe"))
        assertEquals("Camera", openManager().album("Camera").displayName)
        assertTrue(manager.setDisplayName(archive, "Field Notes"))
        assertFalse(manager.setDisplayName(camera, "field NOTES"))
        val restarted = openManager()
        assertEquals("Field Notes", restarted.album("Archive").displayName)
        assertEquals("Camera", restarted.album("Camera").displayName)
        assertRowsUnchanged(photos)
    }

    @Test
    fun disappearanceOfRenamedBucketDoesNotCreateAnEmptyAlbum() = runBlocking {
        val manager = openManager()
        val original = manager.album("Camera")
        assertTrue(manager.setDisplayName(original, "Rainy Walk"))
        media.rows.remove(10L)

        val restarted = openManager()
        assertTrue(restarted.albums.value.isEmpty())
        assertFalse(restarted.setDisplayName(original, "No Longer Here"))
        assertTrue(openManager().albums.value.isEmpty())
        assertNoMediaMutation()
    }

    @Test
    fun oldSelectionCannotWriteAfterImagePermissionIsRevoked() = runBlocking {
        val manager = openManager()
        val original = manager.album("Camera")
        val photos = snapshotRows()
        shadowOf(app).denyPermissions(
            Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )

        assertFalse(manager.setDisplayName(original, "Denied"))
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        assertEquals("Camera", openManager().album("Camera").displayName)
        assertRowsUnchanged(photos)
    }

    @Test
    fun newestActiveLabelWinsAfterThePreviousLocationReappears() = runBlocking {
        val label = "Rainy Walk"
        addPhoto(12L, "Archive", "Pictures/Archive/")
        val photos = snapshotRows()
        val initial = openManager()
        val camera = initial.album("Camera")
        val archive = initial.album("Archive")
        assertTrue(initial.setDisplayName(camera, label))
        assertFalse(initial.setDisplayName(archive, label))

        val missingCamera = media.rows.remove(10L) ?: error("Missing Camera fixture")
        val withoutCamera = openManager()
        assertEquals(listOf("Archive"), withoutCamera.albums.value.map { it.id })
        assertTrue(withoutCamera.setDisplayName(withoutCamera.album("Archive"), label))
        assertEquals(label, openManager().album("Archive").displayName)

        media.rows[10L] = missingCamera
        val restored = openManager()
        assertEquals(camera.copyTarget, restored.album("Camera").copyTarget)
        assertEquals(archive.copyTarget, restored.album("Archive").copyTarget)
        assertEquals(camera.name, restored.album("Camera").displayName)
        assertEquals(label, restored.album("Archive").displayName)

        addPhoto(13L, label, "Pictures/Rainy Walk/")
        val withPhysicalName = openManager()
        assertEquals(label, withPhysicalName.album(label).displayName)
        assertEquals(camera.name, withPhysicalName.album("Camera").displayName)
        assertEquals(archive.name, withPhysicalName.album("Archive").displayName)
        assertFalse(withPhysicalName.setDisplayName(withPhysicalName.album("Archive"), "RAINY WALK"))
        media.rows.remove(13L)

        val beforeReset = openManager()
        assertEquals(label, beforeReset.album("Archive").displayName)
        assertTrue(beforeReset.setDisplayName(beforeReset.album("Archive"), archive.name))
        val restarted = openManager()
        assertEquals(label, restarted.album("Camera").displayName)
        assertEquals(archive.name, restarted.album("Archive").displayName)
        assertEquals(camera.copyTarget, restarted.album("Camera").copyTarget)
        assertEquals(archive.copyTarget, restarted.album("Archive").copyTarget)
        assertRowsUnchanged(photos)
    }

    @Test
    fun partialPermissionRevisionChangeAbortsStagedLabelWithoutChangingMetadata() = runBlocking {
        shadowOf(app).denyPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        val manager = openManager()
        assertEquals(MediaPermissionPolicy.MediaAccessLevel.PARTIAL, currentMediaAccess())
        assertTrue(manager.setDisplayName(manager.album("Camera"), "Rainy Walk", canCommit = { true }))
        val before = metadata.readBytes()
        val filesBefore = app.filesDir.list().orEmpty().toSet()
        val photos = snapshotRows()
        val selected = manager.album("Camera")
        val selectedRevision = 1L
        var currentRevision = selectedRevision
        var sawStagedFile = false

        assertFalse(manager.setDisplayName(selected, "Stale Rename", canCommit = {
            val newFiles = app.filesDir.list().orEmpty().toSet() - filesBefore
            if (newFiles.any { it.startsWith("album-label-") && it.endsWith(".tmp") }) {
                sawStagedFile = true
                currentRevision = selectedRevision + 1
            }
            assertEquals(MediaPermissionPolicy.MediaAccessLevel.PARTIAL, currentMediaAccess())
            currentRevision == selectedRevision
        }))

        assertTrue("The permission revision must change after staging and before commit", sawStagedFile)
        assertArrayEquals(before, metadata.readBytes())
        assertEquals(filesBefore, app.filesDir.list().orEmpty().toSet())
        assertEquals("Rainy Walk", manager.album("Camera").displayName)
        val restarted = openManager()
        assertEquals("Rainy Walk", restarted.album("Camera").displayName)
        assertTrue(restarted.setDisplayName(restarted.album("Camera"), "Current Rename", canCommit = { true }))
        assertEquals("Current Rename", openManager().album("Camera").displayName)
        assertEquals(filesBefore, app.filesDir.list().orEmpty().toSet())
        assertRowsUnchanged(photos)
    }

    private fun currentMediaAccess() = MediaPermissionPolicy.mediaAccessLevel(Build.VERSION.SDK_INT) {
        app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    private suspend fun openManager(): AlbumManager = AlbumManager(app).also { it.initialize() }

    private fun AlbumManager.album(id: String): Album = albums.value.single { it.id == id }

    private fun addPhoto(id: Long, bucket: String, path: String, file: File? = null) {
        val photo = file ?: File(app.cacheDir, "album-display-$id.jpg").apply { writeBytes(byteArrayOf(id.toByte())) }
        media.rows[id] = EvidenceMediaRow(
            id = id, file = photo, displayName = photo.name, bucketName = bucket,
            relativePath = path, dateModified = 1_700_000_000L + id
        )
    }

    private fun snapshotRows() = media.rows.mapValues { (_, row) -> row.copy() to row.file.readBytes() }

    private fun assertRowsUnchanged(before: Map<Long, Pair<EvidenceMediaRow, ByteArray>>) {
        assertEquals(before.keys, media.rows.keys)
        before.forEach { (id, snapshot) ->
            val actual = media.rows.getValue(id)
            assertEquals(snapshot.first, actual)
            assertArrayEquals(snapshot.second, actual.file.readBytes())
        }
        assertNoMediaMutation()
    }

    private fun assertNoMediaMutation() {
        assertEquals(0, media.insertCalls)
        assertTrue(media.updateUris.isEmpty())
        assertTrue(media.deleteUris.isEmpty())
        assertTrue(media.openWriteUris.isEmpty())
    }
}
