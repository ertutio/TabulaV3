package com.tabula.v3.data.repository

import android.Manifest
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.tabula.v3.data.repository.AlbumManager.ArchiveCommitOutcome
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ArchiveCommitEvidenceTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val sourceUri = Uri.parse("content://media/external/images/media/10")
    private val sourceAlias = Uri.parse("content://media/external_primary/images/media/10?alias=source")
    private val sourceFilesCollectionAlias = Uri.parse("content://media/external/files/10")
    private val sourceBytes = ByteArray(257) { (it * 31).toByte() }
    private lateinit var sourceFile: File
    private lateinit var provider: EvidenceTestProvider
    private lateinit var albumManager: AlbumManager

    @Before
    fun setUp() {
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Tabula/Target")
            .listFiles()
            ?.forEach { it.delete() }
        resetSingleton(AlbumManager::class.java)
        resetSingleton(SystemAlbumSyncManager::class.java)
        resetSingleton(AlbumUsageTracker::class.java)
        File(context.filesDir, "source_images.json").delete()
        File(context.filesDir, "copy_evidence.json").delete()
        sourceFile = File(context.cacheDir, "synthetic-archive-source.jpg").apply {
            parentFile?.mkdirs()
            writeBytes(sourceBytes)
        }
        provider = EvidenceTestProvider(context, sourceFile, sourceUri, sourceAlias, sourceFilesCollectionAlias)
        ShadowContentResolver.registerProviderInternal("media", provider)
        shadowOf(context).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        albumManager = AlbumManager(context)
    }

    @Test fun cancellationClaimsOnlyTheRequestedAction() {
        val a = albumManager.queueImageToAlbum(10, sourceUri.toString(), "A", "A")
        val b = albumManager.queueImageToAlbum(10, sourceUri.toString(), "B", "B")
        assertEquals(a, albumManager.cancelPendingArchive(a.id))
        assertNull(albumManager.cancelPendingArchive(a.id))
        assertEquals(b, albumManager.getLastPendingArchive())
        assertEquals(b, albumManager.cancelPendingArchive(b.id))
    }

    @After
    fun tearDown() {
        if (::provider.isInitialized) provider.cleanSyntheticFiles()
        if (::sourceFile.isInitialized) sourceFile.delete()
    }

    @Test
    fun concurrentCommitsOfSameActionCopyExactlyOnce() = runBlocking {
        repeat(5) {
            provider.resetCopyState()
            val action = albumManager.queueImageToAlbum(1L, sourceUri.toString(), "Target", "Target")

            val first = async(Dispatchers.IO) { albumManager.commitPendingArchive(action.id) }
            val second = async(Dispatchers.IO) { albumManager.commitPendingArchive(action.id) }
            val outcomes = listOf(first.await(), second.await())

            assertEquals(1, provider.insertCalls)
            assertEquals(
                setOf(ArchiveCommitOutcome.COMMITTED, ArchiveCommitOutcome.NOT_CLAIMED),
                outcomes.toSet()
            )
        }
    }

    @Test
    fun successfulCommitWritesEvidenceAndSourceRecord() = runBlocking {
        val action = albumManager.queueImageToAlbum(1L, sourceUri.toString(), "Target", "Target")

        val outcome = albumManager.commitPendingArchive(action.id)

        assertEquals(ArchiveCommitOutcome.COMMITTED, outcome)
        assertNotNull(provider.insertedTargetUri)
        val evidence = albumManager.copyEvidenceStore.loadAll()
        assertEquals(1, evidence.size)
        val entry = evidence.getValue(sourceUri.toString())
        assertEquals(provider.insertedTargetUri!!.toString(), entry.destinationUri)
        assertEquals(257L, entry.byteCount)
        assertEquals(sha256Hex(sourceBytes), entry.sha256Hex)
        assertEquals("Target", entry.albumId)
        assertEquals(listOf(sourceUri.toString()), albumManager.getSourceImagesForAlbum("Target").map { it.toString() })
        assertArrayEquals(sourceBytes, sourceFile.readBytes())
    }

    @Test
    fun concurrentCopiesWaitForPendingInsertThenReuseTheSinglePublishedRow() = runBlocking(Dispatchers.IO) {
        val manager = SystemAlbumSyncManager.getInstance(context)
        val inserted = CountDownLatch(1)
        val release = CountDownLatch(1)
        provider.afterInsert = {
            provider.afterInsert = null
            inserted.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        val first = async { manager.copyImageWithEvidence(sourceUri, "Target") }
        val second = try {
            assertTrue(inserted.await(10, TimeUnit.SECONDS))
            // 直接运行到首个挂起点，确保第二个调用已到达事务入口。
            async(start = CoroutineStart.UNDISPATCHED) {
                manager.copyImageWithEvidence(sourceUri, "Target")
            }.also {
                assertFalse(it.isCompleted)
                assertEquals(1, provider.insertCalls)
            }
        } finally {
            release.countDown()
        }
        val created = requireNotNull(first.await())
        val reused = requireNotNull(second.await())
        assertFalse(created.reused)
        assertTrue(reused.reused)
        assertEquals(created.uri, reused.uri)
        assertEquals(1, provider.insertCalls)
        assertEquals(listOf(created.uri), provider.publishUpdateUris)
        assertTrue(provider.deleteUris.isEmpty())
        assertArrayEquals(sourceBytes, sourceFile.readBytes())
    }

    @Test
    fun cancelledPublisherRollsBackBeforeNextCopyCanClaimItsRow() = runBlocking(Dispatchers.IO) {
        val manager = SystemAlbumSyncManager.getInstance(context)
        val published = CountDownLatch(1)
        val release = CountDownLatch(1)
        provider.afterPublish = {
            provider.afterPublish = null
            published.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        val first = async { manager.addImageToSystemAlbum(sourceUri, "Target") }
        val second = try {
            assertTrue(published.await(10, TimeUnit.SECONDS))
            async(start = CoroutineStart.UNDISPATCHED) {
                manager.copyImageWithEvidence(sourceUri, "Target")
            }.also {
                assertFalse(it.isCompleted)
                first.cancel()
            }
        } finally {
            release.countDown()
        }
        first.join()
        assertTrue(first.isCancelled)
        val survivor = requireNotNull(second.await())
        assertFalse(survivor.reused)
        assertEquals(2, provider.publishUpdateUris.size)
        assertEquals(listOf(provider.publishUpdateUris.first()), provider.deleteUris)
        assertEquals(survivor.uri, provider.publishUpdateUris.last())
        assertFalse(survivor.uri in provider.deleteUris)
        val row = provider.rows.getValue(survivor.uri.lastPathSegment!!.toLong())
        assertFalse(row.isPending)
        assertArrayEquals(sourceBytes, row.file.readBytes())
        assertArrayEquals(sourceBytes, sourceFile.readBytes())
    }

    @Test
    fun queuedSdTargetSurvivesRefreshAndNeverReusesMatchingPrimaryCopy() = runBlocking {
        val sd = "1234-abcd"
        val path = "Pictures/Tabula/Target"
        val wrongVolumeCopy = provider.addTargetCandidate(sourceFile.name, sourceBytes)
        albumManager.refreshAlbumsFromSystem(
            listOf(LocalImageRepository.SystemBucket("Target", 1, 12L, path, sd))
        )
        val action = albumManager.queueImageToAlbum(10L, sourceUri.toString(), "Target", "Target")
        // 延迟提交之前，列表又刷新为同名主卷桶。
        albumManager.refreshAlbumsFromSystem()
        val receipt = albumManager.commitPendingArchiveWithReceipt(action.id)

        assertEquals(ArchiveCommitOutcome.COMMITTED, receipt.outcome)
        assertFalse(receipt.reused)
        assertTrue(receipt.evidenceRecorded)
        assertEquals(257L, receipt.byteCount)
        assertEquals(listOf(MediaStore.Images.Media.getContentUri(sd)), provider.insertCollections)
        val inserted = requireNotNull(provider.insertedTargetUri)
        assertEquals(sd, inserted.pathSegments.first())
        assertEquals(inserted.toString(), receipt.destinationUri)
        assertEquals(receipt.destinationUri, albumManager.copyEvidenceStore.loadAll().getValue(sourceUri.toString()).destinationUri)
        val row = provider.rows.getValue(inserted.lastPathSegment!!.toLong())
        assertEquals("$path/", row.relativePath)
        assertFalse(row.isPending)
        assertArrayEquals(sourceBytes, row.file.readBytes())
        assertFalse(wrongVolumeCopy in provider.openReadUris)
        assertTrue(provider.deleteUris.isEmpty())
        assertArrayEquals(sourceBytes, sourceFile.readBytes())
    }

    @Test
    fun verifiedSdReuseDoesNotIncrementAlbumCountDuringBatch() = runBlocking {
        val copy = provider.addTargetCandidate(
            sourceFile.name, sourceBytes, volumeName = "1234-abcd",
            bucketName = "Travel", relativePath = "DCIM/Travel/"
        )
        albumManager.refreshAlbumsFromSystem()
        val action = albumManager.queueImageToAlbum(10L, sourceUri.toString(), "Travel", "Travel")
        albumManager.queueImageToAlbum(10L, sourceUri.toString(), "Travel", "Travel")

        val receipt = albumManager.commitPendingArchiveWithReceipt(action.id)

        assertEquals(ArchiveCommitOutcome.COMMITTED, receipt.outcome)
        assertTrue(receipt.reused)
        assertTrue(receipt.evidenceRecorded)
        assertEquals(copy.toString(), receipt.destinationUri)
        assertEquals(1, albumManager.albums.value.single { it.name == "Travel" }.imageCount)
        assertEquals(0, provider.insertCalls)
        assertTrue(provider.openWriteUris.isEmpty())
        assertTrue(provider.deleteUris.isEmpty())
        assertNotNull(albumManager.cancelLastPendingArchive())
    }

    @Test
    fun noSnapshotRejectsAmbiguousWritesAndEvidenceEvenWithAReusableCopy() = runBlocking {
        val manager = SystemAlbumSyncManager.getInstance(context)
        val matching = provider.addTargetCandidate(sourceFile.name, sourceBytes, volumeName = "1234-abcd")
        assertNull(manager.copyImageWithEvidence(sourceUri, "Target"))
        val result = manager.addImageToSystemAlbumOutcome(sourceUri, "Target")
        assertEquals(SystemAlbumSyncManager.MediaTransferOutcome.FAILED, result.outcome)
        assertNull(manager.addImageToSystemAlbum(sourceUri, "Target", "new-name.jpg"))
        assertEquals(matching, manager.addImageToSystemAlbum(sourceUri, "Target"))
        assertEquals(0, provider.insertCalls)
        assertTrue(provider.openWriteUris.isEmpty())
        assertTrue(provider.deleteUris.isEmpty())
        assertTrue(albumManager.copyEvidenceStore.loadAll().isEmpty())
    }

    @Test
    fun mergedNamesFailWithoutGuessingACopyDestination() = runBlocking {
        provider.addTargetCandidate("other.jpg", sourceBytes, volumeName = "1234-abcd")
        albumManager.refreshAlbumsFromSystem()
        val action = albumManager.queueImageToAlbum(10L, sourceUri.toString(), "Target", "Target")

        val receipt = albumManager.commitPendingArchiveWithReceipt(action.id)
        val batch = albumManager.copyImagesByIdentity(listOf("external_primary|10"), "Target")

        assertEquals(ArchiveCommitOutcome.COPY_FAILED, receipt.outcome)
        assertTrue(receipt.ambiguousTarget)
        assertTrue(batch.ambiguousTarget)
        assertEquals(1, batch.failedCount)
        assertTrue(copyImagesResultMessage(batch).contains("同名"))
        assertEquals(0, provider.insertCalls)
        assertTrue(albumManager.copyEvidenceStore.loadAll().isEmpty())
        assertTrue(provider.deleteUris.isEmpty())
    }

    @Test
    fun unknownOrUnavailableVolumeNeverFallsBackToPrimary() = runBlocking {
        val sdCollection = MediaStore.Images.Media.getContentUri("1234-abcd")
        provider.queryExceptionFor = { if (it == sdCollection) SecurityException("card unavailable") else null }
        for (volume in listOf(null, "external", "1234-abcd")) {
            albumManager.refreshAlbumsFromSystem(
                listOf(LocalImageRepository.SystemBucket("Target", 1, 12L, "Pictures/Target", volume))
            )
            val action = albumManager.queueImageToAlbum(10L, sourceUri.toString(), "Target", "Target")
            val receipt = albumManager.commitPendingArchiveWithReceipt(action.id)
            assertEquals(ArchiveCommitOutcome.COPY_FAILED, receipt.outcome)
        }
        assertTrue(sdCollection in provider.queryUris)
        assertEquals(0, provider.insertCalls)
        assertTrue(provider.deleteUris.isEmpty())
        assertTrue(albumManager.copyEvidenceStore.loadAll().isEmpty())
        assertArrayEquals(sourceBytes, sourceFile.readBytes())
    }

    @Test
    fun insertionReturningAnotherVolumeIsNeitherWrittenNorDeleted() = runBlocking {
        provider.insertVolumeOverride = "external_primary"
        albumManager.refreshAlbumsFromSystem(
            listOf(LocalImageRepository.SystemBucket("Target", 1, 12L, "DCIM/Target", "1234-abcd"))
        )
        val action = albumManager.queueImageToAlbum(10L, sourceUri.toString(), "Target", "Target")

        val receipt = albumManager.commitPendingArchiveWithReceipt(action.id)

        assertEquals(ArchiveCommitOutcome.COPY_FAILED, receipt.outcome)
        assertFalse(receipt.evidenceRecorded)
        assertNull(receipt.destinationUri)
        assertEquals(1, provider.insertCalls)
        assertTrue(provider.openWriteUris.isEmpty())
        assertTrue(provider.deleteUris.isEmpty())
        assertTrue(albumManager.copyEvidenceStore.loadAll().isEmpty())
        assertArrayEquals(sourceBytes, sourceFile.readBytes())
    }

    @Test
    fun destinationMovedAtPublicationCannotAuthorizeSourceCleanup() = runBlocking {
        provider.afterPublish = {
            provider.rows.getValue(provider.insertedTargetUri!!.lastPathSegment!!.toLong()).relativePath = "DCIM/Elsewhere/"
        }
        val action = albumManager.queueImageToAlbum(10L, sourceUri.toString(), "Target", "Target")

        val receipt = albumManager.commitPendingArchiveWithReceipt(action.id)

        assertEquals(ArchiveCommitOutcome.COPY_FAILED, receipt.outcome)
        assertEquals(1, provider.publishUpdateUris.size)
        assertTrue(provider.deleteUris.isEmpty())
        assertTrue(albumManager.copyEvidenceStore.loadAll().isEmpty())
        assertTrue(albumManager.getSourceImagesForAlbum("Target").isEmpty())
        assertArrayEquals(sourceBytes, sourceFile.readBytes())
    }

    @Test
    fun copyFailureLeavesNoLedgerOrSourceRecord() = runBlocking {
        val action = albumManager.queueImageToAlbum(1L, sourceUri.toString(), "Target", "Target")
        provider.failSourceReadOpen = true

        val outcome = albumManager.commitPendingArchive(action.id)

        assertEquals(ArchiveCommitOutcome.COPY_FAILED, outcome)
        assertEquals(1, provider.insertCalls)
        assertEquals(listOf(provider.insertedTargetUri), provider.deleteUris)
        assertTrue(albumManager.copyEvidenceStore.loadAll().isEmpty())
        assertTrue(albumManager.getSourceImagesForAlbum("Target").isEmpty())
        assertArrayEquals(sourceBytes, sourceFile.readBytes())
    }

    @Test
    fun evidenceWriteFailureKeepsSourceUnverifiedButArchiveCommits() = runBlocking {
        albumManager.copyEvidenceStore = CopyEvidenceStore(object : CopyEvidenceStorage {
            override fun read(): String? = null
            override fun write(content: String) = throw java.io.IOException("injected ledger write failure")
        })
        val action = albumManager.queueImageToAlbum(1L, sourceUri.toString(), "Target", "Target")

        val receipt = albumManager.commitPendingArchiveWithReceipt(action.id)

        assertEquals(ArchiveCommitOutcome.COMMITTED, receipt.outcome)
        assertFalse(receipt.evidenceRecorded)
        assertEquals(provider.insertedTargetUri.toString(), receipt.destinationUri)
        assertNotNull(provider.insertedTargetUri)
        assertFalse(provider.rows.getValue(provider.insertedTargetUri!!.lastPathSegment!!.toLong()).isPending)
        assertTrue(albumManager.copyEvidenceStore.loadAll().isEmpty())
        assertEquals(listOf(sourceUri.toString()), albumManager.getSourceImagesForAlbum("Target").map { it.toString() })
    }

    @Test
    fun cancelThenCommitIsNotClaimed() = runBlocking {
        val action = albumManager.queueImageToAlbum(1L, sourceUri.toString(), "Target", "Target")
        assertNotNull(albumManager.cancelLastPendingArchive())

        val outcome = albumManager.commitPendingArchive(action.id)

        assertEquals(ArchiveCommitOutcome.NOT_CLAIMED, outcome)
        assertEquals(0, provider.insertCalls)
        assertTrue(albumManager.copyEvidenceStore.loadAll().isEmpty())
    }

    @Test
    fun queueRebuildDropsPendingActionWithoutSideEffects() = runBlocking {
        // TC57 排队后重建：队列仅在内存，进程重建后旧 action 不产生任何副作用。
        val action = albumManager.queueImageToAlbum(1L, sourceUri.toString(), "Target", "Target")
        resetSingleton(AlbumManager::class.java)
        resetSingleton(SystemAlbumSyncManager::class.java)
        resetSingleton(AlbumUsageTracker::class.java)
        val rebuilt = AlbumManager(context)

        val outcome = rebuilt.commitPendingArchive(action.id)

        assertEquals(ArchiveCommitOutcome.NOT_CLAIMED, outcome)
        assertEquals(0, provider.insertCalls)
        assertTrue(rebuilt.copyEvidenceStore.loadAll().isEmpty())
        assertTrue(rebuilt.getSourceImagesForAlbum("Target").isEmpty())
    }

    @Test
    fun commitOfUnknownActionIdIsNotClaimed() = runBlocking {
        val outcome = albumManager.commitPendingArchive("no-such-action")

        assertEquals(ArchiveCommitOutcome.NOT_CLAIMED, outcome)
        assertEquals(0, provider.insertCalls)
    }

    // ===== TC57 后半：撤销与并发提交交错（包C 2026-11-08）=====
    // 断言：同一 action 的撤销与提交在任意交错下至多一次复制副作用，
    // 且“撤销成功⇒零副作用”与“提交成功⇒恰好一次副作用+账本/源记录齐”互斥成立。

    /** 每轮重置账本与源记录，使逐轮断言互不叠加。 */
    private suspend fun resetLedgerAndSourceRecords() {
        albumManager.clearDeletedUris(setOf(sourceUri.toString()))
    }

    @Test
    fun cancelDuringInFlightCommitDoesNotDisturbTheSingleCopy() = runBlocking {
        // 确定性交错：提交已领取（队列已摘除）且复制推进到源读取时，撤销入口触发。
        val action = albumManager.queueImageToAlbum(1L, sourceUri.toString(), "Target", "Target")
        val copyReachedSource = CountDownLatch(1)
        val releaseCopy = CountDownLatch(1)
        provider.afterSourceRead = {
            copyReachedSource.countDown()
            releaseCopy.await(10, TimeUnit.SECONDS)
        }

        val commit = async(Dispatchers.IO) { albumManager.commitPendingArchive(action.id) }
        assertTrue(copyReachedSource.await(10, TimeUnit.SECONDS))

        // 复制在途：队列已无该 action——撤销不得报出已领取的操作，也不得扰动唯一复制。
        assertNull(albumManager.cancelLastPendingArchive())

        releaseCopy.countDown()
        assertEquals(ArchiveCommitOutcome.COMMITTED, commit.await())
        assertEquals(1, provider.insertCalls)
        assertEquals(1, albumManager.copyEvidenceStore.loadAll().size)
        assertEquals(
            listOf(sourceUri.toString()),
            albumManager.getSourceImagesForAlbum("Target").map { it.toString() }
        )
        assertArrayEquals(sourceBytes, sourceFile.readBytes())
    }

    @Test
    fun cancelDuringInFlightCommitTargetsOnlyRemainingPendingAction() = runBlocking {
        // 排队 A、B：A 提交已领取且复制在途时撤销——撤销只摘除仍待执行的 B，
        // 不扰动 A 的唯一副作用；被撤销的 B 保持零复制。
        val actionA = albumManager.queueImageToAlbum(1L, sourceUri.toString(), "Target", "Target")
        val actionB = albumManager.queueImageToAlbum(2L, sourceUri.toString(), "Target", "Target")
        val copyReachedSource = CountDownLatch(1)
        val releaseCopy = CountDownLatch(1)
        provider.afterSourceRead = {
            copyReachedSource.countDown()
            releaseCopy.await(10, TimeUnit.SECONDS)
        }

        val commitA = async(Dispatchers.IO) { albumManager.commitPendingArchive(actionA.id) }
        assertTrue(copyReachedSource.await(10, TimeUnit.SECONDS))

        val cancelled = albumManager.cancelLastPendingArchive()

        releaseCopy.countDown()
        assertEquals(ArchiveCommitOutcome.COMMITTED, commitA.await())
        assertEquals(actionB.id, cancelled?.id)
        assertEquals(1, provider.insertCalls)
        assertEquals(1, albumManager.copyEvidenceStore.loadAll().size)
        assertEquals(
            listOf(sourceUri.toString()),
            albumManager.getSourceImagesForAlbum("Target").map { it.toString() }
        )
    }

    @Test
    fun concurrentCancelAndCommitOfSameActionResolveExactlyOneWinner() = runBlocking {
        repeat(10) {
            resetLedgerAndSourceRecords()
            provider.resetCopyState()
            val action = albumManager.queueImageToAlbum(1L, sourceUri.toString(), "Target", "Target")

            val commit = async(Dispatchers.IO) { albumManager.commitPendingArchive(action.id) }
            val cancel = async(Dispatchers.IO) { albumManager.cancelLastPendingArchive() }
            val outcome = commit.await()
            val cancelled = cancel.await()

            if (cancelled != null) {
                // 撤销赢：action 不得再产生任何副作用，也不得冒充提交成功。
                assertEquals(ArchiveCommitOutcome.NOT_CLAIMED, outcome)
                assertEquals(0, provider.insertCalls)
                assertTrue(albumManager.copyEvidenceStore.loadAll().isEmpty())
                assertTrue(albumManager.getSourceImagesForAlbum("Target").isEmpty())
            } else {
                // 提交赢：撤销不得撤走已领取的操作；复制恰好一次且账本/源记录齐。
                assertEquals(ArchiveCommitOutcome.COMMITTED, outcome)
                assertEquals(1, provider.insertCalls)
                assertEquals(1, albumManager.copyEvidenceStore.loadAll().size)
                assertEquals(
                    listOf(sourceUri.toString()),
                    albumManager.getSourceImagesForAlbum("Target").map { it.toString() }
                )
            }
        }
    }

    private fun resetSingleton(clazz: Class<*>) {
        val field = clazz.getDeclaredField("instance")
        field.isAccessible = true
        field.set(null, null)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
