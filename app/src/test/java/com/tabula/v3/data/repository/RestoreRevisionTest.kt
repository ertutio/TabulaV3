package com.tabula.v3.data.repository

import com.tabula.v3.data.model.ImageFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class RestoreRevisionTest {
    @Test fun revokedWhileReadingBinRetainsTheSelectedRecords() = runBlocking {
        revokeDuringRead(readingPending = false)
    }

    @Test fun revokedWhileReadingPendingJournalRetainsTheSelectedRecords() = runBlocking {
        revokeDuringRead(readingPending = true)
    }

    private suspend fun revokeDuringRead(readingPending: Boolean) {
        val persisted = ReadHookStorage()
        val pending = ReadHookStorage()
        val discarded = mutableListOf<ImageFile>()
        val manager = RecycleBinManager(persisted, pending) { discarded.addAll(it) }
        val records = manager.addBatchToRecycleBin(listOf(fixturePhoto(1), fixturePhoto(2))).added
        val (selected, missing) = records
        val initialRevision = manager.revision
        val initialWrites = persisted.data.writes
        var permissionCurrent = true
        var originalAccessChecked = false
        val current = {
            if (permissionCurrent) originalAccessChecked = true
            permissionCurrent
        }
        val storage = if (readingPending) pending else persisted
        storage.afterRead = { permissionCurrent = false }
        val result = manager.removeBatchRecords(listOf(selected), listOf(missing), isCurrent = current)

        assertTrue(originalAccessChecked)
        assertFalse(permissionCurrent)
        assertTrue(result.stale)
        assertTrue(result.restored.isEmpty())
        assertTrue(result.missing.isEmpty())
        assertTrue(discarded.isEmpty())
        assertEquals(initialRevision, manager.revision)
        assertEquals(initialWrites, persisted.data.writes)
        assertEquals(records, manager.loadRecycleBin())
        // Even if permission later returns, this aborted result cannot publish.
        assertFalse(manager.publishRestoreIfCurrent(result, isCurrent = { true }) {
            error("A stale restore must not reinsert anything")
        })
    }

    @Test fun replacingTheBinReceiptBeforeDeliveryRejectsTheOldReinsertion() = runBlocking {
        val manager = RecycleBinManager(MemoryRecycleBinStorage(), MemoryRecycleBinStorage())
        val photo = fixturePhoto(1)
        val receipt = manager.addBatchToRecycleBin(listOf(photo)).added
        val result = manager.removeBatchRecords(receipt, emptyList(), isCurrent = { true })
        assertEquals(receipt, result.restored)
        assertEquals(manager.revision, result.revision)

        val readded = manager.addBatchToRecycleBin(listOf(photo)).added

        assertTrue(manager.revision > result.revision)
        assertEquals(readded, manager.loadRecycleBin())
        assertFalse(manager.publishRestoreIfCurrent(result, isCurrent = { true }) {
            error("A late restore must not reinsert a photo that is back in the bin")
        })
    }

    @Test fun permissionCanChangeAfterCommitWithoutReinsertingThePhoto() = runBlocking {
        val manager = RecycleBinManager(MemoryRecycleBinStorage(), MemoryRecycleBinStorage())
        val receipt = manager.addBatchToRecycleBin(listOf(fixturePhoto(1))).added
        var permissionCurrent = true
        val current = { permissionCurrent }
        val result = manager.removeBatchRecords(receipt, emptyList(), isCurrent = current)
        assertEquals(receipt, result.restored)
        assertEquals(manager.revision, result.revision)
        assertTrue(manager.loadRecycleBin().isEmpty())

        permissionCurrent = false

        assertFalse(manager.publishRestoreIfCurrent(result, isCurrent = current) {
            error("A now inaccessible photo must not reenter the gallery")
        })
        assertTrue(manager.loadRecycleBin().isEmpty())
    }

    @Test fun duplicateRestoreRequestDoesNotReinsertTheSamePhotoAgain() = runBlocking {
        val manager = RecycleBinManager(MemoryRecycleBinStorage(), MemoryRecycleBinStorage())
        val receipt = manager.addBatchToRecycleBin(listOf(fixturePhoto(1))).added
        val restored = mutableListOf<ImageFile>()
        val result = manager.removeBatchRecords(receipt, emptyList(), isCurrent = { true })
        assertFalse(result.stale)
        assertEquals(manager.revision, result.revision)
        assertTrue(manager.publishRestoreIfCurrent(result, isCurrent = { true }) {
            restored.addAll(result.restored)
        })

        val duplicate = manager.removeBatchRecords(receipt, emptyList(), isCurrent = { true })
        assertEquals(1, duplicate.alreadyRestored)
        assertEquals(result.revision, duplicate.revision)
        manager.publishRestoreIfCurrent(duplicate, isCurrent = { true }) {
            restored.addAll(duplicate.restored)
        }
        assertEquals(receipt, restored)
        assertTrue(manager.loadRecycleBin().isEmpty())
    }

    private class ReadHookStorage(val data: MemoryRecycleBinStorage = MemoryRecycleBinStorage()) :
        RecycleBinStorage by data {
        var afterRead: (() -> Unit)? = null

        override fun read(): String? {
            val result = data.read()
            val callback = afterRead
            afterRead = null
            callback?.invoke()
            return result
        }
    }
}
