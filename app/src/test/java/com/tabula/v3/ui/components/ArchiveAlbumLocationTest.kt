package com.tabula.v3.ui.components

import com.tabula.v3.data.model.Album
import com.tabula.v3.data.model.AlbumCopyTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveAlbumLocationTest {
    @Test
    fun sharedNameShowsExactWriteLocationWithoutUsingCoverVolume() {
        val base = Album(
            id = "旅行",
            name = "旅行",
            systemAlbumPath = "Pictures/封面所在目录/旅行",
            coverVolumeName = "cover-volume"
        )
        val first = base.copy(copyTarget = AlbumCopyTarget("external_primary", "Pictures/西区/旅行/"))
        val second = base.copy(copyTarget = AlbumCopyTarget("external_primary", "Pictures/东区/旅行"))
        val third = first.copy(copyTarget = first.copyTarget?.copy(volumeName = "4648-17ac"))

        assertEquals("内部存储\nPictures/西区/旅行", archiveAlbumLocation(first, sharedName = true).detail)
        assertEquals("内部存储\nPictures/东区/旅行", archiveAlbumLocation(second, sharedName = true).detail)
        assertEquals("存储卷 4648-17ac\nPictures/西区/旅行", archiveAlbumLocation(third, sharedName = true).detail)
        assertEquals(3, listOf(first, second, third).map(::archiveAlbumKey).distinct().size)
    }

    @Test
    fun ambiguousTargetDoesNotAdvertiseAnArbitraryLocation() {
        val album = Album(
            name = "旅行",
            systemAlbumPath = "Pictures/西区/旅行",
            copyTarget = AlbumCopyTarget(null, null, ambiguous = true)
        )
        val location = archiveAlbumLocation(album, sharedName = false)
        assertFalse(location.canSelect)
        assertEquals("多个位置有同名相册，无法确定归档位置", location.detail)
    }

    @Test
    fun legacyPathAndAppAlbumsStillHaveUsableLabels() {
        val album = Album(name = "旅行", systemAlbumPath = "Pictures/Tabula/旅行/")
        assertEquals("Pictures/Tabula/旅行", archiveAlbumLocation(album, sharedName = true).detail)
        assertEquals(null, archiveAlbumLocation(album, sharedName = false).detail)
        val appAlbum = archiveAlbumLocation(album.copy(systemAlbumPath = null), sharedName = true)
        assertEquals("App 图集", appAlbum.detail)
        assertTrue(appAlbum.canSelect)
    }
}
