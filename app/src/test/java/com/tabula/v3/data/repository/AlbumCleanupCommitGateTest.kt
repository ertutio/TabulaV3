package com.tabula.v3.data.repository

import android.net.Uri
import com.tabula.v3.data.model.Album
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.AppPreferences
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AlbumCleanupCommitGateTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = AppPreferences.getInstance(context)
    private val bin get() = RecycleBinManager.getInstance(context)
    private val album = Album(id = "gate", name = "Camera")
    private val id = album.id
    private val rows = (1L..2L).map { number ->
        ImageFile(number, Uri.parse("content://media/external_primary/images/media/$number"),
            "gate-$number.jpg", 1000L + number, 100L, 64, 64, "Camera",
            volumeName = "external_primary", relativePath = "DCIM/Camera/", dateAdded = 900L)
    }

    @Before fun prepare() {
        prefs.clearAllAlbumCleanupState()
        runBlocking { bin.clearRecycleBin() }
    }

    // Pause on the IO dispatcher as the engine merges the just-read bin and
    // the supplied snapshot. No sleeps, debug-only overrides or real media.
    private suspend fun interruptRead(
        change: suspend () -> Unit,
        read: suspend (List<ImageFile>) -> Any?
    ) = coroutineScope {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val snapshot = object : AbstractList<ImageFile>() {
            override val size = rows.size
            override fun get(index: Int): ImageFile {
                entered.countDown()
                check(resume.await(15, TimeUnit.SECONDS))
                return rows[index]
            }
        }
        val pending = async(Dispatchers.IO) { read(snapshot) }
        try {
            assertTrue("Batch never reached snapshot merge", entered.await(10, TimeUnit.SECONDS))
            change()
        } finally {
            resume.countDown()
        }
        assertNull(pending.await())
    }

    @Test fun expiredReadCannotConfirmRecycledRowsOrCompleteGroup() = runBlocking {
        val engine = AlbumCleanupEngine(context)
        val target = rows.take(1)
        engine.analyzeAlbum(album, target).collect()
        bin.addToRecycleBin(target.single())
        val allowed = AtomicBoolean(true)
        interruptRead({ allowed.set(false) }) { snapshot ->
            engine.getNextBatch(id, target, latestSnapshot = snapshot, canCommit = allowed::get)
        }
        assertTrue(prefs.getAlbumAcknowledgedCleanupMembers(id).isEmpty())
        assertTrue(prefs.getAlbumPermanentlyProcessedGroups(id).isEmpty())
        assertFalse(engine.isAlbumCompleted(id))
        assertFalse(id in prefs.getCompletedCleanupAlbumIds())
        assertEquals(AlbumCleanupEngine.State.READY, engine.getState())

        assertNull(engine.getNextBatch(id, target, canCommit = { true }))
        assertEquals(setOf(target.single().mediaIdentityKey()), prefs.getAlbumAcknowledgedCleanupMembers(id))
        assertTrue(engine.isAlbumCompleted(id))
        assertTrue(id in prefs.getCompletedCleanupAlbumIds())
    }

    @Test fun expiredCheckpointReadCannotBindVersionsOrClearPosition() = runBlocking {
        val engine = AlbumCleanupEngine(context)
        val group = similarGroupId(rows)
        prefs.saveCleanupDirectory(id, mapOf(group to rows.map { it.mediaIdentityKey() }), emptyMap())
        engine.saveCheckpoint(id, listOf(group), 1)
        val savedAt = prefs.getAlbumCleanupCheckpointSavedAt(id)
        bin.addToRecycleBin(rows.first())
        val allowed = AtomicBoolean(true)
        interruptRead({ allowed.set(false) }) { snapshot ->
            engine.getCheckpointBatch(id, rows, latestSnapshot = snapshot, canCommit = allowed::get)
        }
        assertTrue(prefs.cleanupMemberProofs(id).isEmpty())
        assertTrue(prefs.getAlbumAcknowledgedCleanupMembers(id).isEmpty())
        assertEquals(listOf(group) to 1, engine.getCheckpoint(id))
        assertEquals(savedAt, prefs.getAlbumCleanupCheckpointSavedAt(id))
        assertNull(engine.getCurrentAlbumId())

        assertNull(engine.getCheckpointBatch(id, rows))
        assertNull(engine.getCheckpoint(id))
        assertEquals(rows.drop(1), engine.getNextBatch(id, rows)?.images)
    }

    @Test fun expiredPrefetchCannotRemoveAnExistingHold() = runBlocking {
        val engine = AlbumCleanupEngine(context)
        val first = rows.take(1)
        engine.analyzeAlbum(album, first).collect()
        engine.markGroupsProcessed(id, listOf(similarGroupId(first)))
        assertNull(engine.getNextBatch(id, listOf(first.single().copy(size = 101L))))
        assertFalse(engine.isAlbumCompleted(id))
        val allowed = AtomicBoolean(true)
        interruptRead({ allowed.set(false) }) { snapshot ->
            engine.getNextBatch(id, first, listOf("visible"), snapshot, allowed::get)
        }
        assertFalse(engine.isAlbumCompleted(id))
        assertNull(engine.getNextBatch(id, first))
        assertTrue(engine.isAlbumCompleted(id))
    }

    @Test fun olderReadCannotRecreateDirectoryAfterReset() = runBlocking {
        val engine = AlbumCleanupEngine(context)
        val newer = rows.takeLast(1)
        interruptRead({ engine.analyzeAlbum(album, newer, reset = true).collect() }) { snapshot ->
            engine.getNextBatch(id, rows.take(1), latestSnapshot = snapshot)
        }
        assertEquals(setOf(similarGroupId(newer)), prefs.getAlbumGroupIds(id))
        assertEquals(setOf(newer.single().mediaIdentityKey()), prefs.cleanupMemberProofs(id).keys)
        assertEquals(newer, engine.getNextBatch(id, newer)?.images)
    }

    @Test fun expiredFirstReadCannotCreateDirectoryOrSwitchTarget() = runBlocking {
        val engine = AlbumCleanupEngine(context)
        val first = rows.take(1)
        val allowed = AtomicBoolean(true)
        interruptRead({ allowed.set(false) }) { snapshot ->
            engine.getNextBatch(id, first, latestSnapshot = snapshot, canCommit = allowed::get)
        }
        assertEquals(-1, engine.getTotalGroups(id))
        assertTrue(prefs.cleanupMemberProofs(id).isEmpty())
        assertNull(engine.getNextBatch("expired", first, canCommit = { false }))
        assertEquals(id, engine.getCurrentAlbumId())
        assertEquals(first, engine.getNextBatch(id, first)?.images)
    }

    @Test fun newerPositionDuringReadAlsoFencesMemberUpgrade() = runBlocking {
        val engine = AlbumCleanupEngine(context)
        val group = similarGroupId(rows)
        prefs.saveCleanupDirectory(id, mapOf(group to rows.map { it.mediaIdentityKey() }), emptyMap())
        engine.saveCheckpoint(id, listOf(group), 0)
        interruptRead({ engine.saveCheckpoint(id, listOf(group), 1) }) { snapshot ->
            engine.getCheckpointBatch(id, rows, latestSnapshot = snapshot)
        }
        assertTrue(prefs.cleanupMemberProofs(id).isEmpty())
        assertEquals(listOf(group) to 1, engine.getCheckpoint(id))
        assertEquals(1, engine.getCheckpointBatch(id, rows)?.second)
    }
}
