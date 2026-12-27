package com.tabula.v3.data.repository

import android.net.Uri
import com.tabula.v3.data.model.Album
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.AppPreferences
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AlbumCleanupTargetIsolationTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val preferences get() = AppPreferences.getInstance(context)
    private val album = Album(id = "isolation-album", name = "Camera")
    private val month = Album(id = "isolation-month", name = "2026-12")

    @Test
    fun lateCheckpointAndCompletionWriteOnlyTheirOriginalTarget() = runBlocking {
        val engine = AlbumCleanupEngine(context)
        val albumRow = row(1)
        val monthRow = row(2)
        engine.analyzeAlbum(album, listOf(albumRow)).collect()
        val original = checkNotNull(engine.getNextBatch(album.id, listOf(albumRow)))
        engine.analyzeAlbum(month, listOf(monthRow)).collect()
        val current = checkNotNull(engine.getNextBatch(month.id, listOf(monthRow)))
        engine.saveCheckpoint(month.id, current.groupIds, 0)

        assertNull(engine.getNextBatch(album.id, listOf(albumRow), excludeGroupIds = original.groupIds))
        engine.saveCheckpoint(album.id, original.groupIds, 0)
        engine.markGroupsProcessed(album.id, original.groupIds)

        assertEquals(original.groupIds to 0, engine.getCheckpoint(album.id))
        assertEquals(current.groupIds to 0, engine.getCheckpoint(month.id))
        assertEquals(original.groupIds.toSet(), preferences.getAlbumPermanentlyProcessedGroups(album.id))
        assertTrue(preferences.getAlbumPermanentlyProcessedGroups(month.id).isEmpty())
        assertTrue(preferences.isAlbumCleanupCompleted(album.id))
        assertFalse(preferences.isAlbumCleanupCompleted(month.id))
        assertEquals(month.id, engine.getCurrentAlbumId())
        assertEquals(AlbumCleanupEngine.State.CLEANING, engine.getState())
    }

    @Test
    fun checkpointFallbackCannotUseAnotherTargetsCachedDirectory() = runBlocking {
        val engine = AlbumCleanupEngine(context)
        val monthRow = row(2)
        engine.analyzeAlbum(month, listOf(monthRow)).collect()
        val current = checkNotNull(engine.getNextBatch(month.id, listOf(monthRow)))
        engine.saveCheckpoint(album.id, current.groupIds, 0)

        assertNull(engine.getCheckpointBatch(album.id, emptyList(), latestSnapshot = listOf(monthRow)))
        assertEquals(month.id, engine.getCurrentAlbumId())
        assertEquals(current.images, engine.getNextBatch(month.id, listOf(monthRow))?.images)
    }

    @Test
    fun analysisLosingItsTargetCannotPublishLateResults() = runBlocking {
        val engine = AlbumCleanupEngine(context)
        val progress = mutableListOf<Float>()
        engine.analyzeAlbum(album, listOf(row(1))).collect { value ->
            progress += value
            if (value == 0.9f) engine.analyzeAlbum(month, emptyList()).collect()
        }

        assertFalse(1f in progress)
        assertEquals(-1, engine.getTotalGroups(album.id))
        assertEquals(0, engine.getTotalGroups(month.id))
        assertEquals(month.id, engine.getCurrentAlbumId())
        assertEquals(AlbumCleanupEngine.State.COMPLETED, engine.getState())
    }

    @Test
    fun lostAccessDuringResetKeepsOriginalDirectoryAndPosition() = runBlocking {
        val engine = AlbumCleanupEngine(context)
        val old = listOf(row(1), row(2))
        engine.analyzeAlbum(album, old).collect()
        val original = checkNotNull(engine.getNextBatch(album.id, old))
        engine.saveCheckpoint(album.id, original.groupIds, 1)
        val proofs = preferences.cleanupMemberProofs(album.id)
        val new = listOf(row(3))
        var current = true
        val stages = mutableListOf<Float>()
        engine.analyzeAlbum(album, new, reset = true, canCommit = { current }).collect {
            stages += it
            if (it == 0.9f) current = false
        }
        assertFalse(1f in stages)
        assertEquals(proofs, preferences.cleanupMemberProofs(album.id))
        assertEquals(original.groupIds to 1, engine.getCheckpoint(album.id))
        engine.analyzeAlbum(album, new, reset = true).collect()
        assertNull(engine.getCheckpoint(album.id))
        assertEquals(setOf(new.first().mediaIdentityKey()), preferences.cleanupMemberProofs(album.id).keys)
        assertEquals(new, engine.getNextBatch(album.id, new)?.images)
    }

    private fun row(id: Long) = ImageFile(
        id, Uri.parse("content://media/external_primary/images/media/$id"), "fixture-$id.jpg",
        id, 100L, 64, 64, "Camera", volumeName = "external_primary", relativePath = "DCIM/Camera/"
    )
}
