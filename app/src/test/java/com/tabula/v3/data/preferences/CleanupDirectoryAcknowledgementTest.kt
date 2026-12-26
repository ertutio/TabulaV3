package com.tabula.v3.data.preferences

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.cleanupMemberProof
import com.tabula.v3.data.repository.mediaIdentityKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class CleanupDirectoryAcknowledgementTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val albumId = "proof-lock-album"
    private val old = ImageFile(
        id = 42L, uri = Uri.parse("content://media/external_primary/images/media/42"),
        displayName = "synthetic.jpg", dateModified = 1_000L, size = 512L,
        width = 64, height = 64, bucketDisplayName = "Synthetic",
        volumeName = "external_primary", relativePath = "Pictures/Synthetic/", dateAdded = 1_000L
    )

    @Test
    fun rebuildCannotKeepAnAcknowledgementValidatedAgainstThePreviousVersion() {
        val confirmer = AppPreferences(context)
        val rebuilder = AppPreferences(context)
        val field = AppPreferences::class.java.getDeclaredField("albumCleanupPrefs")
            .apply { isAccessible = true }
        val backing = field.get(confirmer) as SharedPreferences
        val beforeAckCommit = CountDownLatch(1)
        val allowAckCommit = CountDownLatch(1)
        val intercepted = object : SharedPreferences by backing {
            override fun edit(): SharedPreferences.Editor {
                val editor = backing.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun commit(): Boolean {
                        beforeAckCommit.countDown()
                        check(allowAckCommit.await(15, TimeUnit.SECONDS)) { "Acknowledgement was not released" }
                        return editor.commit()
                    }
                }
            }
        }
        field.set(confirmer, intercepted)
        field.set(rebuilder, intercepted)

        val replacement = old.copy(size = old.size + 1)
        val key = old.mediaIdentityKey()
        val oldProof = requireNotNull(old.cleanupMemberProof())
        val newProof = requireNotNull(replacement.cleanupMemberProof())
        assertEquals(key, replacement.mediaIdentityKey())
        assertNotEquals(oldProof, newProof)
        confirmer.saveCleanupDirectory(albumId, mapOf("old" to listOf(key)), mapOf(key to oldProof))

        val acknowledge = FutureTask<Unit> { confirmer.acknowledgeCleanupRows(listOf(old)) }
        val rebuild = FutureTask<Unit> {
            rebuilder.saveCleanupDirectory(albumId, mapOf("new" to listOf(key)), mapOf(key to newProof), reset = true)
        }
        thread(isDaemon = true, name = "commit-old-cleanup-proof") { acknowledge.run() }
        try {
            assertTrue("Old proof must be accepted before the race", beforeAckCommit.await(5, TimeUnit.SECONDS))
            val rebuildThread = thread(isDaemon = true, name = "rebuild-cleanup-directory") { rebuild.run() }
            // Before the fix the rebuild can finish while commit is paused. After it,
            // the rebuild waits on the confirmation thread and runs after that commit.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!rebuild.isDone && !rebuildThread.waitingToEnterDirectoryWrite()) {
                check(System.nanoTime() < deadline) {
                    "Rebuild neither completed nor waited for acknowledgement. " +
                        "State=${rebuildThread.state}, stack=${rebuildThread.stackTrace.take(4)}"
                }
                Thread.sleep(1)
            }
        } finally {
            allowAckCommit.countDown()
        }
        acknowledge.get(5, TimeUnit.SECONDS)
        rebuild.get(5, TimeUnit.SECONDS)

        val readback = AppPreferences(context)
        assertEquals(setOf("new"), readback.getAlbumGroupIds(albumId))
        assertEquals(listOf(key), readback.getGroupImageIds(albumId, "new"))
        assertEquals(mapOf(key to newProof), readback.cleanupMemberProofs(albumId))
        assertEquals(emptySet<String>(), readback.getAlbumAcknowledgedCleanupMembers(albumId))
        // Cover the reverse ordering too: a late old proof cannot confirm the new row.
        readback.acknowledgeCleanupRows(listOf(old))
        assertEquals(emptySet<String>(), readback.getAlbumAcknowledgedCleanupMembers(albumId))
        readback.acknowledgeCleanupRows(listOf(replacement))
        assertEquals(setOf(key), readback.getAlbumAcknowledgedCleanupMembers(albumId))
    }

    private fun Thread.waitingToEnterDirectoryWrite(): Boolean {
        if (state != Thread.State.BLOCKED) return false
        val frame = stackTrace.firstOrNull() ?: return false
        return frame.className == AppPreferences::class.java.name &&
            frame.methodName.substringBefore('$') == "saveCleanupDirectory"
    }

    @Test
    fun keyOnlyAcknowledgementStillWorksForAnUnversionedDirectory() {
        val preferences = AppPreferences(context)
        val key = old.mediaIdentityKey()
        preferences.saveCleanupDirectory(albumId, mapOf("legacy" to listOf(key)), emptyMap())

        preferences.acknowledgeCleanupMember(key)

        assertEquals(setOf(key), AppPreferences(context).getAlbumAcknowledgedCleanupMembers(albumId))
    }
}
