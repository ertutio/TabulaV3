package com.tabula.v3.data.album

import com.tabula.v3.data.model.Album
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AlbumGroupingTest {
    private val small = Album(id = "1", name = "Shots", imageCount = 3)
    private val large = (1..30).map { Album(id = "big$it", name = "Big$it", imageCount = 42) }
    private val personal = Album(id = "2", name = "Trips", imageCount = 1,
        systemAlbumPath = "Pictures/Tabula/Trips/")

    @Test fun takingOutAndRestoringKeepsGridOrderAndNeverMovesPersonalAlbums() {
        val list = listOf(personal, small) + large
        val initial = consolidateAlbums(list, false, emptySet())
        assertEquals(listOf(personal) + large, initial.first)
        assertEquals(listOf(small), initial.second)
        val pinned = consolidateAlbums(list, false, setOf("Shots"))
        assertEquals(list, pinned.first)
        assertTrue(pinned.second.isEmpty())
        assertEquals(initial, consolidateAlbums(list, false, emptySet()))
    }

    @Test fun hiddenAlbumsCannotBeRevealedByPinningAndDoNotCountTowardsThreshold() {
        val hidden = small.copy(isHidden = true)
        val list = large + hidden
        assertEquals(large, consolidateAlbums(list, false, setOf("Shots")).first)
        assertEquals(listOf(hidden), consolidateAlbums(list, true, emptySet()).second)
        assertTrue(consolidateAlbums(large.drop(1) + small + personal, false, emptySet()).second.isEmpty())
    }
}
