package com.tabula.v3.ui.screens

import android.net.Uri
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.ui.components.SourceRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AlbumDetailSnapshotTest {
    @Test
    fun newestSnapshotAddsAndEditsRowsWithoutResurrectingUnavailableRows() {
        val viewed = image(1)
        val sameIdOtherVolume = image(1, volume = "1234-ABCD")
        val missing = image(2)
        val moved = image(3)
        assertEquals(
            listOf(viewed, missing, moved, sameIdOtherVolume),
            albumDetailRows("Camera", listOf(viewed, missing, moved, sameIdOtherVolume))
        )

        val added = image(4)
        val edited = viewed.copy(dateModified = 3_000, size = 8_000)
        val refreshed = albumDetailRows(
            "Camera",
            listOf(added, sameIdOtherVolume, edited, moved.copy(bucketDisplayName = "Other"))
        )
        assertEquals(listOf(added, sameIdOtherVolume, edited), refreshed)
        val viewer = requireNotNull(rebaseAlbumDetailViewer(refreshed, viewed, SourceRect()))
        assertEquals(2, viewer.initialIndex)
        assertEquals(edited, viewer.images[viewer.initialIndex])
    }

    @Test
    fun missingOrReusedIdentityClosesViewerWithoutChoosingASameIdRow() {
        val viewed = image(1)
        val sameIdOtherVolume = image(1, volume = "1234-ABCD")
        val reused = viewed.copy(dateAdded = 5_000)
        val source = SourceRect()
        assertNull(rebaseAlbumDetailViewer(listOf(sameIdOtherVolume), viewed, source))
        assertNull(rebaseAlbumDetailViewer(listOf(sameIdOtherVolume, reused), viewed, source))
    }

    @Test
    fun unknownVolumeRequiresTheSameUriRatherThanABareId() {
        val viewed = image(1).copy(volumeName = null)
        val other = image(1, volume = "1234-ABCD").copy(volumeName = null)
        assertNull(rebaseAlbumDetailViewer(listOf(other), viewed, SourceRect()))
        assertEquals(0, rebaseAlbumDetailViewer(listOf(viewed), viewed, SourceRect())?.initialIndex)
    }

    private fun image(id: Long, volume: String = "external_primary") = ImageFile(
        id = id,
        uri = Uri.parse("content://media/$volume/images/media/$id"),
        displayName = "synthetic-$id.jpg",
        dateModified = 2_000,
        dateAdded = 1_000,
        size = 4_000,
        width = 64,
        height = 64,
        bucketDisplayName = "Camera",
        volumeName = volume
    )
}
