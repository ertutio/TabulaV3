package com.tabula.v3.ui.components

import com.tabula.v3.data.model.Album
import com.tabula.v3.data.model.AlbumCopyTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ArchiveAlbumSearchTest {
    private val first = Album(
        name = "旅行 A12",
        copyTarget = AlbumCopyTarget("external_primary", "Pictures/east/")
    )
    private val otherLocation = first.copy(copyTarget = AlbumCopyTarget("card", "Pictures/west/"))
    private val otherName = Album(name = "旅行 B12", systemAlbumPath = "Pictures/A12")
    private val albums = listOf(first, otherName, otherLocation)

    @Test fun matchesPartialNamesAndPreservesAlbumOrderAndDestinations() {
        assertEquals(albums, filterArchiveAlbums(albums, "旅行"))
        assertEquals(albums, filterArchiveAlbums(albums, "12"))
        assertEquals(listOf(first, otherLocation), filterArchiveAlbums(albums, " a12 "))
    }

    @Test fun editMatchesBothNamesWithoutChangingLocationOrKey() {
        val edited = first.copy(label = "春季 Field 2026")
        val results = listOf(edited, otherName)
        assertSame(edited, filterArchiveAlbums(results, "a12").single())
        assertSame(edited, filterArchiveAlbums(results, " fIeLd ").single())
        assertEquals(archiveAlbumKey(first), archiveAlbumKey(edited))
        assertEquals("内部存储\nPictures/east", archiveAlbumLocation(edited, false).detail)
    }

    @Test fun returnsOriginalListForBlankSearchAndNothingForUnmatchedName() {
        assertSame(albums, filterArchiveAlbums(albums, " "))
        assertEquals(emptyList<Album>(), filterArchiveAlbums(albums, "Pictures"))
    }
}
