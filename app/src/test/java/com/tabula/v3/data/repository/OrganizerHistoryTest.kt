package com.tabula.v3.data.repository

import android.net.Uri
import com.tabula.v3.data.model.ImageFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class OrganizerHistoryTest {
    private val uri = Uri.parse("content://media/external_primary/images/media/1")
    private val row = ImageFile(1, uri, "a", 1, 10, 3, 4, "Camera", volumeName = "external_primary")
    private val present = DeletionVerification(emptySet(), setOf(uri), emptySet())

    @Test fun onlyMatchingCurrentReceiptsCanBeRestored() {
        val receipt = row.copy(deletedAt = 1)
        assertEquals(BinHealth.CURRENT, binHealth(receipt, emptySet(), present, row))
        assertEquals(BinHealth.PENDING, binHealth(receipt, setOf(uri), present, row))
        assertEquals(BinHealth.CHANGED, binHealth(receipt, emptySet(), present, row.copy(size = 11)))
        assertEquals(BinHealth.UNKNOWN, binHealth(receipt, emptySet(), present, null))
        assertEquals(BinHealth.MISSING, binHealth(receipt, emptySet(),
            DeletionVerification(setOf(uri), emptySet(), emptySet()), null))
    }

    @Test fun staleHistoryCannotUndoALaterReinsertion() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val bin = RecycleBinManager(context)
        val first = bin.addBatchToRecycleBin(listOf(row)).added
        val second = bin.addBatchToRecycleBin(listOf(row.copy(id = 2,
            uri = Uri.withAppendedPath(Uri.parse("content://media/external_primary/images/media"), "2")))).added
        assertEquals(first, bin.removeBatchRecords(first, emptyList()).restored)
        val new = bin.addBatchToRecycleBin(listOf(row)).added
        assertTrue(bin.removeBatchRecords(first, emptyList()).restored.isEmpty())
        assertEquals(second, bin.removeBatchRecords(second, emptyList()).restored)
        assertEquals(new, bin.readRecycleBinForReview())
        assertTrue(OrganizerHistory.record(context, "归档", "a"))
        assertTrue(OrganizerHistory.read(context).any { it.title == "归档" })
    }
}
