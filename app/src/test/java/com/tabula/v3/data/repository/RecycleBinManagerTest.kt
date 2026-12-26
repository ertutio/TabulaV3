package com.tabula.v3.data.repository

import android.net.Uri
import com.tabula.v3.data.model.ImageFile
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal class MemoryRecycleBinStorage(var content: String? = null) : RecycleBinStorage {
    var failRead = false
    var failWrite = false
    var writes = 0
    override fun read(): String? {
        if (failRead) throw IOException("Injected read failure")
        return content
    }
    override fun write(content: String) {
        if (failWrite) throw IOException("Injected write failure")
        writes++
        this.content = content
    }
}

internal fun fixturePhoto(id: Long) = ImageFile(
    id, Uri.parse("content://media/external/images/media/$id"), "test.jpg",
    1L, 100L, 10, 10, null, deletedAt = 1L
)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class RecycleBinManagerTest {
    private suspend fun expectFailure(block: suspend () -> Unit) {
        try { block(); fail("Expected persistence failure") }
        catch (expected: RecycleBinPersistenceException) { assertNotNull(expected.cause) }
    }

    private fun verifiedFixture(id: Long) = fixturePhoto(id).copy(
        uri = Uri.parse("content://media/external_primary/images/media/$id"),
        volumeName = "external_primary",
        relativePath = "Pictures/Fixtures/",
        dateAdded = 1L,
        deletedAt = 0L
    )

    @Test fun queuedVerifiedWriteRejectsReplacementVersion() = runBlocking {
        assertQueuedVerifiedWriteBecomesStale(replaceVersion = true)
    }

    @Test fun queuedVerifiedWriteRejectsNarrowedAccess() = runBlocking {
        assertQueuedVerifiedWriteBecomesStale(replaceVersion = false)
    }

    private suspend fun assertQueuedVerifiedWriteBecomesStale(replaceVersion: Boolean) = withContext(Dispatchers.IO) {
        val persisted = MemoryRecycleBinStorage()
        val holdingWrite = CompletableDeferred<Unit>()
        val releaseWrite = CountDownLatch(1)
        val storage = object : RecycleBinStorage {
            override fun read() = persisted.read()
            override fun write(content: String) {
                if (holdingWrite.complete(Unit)) {
                    check(releaseWrite.await(10, TimeUnit.SECONDS)) { "Timed out waiting to release prior write" }
                }
                persisted.write(content)
            }
        }
        val manager = RecycleBinManager(storage, MemoryRecycleBinStorage())
        val initialRevision = manager.revision
        val first = verifiedFixture(1)
        val queued = verifiedFixture(2)
        var permissionCurrent = true
        var version = queued
        var providerReads = 0
        val prior = async { manager.addBatchToRecycleBin(listOf(first)) }

        val waiting = try {
            withTimeout(5_000) { holdingWrite.await() }
            // Same dispatcher as transaction. The undispatched call runs to its first
            // suspension while the prior write still owns the mutex.
            async(start = CoroutineStart.UNDISPATCHED) {
                manager.addVerifiedPhoto(
                    queued,
                    isCurrent = { permissionCurrent },
                    visible = { rows ->
                        providerReads++
                        assertEquals(listOf(queued), rows)
                        mapOf(queued.mediaIdentityKey() to version)
                    }
                )
            }.also {
                assertFalse(it.isCompleted)
                assertEquals(0, providerReads)
                assertEquals(0, persisted.writes)
                assertEquals(initialRevision, manager.revision)
                if (replaceVersion) version = queued.copy(dateModified = 2L, size = 300L)
                else permissionCurrent = false
            }
        } finally {
            releaseWrite.countDown()
        }

        val committed = withTimeout(5_000) { prior.await() }
        val rejected = withTimeout(5_000) { waiting.await() }
        assertTrue(rejected.stale)
        assertTrue(rejected.added.isEmpty())
        if (replaceVersion) assertEquals(1, providerReads)
        assertEquals(1, persisted.writes)
        assertEquals(committed.revision, manager.revision)
        assertEquals(committed.revision, rejected.revision)
        assertEquals(committed.added, manager.loadRecycleBin())
        assertEquals(listOf(first.uri), committed.added.map { it.uri })
    }

    @Test fun verifiedWriteRechecksPermissionAfterProviderReturns() = runBlocking {
        val storage = MemoryRecycleBinStorage()
        val manager = RecycleBinManager(storage, MemoryRecycleBinStorage())
        val photo = verifiedFixture(1)
        val queried = CompletableDeferred<Unit>()
        val releaseQuery = CompletableDeferred<Unit>()
        val current = java.util.concurrent.atomic.AtomicBoolean(true)
        val before = manager.revision
        val pending = async {
            manager.addVerifiedPhoto(
                photo,
                isCurrent = { current.get() },
                visible = { rows ->
                    assertEquals(listOf(photo), rows)
                    queried.complete(Unit)
                    releaseQuery.await()
                    mapOf(photo.mediaIdentityKey() to photo)
                }
            )
        }
        try {
            withTimeout(5_000) { queried.await() }
            current.set(false)
        } finally {
            releaseQuery.complete(Unit)
        }
        val rejected = withTimeout(5_000) { pending.await() }
        assertTrue(rejected.stale)
        assertTrue(rejected.added.isEmpty())
        assertEquals(before, manager.revision)
        assertEquals(before, rejected.revision)
        assertEquals(0, storage.writes)
        assertNull(storage.content)
        assertTrue(manager.loadRecycleBin().isEmpty())
    }

    @Test fun reverseCallbacksAndRestoreCannotPublishOlderRecycleSnapshots() = runBlocking {
        val storage = MemoryRecycleBinStorage()
        val manager = RecycleBinManager(storage, MemoryRecycleBinStorage())
        val a = verifiedFixture(1)
        val b = verifiedFixture(2)
        val first = manager.addVerifiedPhoto(
            a, isCurrent = { true }, visible = { mapOf(a.mediaIdentityKey() to a) }
        )
        assertFalse(first.stale)
        assertEquals(listOf(a.uri), first.added.map { it.uri })
        assertEquals(first.added, first.records)
        assertEquals(first.revision, manager.revision)
        val second = manager.addBatchToRecycleBin(listOf(b))
        assertEquals(listOf(b.uri), second.added.map { it.uri })
        assertEquals(first.added + second.added, second.records)
        assertTrue(second.revision > first.revision)
        assertEquals(second.revision, manager.revision)
        assertEquals(second.records, manager.loadRecycleBin())

        val delivered = listOf(second, first).filter { it.revision == manager.revision }
        assertEquals(listOf(second), delivered)

        assertEquals(first.added, manager.removeBatchRecords(first.added, emptyList()).restored)
        val restoredRevision = manager.revision
        assertTrue(restoredRevision > second.revision)
        assertEquals(second.added, manager.loadRecycleBin())
        assertTrue(listOf(first, second).none { it.revision == manager.revision })
        val postRestore = manager.addBatchToRecycleBin(listOf(b))
        assertTrue(postRestore.added.isEmpty())
        assertEquals(second.added, postRestore.records)
        assertEquals(restoredRevision, postRestore.revision)
        assertEquals(postRestore.revision, manager.revision)
    }

    @Test fun failedBinWritesDoNotAdvancePublishedRevision() = runBlocking {
        val storage = MemoryRecycleBinStorage()
        val manager = RecycleBinManager(storage, MemoryRecycleBinStorage())
        val initial = manager.addBatchToRecycleBin(listOf(verifiedFixture(1)))
        val b = verifiedFixture(2)
        val before = storage.content
        storage.failWrite = true
        expectFailure {
            manager.addVerifiedPhoto(
                b, isCurrent = { true }, visible = { mapOf(b.mediaIdentityKey() to b) }
            )
        }
        expectFailure { manager.removeBatchRecords(initial.added, emptyList()) }
        assertEquals(initial.revision, manager.revision)
        assertEquals(before, storage.content)
        assertEquals(initial.records, manager.loadRecycleBin())
        assertEquals(1, storage.writes)

        storage.failWrite = false
        val committed = manager.addVerifiedPhoto(
            b, isCurrent = { true }, visible = { mapOf(b.mediaIdentityKey() to b) }
        )
        assertEquals(initial.revision + 1, committed.revision)
        assertEquals(committed.revision, manager.revision)
        assertEquals(initial.records + committed.added, manager.loadRecycleBin())
        assertEquals(2, storage.writes)
    }

    @Test fun partialBatchReceiptOnlyIncludesNewRowsAndKeepsOtherVolumes() = runBlocking {
        val manager = RecycleBinManager(MemoryRecycleBinStorage(), MemoryRecycleBinStorage())
        val preexisting = fixturePhoto(1).copy(
            uri = Uri.parse("content://media/external_primary/images/media/1"),
            volumeName = "external_primary"
        )
        val newPhoto = preexisting.copy(
            uri = Uri.parse("content://media/card/images/media/1"),
            volumeName = "card"
        )
        manager.addToRecycleBin(preexisting)

        val addition = manager.addBatchToRecycleBin(listOf(preexisting, newPhoto, newPhoto))

        assertEquals(listOf(newPhoto.uri), addition.added.map { it.uri })
        assertEquals(setOf(preexisting.uri, newPhoto.uri), addition.records.map { it.uri }.toSet())
        val undone = manager.removeBatchRecords(addition.added, emptyList())
        assertEquals(listOf(newPhoto.uri), undone.restored.map { it.uri })
        assertEquals(listOf(preexisting.uri), manager.loadRecycleBin().map { it.uri })
    }

    @Test fun invalidatedBeforeClaimDoesNotAccessStorageOrIssueReceipts() = runBlocking {
        val storage = MemoryRecycleBinStorage().apply { failRead = true }
        val manager = RecycleBinManager(storage, MemoryRecycleBinStorage())
        val observedGeneration = 1
        val currentGeneration = 2

        val addition = manager.addBatchToRecycleBin(listOf(fixturePhoto(1))) {
            currentGeneration == observedGeneration
        }

        assertTrue(addition.stale)
        assertTrue(addition.added.isEmpty())
        assertEquals(0, storage.writes)
        assertNull(storage.content)
    }

    @Test fun invalidationCompletesWhileClaimedWriteIsBlockedAndOnlyNewRowsCanBeUndone() = runBlocking {
        val existing = fixturePhoto(1)
        val newlySelected = fixturePhoto(2)
        val seed = MemoryRecycleBinStorage()
        RecycleBinManager(seed, MemoryRecycleBinStorage()).addToRecycleBin(existing)
        val legacy = org.json.JSONArray(seed.content).apply { getJSONObject(0).remove("deletedAt") }
        val stored = MemoryRecycleBinStorage(legacy.toString())
        val writeStarted = CompletableDeferred<Unit>()
        val releaseWrite = CountDownLatch(1)
        val storage = object : RecycleBinStorage {
            override fun read() = stored.read()
            override fun write(content: String) {
                writeStarted.complete(Unit)
                check(releaseWrite.await(10, TimeUnit.SECONDS)) { "Timed out waiting to release storage" }
                stored.write(content)
            }
        }
        val manager = RecycleBinManager(storage, MemoryRecycleBinStorage())
        val generationLock = Any()
        var generation = 1
        val observedGeneration = generation
        val submit = async {
            manager.addBatchToRecycleBin(listOf(existing, newlySelected, newlySelected)) {
                synchronized(generationLock) { generation == observedGeneration }
            }
        }

        try {
            withTimeout(5_000) { writeStarted.await() }
            val invalidate = async(Dispatchers.Default) {
                synchronized(generationLock) { ++generation }
            }
            assertEquals(2, withTimeout(5_000) { invalidate.await() })
            assertFalse(submit.isCompleted)
            assertEquals(0, stored.writes)
        } finally {
            releaseWrite.countDown()
        }

        val addition = submit.await()
        assertFalse(addition.stale)
        assertEquals(1, stored.writes)
        assertEquals(listOf(newlySelected.id), addition.added.map { it.id })
        assertEquals(listOf(existing.id, newlySelected.id), addition.records.map { it.id })
        assertEquals(addition.records, manager.loadRecycleBin())
        assertEquals(addition.added, manager.removeBatchRecords(addition.added, emptyList()).restored)
        assertEquals(listOf(existing.id), manager.loadRecycleBin().map { it.id })
    }

    @Test fun failedClaimedWriteAndUnconfirmedAtomicCommitIssueNoReceipt() = runBlocking {
        val directory = Files.createTempDirectory("tabula-claim-failure").toFile()
        val file = File(directory, "records.json")
        val healthy = RecycleBinManager(AtomicRecycleBinStorage(file), MemoryRecycleBinStorage())
        healthy.addToRecycleBin(fixturePhoto(1))
        val committed = file.readText()
        val partialWrite = AtomicRecycleBinStorage(file, writeBytes = { stream, bytes ->
            stream.write(bytes, 0, bytes.size / 2)
            throw IOException("Injected disk failure during write")
        })
        val unconfirmedCommit = AtomicRecycleBinStorage(file, commit = { _, stream ->
            stream.close()
        })

        for (storage in listOf(partialWrite, unconfirmedCommit)) {
            val manager = RecycleBinManager(storage, MemoryRecycleBinStorage())
            var receipt: RecycleBinManager.BatchAddition? = null
            expectFailure {
                receipt = manager.addBatchToRecycleBin(listOf(fixturePhoto(2))) { true }
            }
            assertNull(receipt)
            assertEquals(committed, file.readText())
            assertEquals(listOf(1L), healthy.loadRecycleBin().map { it.id })
        }
    }

    @Test fun consecutiveBatchesAndDuplicateUndoNeverRemoveNewerEntries() = runBlocking {
        val manager = RecycleBinManager(MemoryRecycleBinStorage(), MemoryRecycleBinStorage())
        val photo = fixturePhoto(1)
        val first = manager.addBatchToRecycleBin(listOf(photo)).added
        val second = manager.addBatchToRecycleBin(listOf(fixturePhoto(2))).added

        assertEquals(first, manager.removeBatchRecords(first, emptyList()).restored)
        assertEquals(second, manager.loadRecycleBin())
        val repeated = manager.removeBatchRecords(first, emptyList())
        assertEquals(1, repeated.alreadyRestored)
        assertTrue(repeated.restored.isEmpty())

        val readded = manager.addBatchToRecycleBin(listOf(photo)).added
        val stale = manager.removeBatchRecords(first, emptyList())
        assertTrue(stale.restored.isEmpty())
        assertEquals(0, stale.alreadyRestored)
        assertEquals(second + readded, manager.loadRecycleBin())
        assertEquals(readded, manager.removeBatchRecords(readded, emptyList()).restored)
    }

    @Test fun failedUndoWriteRetainsEveryRecordAndRetryRestoresOnlyVerifiedRows() = runBlocking {
        val storage = MemoryRecycleBinStorage()
        val manager = RecycleBinManager(storage, MemoryRecycleBinStorage())
        val records = manager.addBatchToRecycleBin((1L..4L).map(::fixturePhoto)).added
        val (restorable, missing, pending, unknown) = records
        manager.beginDeletion(listOf(pending.uri))

        storage.failWrite = true
        expectFailure {
            manager.removeBatchRecords(listOf(restorable, pending), listOf(missing))
        }
        assertEquals(records, manager.loadRecycleBin())

        storage.failWrite = false
        val result = manager.removeBatchRecords(listOf(restorable, pending), listOf(missing))
        assertEquals(listOf(restorable), result.restored)
        assertEquals(listOf(missing), result.missing)
        assertEquals(0, result.alreadyRestored)
        assertEquals(listOf(pending, unknown), manager.loadRecycleBin())
        assertEquals(listOf(pending.uri), manager.pendingDeletionUris())
    }

    @Test fun failedCleanupAcknowledgementRetainsRecordsAndDeletionJournalForRetry() = runBlocking {
        val storage = MemoryRecycleBinStorage()
        val pending = MemoryRecycleBinStorage()
        var failAcknowledgement = true
        val acknowledged = mutableListOf<ImageFile>()
        val manager = RecycleBinManager(storage, pending) { rows ->
            if (failAcknowledgement) throw IOException("Injected cleanup acknowledgement failure")
            acknowledged.addAll(rows)
        }
        val a = fixturePhoto(1)
        val b = fixturePhoto(2)
        manager.addAllToRecycleBin(listOf(a, b))
        val stored = manager.loadRecycleBin()
        manager.beginDeletion(listOf(a.uri))
        expectFailure { manager.finishDeletion(setOf(a.uri)) }
        assertEquals(stored, manager.loadRecycleBin())
        assertEquals(listOf(a.uri), manager.pendingDeletionUris())
        expectFailure { manager.clearRecycleBin() }
        expectFailure { manager.removeAllFromRecycleBin(listOf(b), permanentlyRemoved = true) }
        assertEquals(stored, manager.loadRecycleBin())
        failAcknowledgement = false
        manager.finishDeletion(setOf(a.uri))
        assertEquals(listOf(stored[0]), acknowledged)
        assertEquals(listOf(stored[1]), manager.loadRecycleBin())
        assertTrue(manager.pendingDeletionUris().isEmpty())
        manager.clearRecycleBin()
        assertEquals(stored, acknowledged)
        assertTrue(manager.loadRecycleBin().isEmpty())
    }

    @Test fun missingFileIsEmptyButUnreadableFileDoesNotOverwrite() = runBlocking {
        val storage = MemoryRecycleBinStorage()
        val manager = RecycleBinManager(storage, MemoryRecycleBinStorage())
        assertTrue(manager.loadRecycleBin().isEmpty())
        manager.addToRecycleBin(fixturePhoto(1))
        val old = storage.content
        val writes = storage.writes
        storage.failRead = true
        expectFailure { manager.loadRecycleBin() }
        expectFailure { manager.addToRecycleBin(fixturePhoto(2)) }
        expectFailure { manager.clearRecycleBin() }
        assertEquals(old, storage.content)
        assertEquals(writes, storage.writes)
    }

    @Test fun corruptAndBlankFilesAreFailures() = runBlocking {
        for (raw in listOf("", " ", "{bad", "[{}]")) {
            val storage = MemoryRecycleBinStorage(raw)
            val manager = RecycleBinManager(storage, MemoryRecycleBinStorage())
            expectFailure { manager.removeAllFromRecycleBin(listOf(fixturePhoto(1))) }
            assertEquals(raw, storage.content)
            assertEquals(0, storage.writes)
        }
    }

    @Test fun failedSavePropagatesAndRetainsOldRecords() = runBlocking {
        val storage = MemoryRecycleBinStorage()
        val manager = RecycleBinManager(storage, MemoryRecycleBinStorage())
        manager.addAllToRecycleBin(listOf(fixturePhoto(1), fixturePhoto(2)))
        val old = storage.content
        storage.failWrite = true
        expectFailure { manager.removeFromRecycleBin(fixturePhoto(1)) }
        expectFailure { manager.addToRecycleBin(fixturePhoto(3)) }
        assertEquals(old, storage.content)
    }

    @Test fun realAtomicFileWriteFailurePreservesCommittedFile() = runBlocking {
        val directory = Files.createTempDirectory("tabula-atomic").toFile()
        val file = File(directory, "recycle_bin.json")
        val manager = RecycleBinManager(AtomicRecycleBinStorage(file),
            AtomicRecycleBinStorage(File(directory, "pending.json")))
        manager.addToRecycleBin(fixturePhoto(1))
        val committed = file.readText()
        val failing = RecycleBinManager(
            AtomicRecycleBinStorage(file, writeBytes = { _, _ -> throw IOException("Injected write failure") }),
            AtomicRecycleBinStorage(File(directory, "pending.json"))
        )
        expectFailure { failing.removeFromRecycleBin(fixturePhoto(1)) }
        assertEquals(committed, file.readText())
        assertEquals(listOf(1L), manager.loadRecycleBin().map { it.id })
    }

    @Test fun realDirectoryReadFailureIsNotAnEmptyRecycleBin() = runBlocking {
        val directory = Files.createTempDirectory("tabula-read").toFile()
        val file = File(directory, "recycle_bin.json")
        assertTrue(file.mkdir())
        val manager = RecycleBinManager(AtomicRecycleBinStorage(file),
            AtomicRecycleBinStorage(File(directory, "pending.json")))
        expectFailure { manager.loadRecycleBin() }
        expectFailure { manager.removeFromRecycleBin(fixturePhoto(1)) }
        assertTrue(file.isDirectory)
    }

    @Test fun atomicReadRestoresLegacyBackup() = runBlocking {
        val directory = Files.createTempDirectory("tabula-backup").toFile()
        val file = File(directory, "recycle_bin.json")
        val store = AtomicRecycleBinStorage(file)
        val manager = RecycleBinManager(store, MemoryRecycleBinStorage())
        manager.addToRecycleBin(fixturePhoto(1))
        File(file.path + ".bak").writeText(file.readText())
        file.writeText("truncated")
        assertEquals(listOf(1L), manager.loadRecycleBin().map { it.id })
    }

    @Test fun concurrentUpdatesDoNotLoseItemsAndDuplicatesStayUnique() = runBlocking {
        val manager = RecycleBinManager(MemoryRecycleBinStorage(), MemoryRecycleBinStorage())
        (1L..40L).map { async { manager.addToRecycleBin(fixturePhoto(it)) } }.awaitAll()
        assertEquals((1L..40L).toSet(), manager.loadRecycleBin().map { it.id }.toSet())
        manager.addAllToRecycleBin(listOf(fixturePhoto(1), fixturePhoto(1), fixturePhoto(41)))
        assertEquals(41, manager.getRecycleBinCount())
        (1L..20L).map { async { manager.removeFromRecycleBin(fixturePhoto(it)) } }.awaitAll()
        assertEquals((21L..41L).toSet(), manager.loadRecycleBin().map { it.id }.toSet())
    }

    @Test fun migrationKeepsOrderAndFailsVisiblyIfItCannotSave() = runBlocking {
        val store = MemoryRecycleBinStorage()
        val manager = RecycleBinManager(store, MemoryRecycleBinStorage())
        manager.addAllToRecycleBin(listOf(fixturePhoto(3), fixturePhoto(1)))
        val legacy = org.json.JSONArray(store.content)
        for (i in 0 until legacy.length()) legacy.getJSONObject(i).remove("deletedAt")
        store.content = legacy.toString()
        val old = store.content
        store.failWrite = true
        expectFailure { manager.loadRecycleBin() }
        assertEquals(old, store.content)
        store.failWrite = false
        val migrated = manager.loadRecycleBin()
        assertEquals(listOf(3L, 1L), migrated.map { it.id })
        assertEquals(listOf(1L, 2L), migrated.map { it.deletedAt })
    }

    @Test fun newManagerRestoresPendingJournalAndMergesWithoutLosingIt() = runBlocking {
        // C1-T03-LEGACY-PENDING-ISOLATION：进程重建后遗留 journal 与新删除
        // 请求合并登记——旧条目不得被覆盖丢失（升级兼容隔离语义）。
        // 存储用共享 Memory 实例：合并逻辑与存储无关；AtomicFile 层在 Windows
        // JVM 有双写 rename 伪影（见 atomicReadRestoresLegacyBackup），由 CI
        // Linux 覆盖。进程重建语义由两个管理器实例共享同一存储模拟。
        val record = MemoryRecycleBinStorage()
        val journal = MemoryRecycleBinStorage()
        val manager = RecycleBinManager(record, journal)
        manager.addToRecycleBin(fixturePhoto(1))
        manager.beginDeletion(listOf(fixturePhoto(1).uri))
        val recreated = RecycleBinManager(record, journal)
        assertEquals(listOf(fixturePhoto(1).uri), recreated.pendingDeletionUris())
        recreated.beginDeletion(listOf(fixturePhoto(2).uri))
        assertEquals(
            "合并后旧条目与新条目必须并存",
            listOf(fixturePhoto(1).uri, fixturePhoto(2).uri),
            recreated.pendingDeletionUris()
        )
        assertEquals("合并不得影响回收站记录", listOf(1L), recreated.loadRecycleBin().map { it.id })
    }

    @Test fun failedPartialWriteRollsBackAndSilentCommitFailureIsDetected() = runBlocking {
        val directory = Files.createTempDirectory("tabula-rollback").toFile()
        val file = File(directory, "records.json")
        val healthy = RecycleBinManager(AtomicRecycleBinStorage(file), MemoryRecycleBinStorage())
        healthy.addToRecycleBin(fixturePhoto(1))
        val old = file.readText()
        val partial = RecycleBinManager(AtomicRecycleBinStorage(file, writeBytes = { stream, bytes ->
            stream.write(bytes, 0, bytes.size / 2)
            throw IOException("Injected disk failure during write")
        }), MemoryRecycleBinStorage())
        expectFailure { partial.removeFromRecycleBin(fixturePhoto(1)) }
        assertEquals(old, file.readText())
        val uncommitted = RecycleBinManager(AtomicRecycleBinStorage(file, commit = { _, stream ->
            stream.close() // Simulate AtomicFile logging a failed rename without throwing.
        }), MemoryRecycleBinStorage())
        expectFailure { uncommitted.removeFromRecycleBin(fixturePhoto(1)) }
        assertEquals(old, file.readText())
        assertEquals(listOf(1L), healthy.loadRecycleBin().map { it.id })
    }
}
