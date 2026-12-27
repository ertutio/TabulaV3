package com.tabula.v3.data.repository

import android.net.Uri
import android.Manifest
import com.tabula.v3.data.cache.ImageHashCache
import com.tabula.v3.data.cache.toHashKey
import com.tabula.v3.data.model.Album
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.AppPreferences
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AlbumCleanupMemberGuardTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = AppPreferences.getInstance(context)
    private val album = Album(id = "guard", name = "Camera")
    private val id = album.id
    private val primary = "external_primary"
    private val other = "1234-5678"

    @Before
    fun prepare() {
        prefs.clearAllAlbumCleanupState()
        runBlocking { RecycleBinManager.getInstance(context).clearRecycleBin() }
    }

    private fun row(number: Long, volume: String = primary) = ImageFile(
        number, Uri.parse("content://media/$volume/images/media/$number"), "guard-$number.jpg",
        1_000L + number, 100L, 64, 64, "Camera",
        volumeName = volume, relativePath = "DCIM/Camera/", dateAdded = 900L
    )

    private fun seed(group: String, keys: List<String>, index: Int = 0) {
        prefs.saveAlbumAnalysisResult(id, 1, listOf(group))
        prefs.saveGroupsImageIds(id, mapOf(group to keys))
        prefs.saveAlbumCleanupCheckpoint(id, listOf(group), index)
    }

    @Test
    fun analysisBindsMemberBeforeFirstDeliveryAndResetAcceptsANewVersion() = runBlocking {
        val original = row(10)
        val engine = AlbumCleanupEngine(context)
        engine.analyzeAlbum(album, listOf(original)).collect()
        val group = similarGroupId(listOf(original))
        engine.saveCheckpoint(id, listOf(group), 0)
        val replacement = original.copy(dateAdded = 1_001L)
        val fresh = AlbumCleanupEngine(context)
        for (different in listOf(
            replacement, original.copy(size = 101L), original.copy(displayName = "another.jpg"),
            original.copy(relativePath = "DCIM/Other/"), original.copy(uri = row(10, other).uri)
        )) {
            assertFalse(original.sameCleanupMemberAs(different))
            assertNull(fresh.getCheckpointBatch(id, listOf(different)))
            assertNull(fresh.getNextBatch(id, listOf(different)))
            assertEquals(listOf(group) to 0, fresh.getCheckpoint(id))
            assertFalse(fresh.isAlbumCompleted(id))
        }
        assertEquals(listOf(original), fresh.getCheckpointBatch(id, listOf(original))?.first?.images)
        fresh.resetAlbumState(id)
        assertNull(fresh.getCheckpoint(id))
        fresh.analyzeAlbum(album, listOf(replacement)).collect()
        assertEquals(listOf(replacement), fresh.getNextBatch(id, listOf(replacement))?.images)
    }

    @Test
    fun firstUpgradeBindsOrderAcrossPartialAccessAndTimestampOnlyEdits() = runBlocking {
        val original = listOf(row(1), row(2))
        val group = similarGroupId(original)
        seed(group, original.map { it.mediaIdentityKey() }, 1)
        val initial = AlbumCleanupEngine(context)
        assertEquals(1, initial.getCheckpointBatch(id, original)?.second)
        val engine = AlbumCleanupEngine(context)
        val subset = original.take(1)
        val edited = original.last().copy(dateModified = 9_000_000_000L)
        assertNull(engine.getCheckpointBatch(id, subset))
        assertNull(engine.getCheckpointBatch(id, subset, subset + edited.copy(size = 9999L)))
        assertEquals(listOf(group) to 1, engine.getCheckpoint(id))
        val restored = checkNotNull(engine.getCheckpointBatch(id, subset, subset + edited))
        assertEquals(1, restored.second)
        assertEquals(subset + edited, restored.first.images)
        assertTrue(original.last().sameCleanupMemberAs(edited))
    }

    @Test
    fun modernGroupWithRawMemberCannotUpgradeToOnlyVisibleOtherVolume() = runBlocking {
        val original = row(10, other)
        val group = similarGroupId(listOf(original))
        seed(group, listOf("10"))
        val engine = AlbumCleanupEngine(context)
        for (snapshot in listOf(listOf(row(10)), listOf(row(10), original))) {
            assertNull(engine.getCheckpointBatch(id, snapshot))
            assertNull(engine.getNextBatch(id, snapshot))
            assertEquals(listOf("10"), prefs.getGroupImageIds(id, group))
            assertEquals(listOf(group) to 0, engine.getCheckpoint(id))
        }
        assertEquals(listOf(original), engine.getCheckpointBatch(id, listOf(original))?.first?.images)
        assertEquals(listOf(original.mediaIdentityKey()), prefs.getGroupImageIds(id, group))
    }

    @Test
    fun rawLegacyAliasDoesNotHandOffToSecondaryOrWrongTimestamp() = runBlocking {
        val alias = "1010_10"
        seed(alias, listOf("10"))
        val engine = AlbumCleanupEngine(context)
        val secondary = row(10, other)
        assertNull(engine.getCheckpointBatch(id, listOf(secondary)))
        assertNull(engine.getNextBatch(id, listOf(secondary)))
        assertNull(engine.getCheckpointBatch(id, listOf(row(10).copy(dateModified = 9_000L))))
        assertEquals(listOf(alias) to 0, engine.getCheckpoint(id))
        prefs.markAlbumGroupPermanentlyProcessed(id, alias)
        assertNull(engine.getNextBatch(id, listOf(secondary)))
        assertEquals(setOf(alias), prefs.getAlbumPermanentlyProcessedGroups(id))
        assertEquals(setOf(alias), prefs.getAlbumGroupIds(id))
        assertEquals(listOf("10"), prefs.getGroupImageIds(id, alias))
    }

    @Test
    fun losingOneVolumeCannotResolveAPreviouslyAmbiguousLegacyMarker() = runBlocking {
        val alias = "1010_10"
        seed(alias, listOf("10"))
        prefs.markAlbumGroupPermanentlyProcessed(id, alias)
        val both = listOf(row(10), row(10, other))
        AlbumCleanupEngine(context).getNextBatch(id, emptyList(), latestSnapshot = both)
        val engine = AlbumCleanupEngine(context)
        assertNull(engine.getCheckpointBatch(id, both.take(1)))
        assertNull(engine.getNextBatch(id, both.take(1)))
        assertEquals(setOf(alias), prefs.getAlbumPermanentlyProcessedGroups(id))
        assertEquals(listOf("10"), prefs.getGroupImageIds(id, alias))
        assertEquals(listOf(alias) to 0, engine.getCheckpoint(id))
    }

    @Test
    fun incompleteDirectoryCannotRedetectAndReuseAnIndexOrCompletion() = runBlocking {
        val rows = listOf(row(10), row(11))
        val group = similarGroupId(rows)
        val missing = similarGroupId(listOf(row(12)))
        val proofs = rows.associate { it.mediaIdentityKey() to checkNotNull(it.cleanupMemberProof()) }
        prefs.saveAlbumAnalysisResult(id, 2, listOf(group, missing), proofs)
        prefs.saveGroupsImageIds(id, mapOf(group to rows.map { it.mediaIdentityKey() }))
        prefs.saveAlbumCleanupCheckpoint(id, listOf(group), 1)
        val changed = listOf(rows.first().copy(size = 105L), rows.last())
        cacheHashes(changed)
        val engine = AlbumCleanupEngine(context)
        assertNull(engine.getCheckpointBatch(id, changed))
        assertNull(engine.getNextBatch(id, changed))
        assertEquals(listOf(group) to 1, engine.getCheckpoint(id))
        prefs.markAlbumGroupPermanentlyProcessed(id, group)
        assertNull(engine.getNextBatch(id, changed))
        assertEquals(setOf(group), prefs.getAlbumPermanentlyProcessedGroups(id))
        assertEquals(0, prefs.getAlbumProcessedGroups(id))
        assertFalse(engine.isAlbumCompleted(id))
        assertEquals(proofs, prefs.cleanupMemberProofs(id))
    }

    private fun cacheHashes(rows: List<ImageFile>) {
        val cache = ImageHashCache.getInstance(context)
        rows.forEach { cache.saveHash(it.toHashKey(), PerceptualHash.HashResult.Success(0L), it.dateModified) }
    }

    @Test
    fun partialAccessCannotGiveAHiddenVolumesLegacyCheckpointOrMarkerToPrimary() = runBlocking {
        val alias = "1010_10"
        seed(alias, listOf("10"))
        shadowOf(context).denyPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        shadowOf(context).grantPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        val engine = AlbumCleanupEngine(context)
        val visible = listOf(row(10))
        assertNull(engine.getCheckpointBatch(id, visible))
        assertNull(engine.getNextBatch(id, visible))
        prefs.markAlbumGroupPermanentlyProcessed(id, alias)
        assertNull(engine.getNextBatch(id, visible))
        assertFalse(engine.isAlbumCompleted(id))
        assertEquals(setOf(alias), prefs.getAlbumPermanentlyProcessedGroups(id))
        assertEquals(listOf(alias) to 0, engine.getCheckpoint(id))
        assertTrue(prefs.cleanupMemberProofs(id).isEmpty())
        shadowOf(context).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        val both = visible + row(10, other)
        assertNull(engine.getNextBatch(id, both))
        assertNull(AlbumCleanupEngine(context).getNextBatch(id, visible))
        assertEquals(setOf(alias), prefs.getAlbumGroupIds(id))
        assertFalse(engine.isAlbumCompleted(id))
    }

    @Test
    fun completeCollisionWithoutProgressRebuildsDurableCountableGroups() = runBlocking {
        val alias = "1010_10"
        seed(alias, listOf("10"))
        shadowOf(context).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        val both = listOf(row(10), row(10, other), row(11).copy(dateModified = 900_000_000L))
        cacheHashes(both)
        val engine = AlbumCleanupEngine(context)
        assertNull(engine.getCheckpointBatch(id, both))
        assertEquals(listOf(alias) to 0, engine.getCheckpoint(id))
        engine.clearCheckpoint(id)
        val batch = checkNotNull(engine.getNextBatch(id, both))
        assertEquals(both.toSet(), batch.images.toSet())
        assertEquals(batch.groupIds.toSet(), prefs.getAlbumGroupIds(id))
        assertEquals(both.size, engine.getTotalImages(id))
        engine.markGroupsProcessed(id, batch.groupIds)
        val fresh = AlbumCleanupEngine(context)
        assertNull(fresh.getNextBatch(id, both))
        assertTrue(fresh.isAlbumCompleted(id))
        assertEquals(0, fresh.getRemainingImages(id))
        assertEquals(batch.groupIds.size, prefs.getAlbumProcessedGroups(id))
        assertNull(fresh.getNextBatch(id, both.map { it.copy(size = 101L) }))
        assertFalse(fresh.isAlbumCompleted(id))
        assertEquals(0, prefs.getAlbumProcessedGroups(id))
        assertNull(fresh.getNextBatch(id, both))
        assertTrue(fresh.isAlbumCompleted(id))
    }

    @Test
    fun priorRecycleReceiptCannotAcknowledgeAReplacementOrTransferCompletion() = runBlocking {
        val engine = AlbumCleanupEngine(context)
        val current = row(12)
        val stale = current.copy(dateAdded = 100L)
        engine.analyzeAlbum(album, listOf(current)).collect()
        val bin = RecycleBinManager.getInstance(context)
        bin.addToRecycleBin(stale)
        engine.recordUserRemovedImage(stale)
        assertNull(engine.getNextBatch(id, emptyList()))
        bin.clearRecycleBin()
        assertTrue(prefs.getAlbumAcknowledgedCleanupMembers(id).isEmpty())
        assertTrue(prefs.getAlbumPermanentlyProcessedGroups(id).isEmpty())
        assertEquals(listOf(current), engine.getNextBatch(id, listOf(current))?.images)
        engine.recordUserRemovedImage(current)
        assertEquals(setOf(current.mediaIdentityKey()), prefs.getAlbumAcknowledgedCleanupMembers(id))
        assertNull(engine.getNextBatch(id, emptyList()))
        assertTrue(engine.isAlbumCompleted(id))
    }
}
