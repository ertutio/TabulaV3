package com.tabula.v3.data.repository

import android.content.SharedPreferences
import android.net.Uri
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.AppPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AlbumCleanupAcknowledgementFailureTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = AppPreferences.getInstance(context)
    private val bin get() = RecycleBinManager.getInstance(context)
    private val album = "test-ack"
    private val rows = (1L..3L).map { id ->
        ImageFile(id, Uri.parse("content://media/external_primary/images/media/$id"),
            "test-$id.jpg", 1000L + id, 100L, 64, 64, "Synthetic",
            volumeName = "external_primary", relativePath = "Pictures/Synthetic/")
    }

    @Before fun prepare() {
        prefs.clearAllAlbumCleanupState()
        runBlocking { bin.clearRecycleBin() }
    }

    private fun seed(vararg groups: List<ImageFile>) {
        prefs.saveCleanupDirectory(album,
            groups.associate { group -> similarGroupId(group) to group.map { it.mediaIdentityKey() } },
            groups.flatMap { it }.associate { it.mediaIdentityKey() to checkNotNull(it.cleanupMemberProof()) })
    }

    // Model a failed synchronous write that has already changed the in-process
    // map. Only a successful retry updates the independent durable snapshot.
    private var attempts = 0
    private var durable = emptySet<String>()
    private var throwOnCommit: Exception? = null

    private fun withCommitFault(test: suspend (AlbumCleanupEngine) -> Unit) = runBlocking {
        val field = AppPreferences::class.java.getDeclaredField("albumCleanupPrefs").apply { isAccessible = true }
        val backing = field.get(prefs) as SharedPreferences
        val intercepted = object : SharedPreferences by backing {
            override fun edit(): SharedPreferences.Editor {
                val editor = backing.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun commit(): Boolean {
                        throwOnCommit?.let { throw it }
                        check(editor.commit())
                        if (++attempts == 1) return false
                        durable = backing.getStringSet("acknowledged_members_$album", null).orEmpty().toSet()
                        return true
                    }
                }
            }
        }
        field.set(prefs, intercepted)
        try {
            test(AlbumCleanupEngine(context))
        } finally {
            field.set(prefs, backing)
        }
    }

    private suspend fun expectRetryableFailure(read: suspend () -> Unit) {
        val failure = runCatching { read() }.exceptionOrNull()
        assertTrue("Expected retryable persistence failure, got $failure", failure is RecycleBinPersistenceException)
        assertTrue(failure?.cause is IllegalStateException)
        assertEquals(1, attempts)
        assertEquals(setOf(rows.first().mediaIdentityKey()), prefs.getAlbumAcknowledgedCleanupMembers(album))
        assertTrue(durable.isEmpty())
        assertTrue(prefs.getAlbumPermanentlyProcessedGroups(album).isEmpty())
        assertFalse(album in prefs.getCompletedCleanupAlbumIds())
    }

    @Test fun failedResumeKeepsPositionUntilShortenedGroupCanSafelyRestart() = withCommitFault { engine ->
        seed(rows)
        val saved = listOf(similarGroupId(rows))
        engine.saveCheckpoint(album, saved, 1)
        val time = prefs.getAlbumCleanupCheckpointSavedAt(album)
        bin.addToRecycleBin(rows.first())
        val remaining = rows.drop(1)
        expectRetryableFailure { engine.getCheckpointBatch(album, remaining) }
        assertEquals(saved to 1, engine.getCheckpoint(album))
        assertEquals(time, prefs.getAlbumCleanupCheckpointSavedAt(album))

        assertNull(engine.getCheckpointBatch(album, remaining))
        assertEquals(2, attempts)
        assertEquals(setOf(rows.first().mediaIdentityKey()), durable)
        assertNull(engine.getCheckpoint(album))
        assertEquals(remaining, engine.getNextBatch(album, remaining)?.images)
    }

    @Test fun failedConfirmationOutsideSavedGroupDoesNotSkipTheSavedPhoto() = withCommitFault { engine ->
        val current = rows.drop(1)
        seed(rows.take(1), current)
        val saved = listOf(similarGroupId(current))
        engine.saveCheckpoint(album, saved, 1)
        bin.addToRecycleBin(rows.first())
        expectRetryableFailure { engine.getCheckpointBatch(album, current) }
        assertEquals(saved to 1, engine.getCheckpoint(album))
        val (batch, index) = checkNotNull(engine.getCheckpointBatch(album, current))
        assertEquals(2, attempts)
        assertEquals(saved, batch.groupIds)
        assertEquals(rows.last(), batch.images[index])
    }

    @Test fun failedNextBatchCannotCompleteBeforeSuccessfulRetry() = withCommitFault { engine ->
        seed(rows.take(1))
        bin.addToRecycleBin(rows.first())
        expectRetryableFailure { engine.getNextBatch(album, emptyList()) }
        assertFalse(engine.isAlbumCompleted(album))

        assertNull(engine.getNextBatch(album, emptyList()))
        assertEquals(2, attempts)
        assertEquals(setOf(rows.first().mediaIdentityKey()), durable)
        assertTrue(engine.isAlbumCompleted(album))
        assertTrue(album in prefs.getCompletedCleanupAlbumIds())
    }

    @Test fun cancellationAndOtherIllegalStatesAreNotPersistenceFailures() = withCommitFault { engine ->
        seed(rows)
        engine.saveCheckpoint(album, listOf(similarGroupId(rows)), 1)
        bin.addToRecycleBin(rows.first())
        for (error in listOf(CancellationException("cancelled"), IllegalStateException("bug"))) {
            throwOnCommit = error
            val failure = runCatching { engine.getCheckpointBatch(album, rows) }.exceptionOrNull()
            assertEquals(error.javaClass, failure?.javaClass)
            assertEquals(error.message, failure?.message)
        }
    }
}
