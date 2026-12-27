package com.tabula.v3.data.repository

import android.net.Uri
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.RecommendMode.RANDOM_WALK
import com.tabula.v3.data.preferences.RecommendMode.SIMILAR
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class DeckCheckpointStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val file get() = File(folder.root, "tail.bin")
    @Volatile private var time = 1_700_000_000_000L
    private fun store() = DeckCheckpointStore({ file }, { time })

    private fun row(id: Long, volume: String = "external_primary") = ImageFile(
        id = id,
        uri = Uri.parse("content://media/$volume/images/media/$id"),
        displayName = "private-photo-$id.jpg",
        dateModified = 5000,
        dateAdded = 3000,
        width = 64,
        height = 64,
        size = 123456,
        bucketDisplayName = "private-bucket",
        relativePath = "Pictures/private-folder/",
        volumeName = volume
    )

    @Test
    fun applicationStoreUsesNoBackupAndPersistsOnlyOpaqueVersionAndKey() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val checkpoint = DeckCheckpointStore.get(app)
        assertSame(checkpoint, DeckCheckpointStore.get(app))
        val rows = listOf(row(1))
        val actual = File(app.noBackupFilesDir, "deck-tail.bin")
        try {
            checkpoint.save(RANDOM_WALK, rows)
            assertEquals(rows, DeckCheckpointStore({ actual }).restore(RANDOM_WALK, rows))
            val raw = actual.readBytes().toString(Charsets.ISO_8859_1)
            assertFalse(raw.contains("private-"))
            assertFalse(raw.contains("content://"))
        } finally {
            checkpoint.save(RANDOM_WALK, emptyList())
            assertTrue(checkpoint.restore(RANDOM_WALK, rows).isEmpty())
            assertFalse(actual.exists())
        }
    }

    @Test
    fun reopeningUsesOrderedFreshEligibleRowsOnlyAndNeverConsumesOnRead() = runBlocking {
        val a = row(1)
        val b = row(1, "1234-5678")
        val c = row(2)
        val fresh = a.copy(bucketDisplayName = "new bucket")
        val batch = mutableListOf(b, c, a)
        store().save(SIMILAR, batch)
        batch.clear()
        val reopened = store()
        assertTrue(reopened.restore(RANDOM_WALK, listOf(a, b, c)).isEmpty())
        val result = reopened.restore(SIMILAR, listOf(fresh, b))
        assertEquals(listOf(b, fresh), result)
        assertSame(fresh, result.last())
        assertEquals(listOf(a), reopened.restore(SIMILAR, listOf(a)))
        assertEquals(listOf(b, c, a), reopened.restore(SIMILAR, listOf(a, b, c)))
    }

    @Test
    fun changedUnknownAndAmbiguousRowsAreRejectedOnBothSides() = runBlocking {
        val a = row(1)
        val b = row(2)
        val store = store()
        store.save(RANDOM_WALK, listOf(a, b))
        for (replacement in listOf(
            row(1, "1234-5678"), a.copy(dateAdded = 3001), a.copy(dateModified = 5001),
            a.copy(size = 123457), a.copy(displayName = "renamed.jpg"),
            a.copy(relativePath = "Pictures/elsewhere/"), a.copy(deletedAt = 1),
            a.copy(uri = row(2).uri), a.copy(volumeName = "other")
        )) {
            assertEquals(listOf(b), store.restore(RANDOM_WALK, listOf(replacement, b)))
        }
        assertEquals(listOf(b), store.restore(RANDOM_WALK, listOf(a, a.copy(size = 1), b)))
        store.save(RANDOM_WALK, listOf(a, a, b))
        assertEquals(listOf(b), store.restore(RANDOM_WALK, listOf(a, b)))
        val unknown = listOf(
            row(0), row(3, "external"), row(4, "internal"), row(5).copy(volumeName = null),
            row(6).copy(dateAdded = 0), row(7).copy(dateModified = 0), row(8).copy(size = 0),
            row(9).copy(relativePath = null), row(10).copy(displayName = "unknown"),
            row(11).copy(deletedAt = 99), row(12).copy(uri = row(12, "external").uri)
        )
        store.save(RANDOM_WALK, unknown + b)
        assertEquals(listOf(b), store.restore(RANDOM_WALK, unknown + b))
    }

    @Test
    fun expiryAndClockRollbackFailClosed() = runBlocking {
        val store = store()
        val rows = listOf(row(1))
        val start = time
        store.save(RANDOM_WALK, rows)
        time = start + 7L * 24 * 60 * 60 * 1000 - 1
        assertEquals(rows, store.restore(RANDOM_WALK, rows))
        time++
        assertTrue(store.restore(RANDOM_WALK, rows).isEmpty())
        assertFalse(file.exists())
        time = start
        store.save(RANDOM_WALK, rows)
        time = start - 1
        assertTrue(store.restore(RANDOM_WALK, rows).isEmpty())
    }

    @Test
    fun corruptTruncatedOrOversizedStateFallsBackAndReplacementWorks() = runBlocking {
        val store = store()
        val rows = listOf(row(1))
        store.save(RANDOM_WALK, rows)
        assertEquals(rows, store.restore(RANDOM_WALK, rows))
        val valid = file.readBytes()
        val abandoned = File(file.path + ".new")
        abandoned.writeBytes(valid)
        assertTrue(file.delete())
        assertTrue(store.restore(RANDOM_WALK, rows).isEmpty())
        assertFalse(abandoned.exists())
        for (bad in listOf(
            valid.copyOf(valid.size - 1), valid + 1.toByte(), ByteArray(17000),
            valid.clone().apply { this[20] = (this[20].toInt() xor 1).toByte() }
        )) {
            file.writeBytes(bad)
            assertTrue(store.restore(RANDOM_WALK, rows).isEmpty())
        }
        store.save(RANDOM_WALK, rows)
        assertEquals(rows, store.restore(RANDOM_WALK, rows))
        store.save(RANDOM_WALK, (1L..65L).map { row(it) })
        assertTrue(store.restore(RANDOM_WALK, rows).isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun rapidSaveUndoClearAndFailedReplacementNeverRestorePrecedingTail() = runBlocking {
        val store = store()
        val rows = listOf(row(1), row(2))
        store.save(RANDOM_WALK, rows)
        store.save(RANDOM_WALK, rows.drop(1))
        store.save(RANDOM_WALK, rows)
        assertEquals(rows, store.restore(RANDOM_WALK, rows))
        store.save(RANDOM_WALK, emptyList())
        assertTrue(store.restore(RANDOM_WALK, rows).isEmpty())
        store.save(RANDOM_WALK, rows)
        assertEquals(rows, store.restore(RANDOM_WALK, rows))
        assertTrue(File(file.path + ".new").mkdir())
        store.save(RANDOM_WALK, rows.drop(1))
        assertTrue(store.restore(RANDOM_WALK, rows).isEmpty())
        val reopened = this@DeckCheckpointStoreTest.store()
        assertTrue(reopened.restore(RANDOM_WALK, rows).isEmpty())
        store.save(RANDOM_WALK, rows.take(1))
        assertEquals(rows.take(1), store.restore(RANDOM_WALK, rows))
    }

    @Test
    fun lateReadCannotReviveTailAndCancellingReaderDoesNotCancelSave() = runBlocking {
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val rows = listOf(row(1), row(2))
        val initial = store()
        initial.save(RANDOM_WALK, rows)
        assertEquals(rows, initial.restore(RANDOM_WALK, rows))
        val delayed = DeckCheckpointStore({
            entered.countDown()
            check(proceed.await(10, TimeUnit.SECONDS))
            file
        }, { time })
        val stale = async(start = CoroutineStart.UNDISPATCHED) { delayed.restore(RANDOM_WALK, rows) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            delayed.save(RANDOM_WALK, rows.drop(1))
            val canceled = async(start = CoroutineStart.UNDISPATCHED) { delayed.restore(RANDOM_WALK, rows) }
            canceled.cancel()
        } finally {
            proceed.countDown()
        }
        assertTrue(stale.await().isEmpty())
        assertEquals(rows.drop(1), delayed.restore(RANDOM_WALK, rows))
    }
}
