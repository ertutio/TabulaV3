package com.tabula.v3.data.relay

import android.net.Uri
import com.tabula.v3.data.cleanup.cleanupSelectionIsCurrent
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.mediaIdentityKey
import com.tabula.v3.ui.screens.CleanupCardSession
import kotlinx.coroutines.CancellationException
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
class RelayBatchReviewTest {
    private class Storage : RelayStorage {
        var content: String? = null
        var writes = 0
        override fun read() = content
        override fun write(content: String) {
            writes++
            this.content = content
        }
    }

    private val storage = Storage()
    private val store = ShareRelayStore(storage)
    private val photos = listOf("external_primary", "sd").map { volume ->
        ImageFile(42, Uri.parse("content://media/$volume/images/media/42"), "same.jpg",
            123L, 100L, 20, 30, "Screenshots", volumeName = volume)
    }
    private val confirmed = photos.map { image ->
        RelayMark(image.mediaIdentityKey(), image.uri.toString(), image.displayName, 123,
            RelayMarkState.CONFIRMED)
    }
    private val pending = RelayMark(null, "content://temp/file", "same.jpg", 345,
        RelayMarkState.PENDING_REVIEW)
    private val rows = RelayReviewRules.resolveRows(confirmed, photos)
    private var writes = 0
    private var bin = emptyList<ImageFile>()

    private fun transaction(
        onSave: (List<ImageFile>) -> List<ImageFile> = { it }
    ): RelayRecycleTransaction {
        store.merge(confirmed + pending)
        return RelayRecycleTransaction(
            recycleWrite = {
                writes++
                bin = onSave(it)
            },
            recycleRead = { bin },
            markRemove = { check(store.removeExact(it) is ShareRelayStore.WriteResult.Ok) },
            markRead = store::loadResult
        )
    }

    @Test fun twoVolumesOneBinWriteOneMarkUpdatePendingIsPreserved() = runBlocking {
        val tx = transaction()
        assertEquals(RelayRecycleTransaction.Outcome.Done, tx.executeBatch(rows))
        assertEquals(1, writes)
        assertEquals(2, storage.writes)
        assertEquals(photos, bin)
        assertEquals(listOf(pending), store.load())
    }

    @Test fun ambiguousIdentityOrPendingMarkCannotEnterCards() {
        val mixed = RelayReviewRules.resolveRows(
            confirmed + pending,
            photos + photos.first().copy(displayName = "other.jpg")
        )
        assertEquals(listOf(photos.last()), RelayReviewRules.confirmedRows(mixed).map { it.image })
        assertEquals(2, RelayReviewRules.pendingReviewRows(mixed).size)
    }

    @Test fun ineligibleOrRepeatedRowStopsTheWholeRequest() = runBlocking {
        val tx = transaction()
        val invalid = listOf(
            rows.first(),
            rows.first().copy(mark = pending),
            rows.first().copy(mark = confirmed.last()),
            rows.first().copy(alreadyInRecycleBin = true),
            rows.first().copy(image = null)
        )
        for (row in invalid) assertTrue(tx.executeBatch(rows + row) is RelayRecycleTransaction.Outcome.RecycleFailed)
        assertTrue(tx.executeBatch(emptyList()) is RelayRecycleTransaction.Outcome.RecycleFailed)
        assertEquals(0, writes)
        assertEquals(confirmed + pending, store.load())
    }

    @Test fun noMarksRemovedWhenOnlyOneOfTwoReceiptsIsVisible() = runBlocking {
        val tx = transaction { it.take(1) }
        assertEquals(RelayRecycleTransaction.Outcome.NotPersisted, tx.executeBatch(rows))
        assertEquals(confirmed + pending, store.load())
        assertEquals(1, storage.writes)
    }

    @Test fun noMarksRemovedForDifferentContentWithSameId() = runBlocking {
        val tx = transaction { it.map { row -> row.copy(dateModified = 456) } }
        assertEquals(RelayRecycleTransaction.Outcome.NotPersisted, tx.executeBatch(rows))
        assertEquals(confirmed + pending, store.load())
    }

    @Test fun newerShareBeforeConfirmationCancelsTheEntireMove() = runBlocking {
        val tx = transaction()
        val again = confirmed.first().copy(markedAt = 456)
        store.merge(listOf(again))
        assertEquals(RelayRecycleTransaction.Outcome.SelectionChanged, tx.executeBatch(rows))
        assertEquals(0, writes)
        assertTrue(again in store.load())
    }

    @Test fun newerShareWhileSavingSurvivesBothMoveAndStaleUndo() = runBlocking {
        val again = confirmed.first().copy(markedAt = 456)
        val tx = transaction { photos ->
            store.merge(listOf(again))
            photos
        }
        assertEquals(RelayRecycleTransaction.Outcome.Done, tx.executeBatch(rows))
        RelayReviewController(store).undo(confirmed.first())
        assertEquals(listOf(again, pending), store.load())
    }

    @Test fun unreadableOrChangedMediaIsNotCommitted() = runBlocking {
        val visible = photos.associateBy { it.mediaIdentityKey() }
        assertTrue(cleanupSelectionIsCurrent(photos) { visible })
        assertFalse(cleanupSelectionIsCurrent(photos) { emptyMap() })
        assertFalse(cleanupSelectionIsCurrent(photos) { throw SecurityException() })
        assertFalse(cleanupSelectionIsCurrent(photos) { visible.mapValues { it.value.copy(size = 200) } })
        assertFalse(cleanupSelectionIsCurrent(photos + photos.first()) { visible })
        assertFalse(cleanupSelectionIsCurrent(emptyList()) { visible })
    }

    @Test(expected = CancellationException::class)
    fun cancellationDoesNotReportAStorageFailure() {
        runBlocking { transaction { throw CancellationException() }.executeBatch(rows) }
    }

    @Test fun undoRestoresOriginalSelectionAndJumpsBackAcrossTheEnd() {
        val session = CleanupCardSession(photos)
        val selected = mutableSetOf(photos.first().mediaIdentityKey())
        val toggle: (ImageFile) -> Unit = {
            if (!selected.add(it.mediaIdentityKey())) selected.remove(it.mediaIdentityKey())
        }
        session.change(photos.first(), true, toggle)
        session.navigate(1)
        session.change(photos.last(), false, toggle)
        session.navigate(2)
        assertEquals(setOf("sd|42"), selected)
        session.undo(selected, toggle)
        assertEquals(1, session.index)
        assertTrue(selected.isEmpty())
        session.undo(selected, toggle)
        assertEquals(0, session.index)
        assertEquals(setOf("external_primary|42"), selected)
        assertFalse(session.canUndo)
    }
}
