package com.tabula.v3.data.duplicate

import android.net.Uri
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.mediaIdentityKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class RecycleVisualVersionsTest {
    @Test
    fun excludesBothSelectedPhotosAndUnreadableRowsButKeepsSameIdOnAnotherVolume() = runBlocking {
        val source = photo(5)
        val selected = photo(6)
        val otherVolume = photo(5, "0123-4567")
        val unreadable = photo(7)
        val far = photo(8)
        val reads = mutableListOf<ImageFile>()

        val results = RecycleVisualVersions.find(
            source,
            listOf(source, selected, unreadable, otherVolume, far),
            setOf(source.mediaIdentityKey(), selected.mediaIdentityKey())
        ) {
            reads += it
            when (it) {
                unreadable -> null
                far -> -1L
                else -> 0L
            }
        }
        assertEquals(RecycleVisualVersions.SearchResult(listOf(otherVolume), 2, 1), results)
        assertEquals(setOf(source, otherVolume, unreadable, far), reads.toSet())
    }

    @Test
    fun removedExcludedOrNewlyUnreadableCandidateCannotBeRendered() = runBlocking {
        val source = photo(1)
        val candidate = photo(2)
        val library = listOf(candidate)
        assertEquals(candidate, RecycleVisualVersions.recheck(candidate, source, library, emptySet()) { 0L })
        assertNull(RecycleVisualVersions.recheck(candidate, source, emptyList(), emptySet()) {
            error("a removed row must never be read")
        })
        assertNull(RecycleVisualVersions.recheck(
            candidate, source, library, setOf(candidate.mediaIdentityKey())
        ) { error("an excluded row must never be read") })
        assertNull(RecycleVisualVersions.recheck(candidate, source, library, emptySet()) {
            if (it == source) 0L else null
        })
        assertNull(RecycleVisualVersions.recheck(candidate, source, library, emptySet()) {
            if (it == source) 0L else -1L
        })
    }

    @Test
    fun capsDecodesAndResultsUsingNearestDates() = runBlocking {
        val source = photo(1)
        val near = (2L..49L).map { photo(it) }
        val far = (50L..70L).map { photo(it) }
        val reads = mutableListOf<ImageFile>()

        val results = RecycleVisualVersions.find(source, (near + far).reversed(), emptySet()) {
            reads += it
            if (it == source || it in near.take(4)) 0L else -1L
        }

        assertEquals(listOf(source) + near, reads)
        assertEquals(RecycleVisualVersions.SearchResult(near.take(3), 48, 0), results)
    }

    @Test
    fun distinguishesUnreadableCandidatesFromAnEmptyLibrary() = runBlocking {
        val source = photo(1)
        assertEquals(
            RecycleVisualVersions.SearchResult(emptyList(), 0, 1),
            RecycleVisualVersions.find(source, listOf(photo(2)), emptySet()) {
                if (it == source) 0L else null
            }
        )
        assertEquals(
            RecycleVisualVersions.SearchResult(emptyList(), 0, 0),
            RecycleVisualVersions.find(source, emptyList(), emptySet()) { 0L }
        )
    }

    @Test
    fun cancelledSearchStopsBeforeNextCandidate() = runBlocking {
        val source = photo(1)
        val firstCandidate = photo(2)
        val secondCandidate = photo(3)
        val entered = CompletableDeferred<Unit>()
        val job = launch {
            RecycleVisualVersions.find(source, listOf(firstCandidate, secondCandidate), emptySet()) {
                when (it) {
                    source -> 0L
                    firstCandidate -> {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                    else -> error("cancelled search read the next candidate")
                }
            }
            error("cancelled search produced a result")
        }
        entered.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
    }

    private fun photo(id: Long, volume: String = "external_primary") = ImageFile(
        id = id,
        uri = Uri.parse("content://media/$volume/images/media/$id"),
        displayName = "p$id.jpg",
        dateModified = 1_700_000_000_000L + id,
        size = 100L,
        width = 100,
        height = 60,
        bucketDisplayName = "Camera",
        volumeName = volume
    )
}
