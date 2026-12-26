package com.tabula.v3.data.repository

import android.Manifest
import android.net.Uri
import com.tabula.v3.data.model.AlbumCopyTarget
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import org.robolectric.shadows.ShadowContentResolver
import java.io.File

/** Exercise real copy, reuse, ledger and cleanup code against synthetic MediaStore rows only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ArchiveSafetyBoundaryTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val original = Uri.parse("content://media/external_primary/images/media/10")
    private val aggregateAlias = Uri.parse("content://media/external/images/media/10")
    private val bytes = ByteArray(8193) { (it * 31).toByte() }
    private val bin = RecycleBinManager(MemoryRecycleBinStorage(), MemoryRecycleBinStorage())
    private val restore = mutableListOf<() -> Unit>()
    private lateinit var source: File
    private lateinit var media: EvidenceTestProvider
    private lateinit var albums: AlbumManager
    private val sync get() = SystemAlbumSyncManager.getInstance(context)

    @Before fun setUp() {
        // Use the same in-memory bin in Debug and Release unit tests.
        for (type in listOf(SystemAlbumSyncManager::class.java, AlbumUsageTracker::class.java,
            RecycleBinManager::class.java)) {
            val field = type.getDeclaredField("instance").apply { isAccessible = true }
            val previous = field.get(null)
            restore += { field.set(null, previous) }
            field.set(null, if (type == RecycleBinManager::class.java) bin else null)
        }
        source = File(context.cacheDir, "archive-boundary.jpg").apply { writeBytes(bytes) }
        media = EvidenceTestProvider(context, source, original, aggregateAlias,
            Uri.parse("content://media/external/files/10"))
        ShadowContentResolver.registerProviderInternal("media", media)
        shadowOf(context).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        albums = AlbumManager(context).apply {
            copyEvidenceStore = CopyEvidenceStore(MemoryCopyEvidenceStorage())
        }
    }

    @After fun tearDown() {
        restore.forEach { it() }
        if (::media.isInitialized) media.cleanSyntheticFiles()
        if (::source.isInitialized) source.delete()
    }

    // Use existing non-Tabula albums so normal source tracking is active on both ends.
    private fun photo(bucket: String) = media.addTargetCandidate(
        source.name, bytes, bucketName = bucket, relativePath = "DCIM/$bucket/"
    )

    private suspend fun archive(from: Uri, to: Uri) {
        val row = media.rows.getValue(to.lastPathSegment!!.toLong())
        val action = albums.queueImageToAlbum(
            from.lastPathSegment!!.toLong(), from.toString(), row.bucketName, row.bucketName,
            copyTarget = AlbumCopyTarget(row.volumeName, row.relativePath)
        )
        val receipt = albums.commitPendingArchiveWithReceipt(action.id)
        assertEquals(AlbumManager.ArchiveCommitOutcome.COMMITTED, receipt.outcome)
        assertTrue(receipt.reused && receipt.evidenceRecorded)
        assertEquals(to.toString(), receipt.destinationUri)
        assertEquals(to.toString(), albums.copyEvidenceStore.get(from.toString())?.destinationUri)
        assertTrue(sync.verifyCopyIntegrity(from, to))
    }

    private suspend fun assertCleanup(total: Int, vararg allowed: Uri) {
        val preview = albums.getCleanableUrisForAllAlbums()
        val confirmed = albums.getReverifiedCleanableUrisForAllAlbums()
        val message = "preview=$preview confirmed=$confirmed"
        for (result in listOf(preview, confirmed)) {
            assertEquals(message, total, result.sourceTotalCount)
            assertEquals(message, allowed.toSet(), result.allUris.toSet())
            assertEquals(message, allowed.size, result.totalValidCount)
            assertEquals(message, total - allowed.size, result.unverifiedSourceCount)
        }
        assertTrue(media.deleteUris.isEmpty() && media.openWriteUris.isEmpty())
    }

    @Test fun reciprocalReusedCopiesCannotAuthorizeEachOthersRemoval() = runBlocking {
        val b = photo("B")
        archive(original, b)
        archive(b, original)
        assertCleanup(2)
        assertTrue(albums.getCleanableUrisForAlbum("Camera").isEmpty)
        assertTrue(albums.getCleanableUrisForAlbum("B").isEmpty)
    }

    @Test fun aSourceAliasDoesNotHideACycleAcrossAlbums() = runBlocking {
        val b = photo("B")
        archive(aggregateAlias, b)
        archive(b, original)
        assertCleanup(2)
    }

    @Test fun chainKeepsItsMiddleCopyAndStillOffersBothIndependentRoots() = runBlocking {
        val b = photo("B")
        val d = photo("D")
        archive(original, b)
        archive(b, photo("C"))
        archive(d, photo("E"))
        assertCleanup(3, original, d)
        // Album C alone does not show that B is also the only backing copy for A.
        assertTrue(albums.getCleanableUrisForAlbum("C").isEmpty)
        assertEquals(listOf(original), albums.getCleanableUrisForAlbum("B").allUris)
    }

    @Test fun stillReadableCopyInSoftBinCannotBackSourceCleanup() = runBlocking {
        val b = photo("B")
        archive(original, b)
        assertCleanup(1, original)
        bin.addToRecycleBin(fixturePhoto(b.lastPathSegment!!.toLong()).copy(
            uri = b, volumeName = "external_primary", displayName = source.name,
            bucketDisplayName = "B", relativePath = "DCIM/B/", size = bytes.size.toLong()
        ))
        assertEquals(b, bin.loadRecycleBin().single().uri)
        assertArrayEquals(bytes, media.rows.getValue(b.lastPathSegment!!.toLong()).file.readBytes())
        assertCleanup(1)
        assertTrue(albums.getCleanableUrisForAlbum("B").isEmpty)
    }

    @Test fun pendingDeletionAloneMakesTheBackingCopyUnsafe() = runBlocking {
        val b = photo("B")
        archive(original, b)
        assertCleanup(1, original)
        bin.beginDeletion(listOf(b))
        assertEquals(listOf(b), bin.pendingDeletionUris())
        assertTrue(bin.loadRecycleBin().isEmpty())
        assertCleanup(1)
    }

    @Test fun differentVolumeWithTheSameNumericIdDoesNotBlockASafePair() = runBlocking {
        val b = photo("B")
        archive(original, b)
        val id = b.lastPathSegment!!.toLong()
        val other = media.addTargetCandidate(source.name, bytes, idOverride = id, volumeName = "1234-abcd")
        bin.addToRecycleBin(fixturePhoto(id).copy(uri = other, volumeName = "1234-abcd"))
        assertCleanup(1, original)
    }

    @Test fun vanishedCopyDuringFirstRequestKeepsTheNextSource() = runBlocking {
        val copies = independentArchivePairs()
        val confirmed = albums.getCleanableUrisForAllAlbums()
        assertEquals(copies.keys, confirmed.allUris.toSet())
        val requests = mutableListOf<List<Uri>>()
        val reported = mutableListOf<Set<Uri>>()

        val summary = albums.deleteVerifiedSources(confirmed, batchSize = 1, request = { batch ->
            requests.add(batch)
            if (requests.size == 1) {
                val later = copies.keys.single { it != batch.single() }
                val missingCopy = copies.getValue(later)
                assertTrue(media.rows.remove(missingCopy.lastPathSegment!!.toLong()) != null)
            }
            BatchDeleteResult.Completed(batch.toSet())
        }, onDeleted = { reported.add(it) })

        val first = requests.first().single()
        assertEquals(listOf(listOf(first)), requests)
        assertEquals(listOf(setOf(first)), reported)
        assertEquals(setOf(first), summary.deleted)
        assertEquals(copies.keys - first, summary.remaining)
        assertFalse(summary.cancelled)
        assertTrue(media.deleteUris.isEmpty())
    }

    @Test fun matchingReplacementBytesAtBothUrisCannotUseTheOldEvidence() = runBlocking {
        val copy = photo("B")
        archive(original, copy)
        val confirmed = albums.getCleanableUrisForAllAlbums()
        assertEquals(listOf(original), confirmed.allUris)
        val oldEntry = requireNotNull(albums.copyEvidenceStore.get(original.toString()))

        val replacement = differentBytes()
        source.writeBytes(replacement)
        media.rows.getValue(copy.lastPathSegment!!.toLong()).file.writeBytes(replacement)
        assertTrue(sync.verifyCopyIntegrity(original, copy))
        assertEquals(oldEntry, albums.copyEvidenceStore.get(original.toString()))

        assertConfirmedSourceRetained(confirmed)
    }

    @Test fun anEqualNewCopyCannotReuseConfirmationForThePreviousEvidence() = runBlocking {
        val initialCopy = photo("B")
        archive(original, initialCopy)
        val confirmed = albums.getCleanableUrisForAllAlbums()
        assertEquals(listOf(original), confirmed.allUris)
        val oldEntry = requireNotNull(albums.copyEvidenceStore.get(original.toString()))

        val newCopy = photo("C")
        archive(original, newCopy)
        val rebound = requireNotNull(albums.copyEvidenceStore.get(original.toString()))
        assertEquals(newCopy.toString(), rebound.destinationUri)
        assertEquals(oldEntry.byteCount, rebound.byteCount)
        assertEquals(oldEntry.sha256Hex, rebound.sha256Hex)
        assertTrue(sync.verifyCopyIntegrity(original, initialCopy))
        assertTrue(albums.getCleanableUrisForAllAlbums().allUris.contains(original))

        assertConfirmedSourceRetained(confirmed)
    }

    @Test fun rejectedFullBatchRechecksEachSplitBeforeRequestingDeletion() = runBlocking {
        val copies = independentArchivePairs()
        val confirmed = albums.getCleanableUrisForAllAlbums()
        assertEquals(copies.keys, confirmed.allUris.toSet())
        val requests = mutableListOf<List<Uri>>()
        val reported = mutableListOf<Set<Uri>>()
        var changedSource: Uri? = null

        val summary = albums.deleteVerifiedSources(confirmed, batchSize = 2, request = { batch ->
            requests.add(batch)
            if (requests.size == 1) {
                assertEquals(copies.keys, batch.toSet())
                val firstSplitSource = batch.first()
                changedSource = firstSplitSource
                val copy = copies.getValue(firstSplitSource)
                media.rows.getValue(copy.lastPathSegment!!.toLong()).file.writeBytes(differentBytes())
                BatchDeleteResult.Failed("Provider rejected the full request", canSplit = true)
            } else {
                BatchDeleteResult.Completed(batch.toSet())
            }
        }, onDeleted = { reported.add(it) })

        val stale = requireNotNull(changedSource)
        val safe = (copies.keys - stale).single()
        assertEquals(listOf(listOf(safe)), requests.drop(1))
        assertEquals(listOf(setOf(safe)), reported)
        assertEquals(setOf(safe), summary.deleted)
        assertEquals(setOf(stale), summary.remaining)
        assertEquals("副本尚未验证，已保留 1 张原图", summary.error)
        assertFalse(summary.cancelled)
        assertTrue(media.deleteUris.isEmpty())
    }

    private suspend fun independentArchivePairs(): Map<Uri, Uri> {
        val secondSource = photo("C")
        val copies = linkedMapOf(original to photo("B"), secondSource to photo("D"))
        for ((from, to) in copies) archive(from, to)
        return copies
    }

    private fun differentBytes(): ByteArray =
        bytes.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }

    private suspend fun assertConfirmedSourceRetained(confirmed: AlbumManager.CleanableUrisResult) {
        val requests = mutableListOf<List<Uri>>()
        val reported = mutableListOf<Set<Uri>>()
        val summary = albums.deleteVerifiedSources(
            confirmed,
            request = { batch ->
                requests.add(batch)
                BatchDeleteResult.Completed(batch.toSet())
            },
            onDeleted = { reported.add(it) }
        )
        assertTrue("A stale confirmation authorized deletion: $requests", requests.isEmpty())
        assertTrue("A retained original was reported deleted: $reported", reported.isEmpty())
        assertTrue(summary.deleted.isEmpty())
        assertEquals(setOf(original), summary.remaining)
        assertFalse(summary.cancelled)
        assertTrue(media.deleteUris.isEmpty())
    }

    private fun assertPreserved(old: Uri, expected: ByteArray) {
        assertArrayEquals(bytes, source.readBytes())
        val row = media.rows.getValue(old.lastPathSegment!!.toLong())
        assertArrayEquals(expected, row.file.readBytes())
        assertFalse(row.isPending)
        assertFalse(media.openWriteUris.any { it == old || it == original })
        assertFalse(media.deleteUris.any { it == old || it == original })
    }

    @Test fun selectionExpiresWhileWritingPendingCopyOnlyThatCopyRollsBack() = runBlocking {
        val old = media.addTargetCandidate("other.jpg", bytes)
        val initialRows = media.rows.keys.toSet()
        var valid = true
        media.afterSourceRead = {
            val pending = requireNotNull(media.insertedTargetUri)
            check(media.rows.getValue(pending.lastPathSegment!!.toLong()).isPending)
            valid = false
        }
        val result = sync.copyImageWithEvidence(original, "Target") { valid }

        assertFalse("Did not reach the pending copy phase", valid)
        val pending = requireNotNull(media.insertedTargetUri)
        assertNull(result)
        assertTrue(media.publishUpdateUris.isEmpty())
        assertEquals(listOf(pending), media.deleteUris)
        assertEquals(initialRows, media.rows.keys)
        assertPreserved(old, bytes)
    }

    @Test fun selectionExpiresDuringDigestCheckCannotAuthorizeOldCopyReuse() = runBlocking {
        val old = media.addTargetCandidate(source.name, bytes)
        var valid = true
        media.afterSourceRead = { valid = false }
        val result = sync.copyImageWithEvidence(original, "Target") { valid }

        assertFalse("Did not reach duplicate comparison", valid)
        assertNull(result)
        assertEquals(0, media.insertCalls)
        assertTrue(media.deleteUris.isEmpty() && media.updateUris.isEmpty())
        assertPreserved(old, bytes)
    }

    @Test fun selectionExpiresComparingDifferentBytesMustStopBeforeInsert() = runBlocking {
        val different = bytes.copyOf().apply { this[lastIndex] = 31 }
        val old = media.addTargetCandidate(source.name, different)
        var valid = true
        media.afterSourceRead = { valid = false }
        val result = sync.copyImageWithEvidence(original, "Target") { valid }

        assertFalse("Did not reach duplicate comparison", valid)
        assertNull(result)
        assertEquals(0, media.insertCalls)
        assertTrue(media.deleteUris.isEmpty() && media.updateUris.isEmpty())
        assertPreserved(old, different)
    }

    @Test fun unchangedSelectionPublishesOnceAndReusesVerifiedBytes() = runBlocking {
        val first = requireNotNull(sync.copyImageWithEvidence(original, "Target") { true })
        val second = requireNotNull(sync.copyImageWithEvidence(original, "Target") { true })
        assertFalse(first.reused)
        assertTrue(second.reused)
        assertEquals(first.uri, second.uri)
        assertEquals(1, media.insertCalls)
        assertEquals(listOf(first.uri), media.publishUpdateUris)
        assertTrue(media.deleteUris.isEmpty())
        assertTrue(sync.verifyCopyIntegrity(original, second.uri))
        assertArrayEquals(bytes, source.readBytes())
    }
}
