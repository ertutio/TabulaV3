package com.tabula.v3

import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.model.Album
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.repository.AlbumCleanupEngine
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.data.repository.RecycleBinStorage
import com.tabula.v3.data.repository.cleanupMemberProof
import com.tabula.v3.data.repository.mediaIdentityKey
import com.tabula.v3.data.repository.similarGroupId
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import com.tabula.v3.ui.screens.DeckScreen
import com.tabula.v3.ui.theme.TabulaTheme
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Rule
import org.junit.Test

/** No MediaStore inserts, real gallery queries or physical recycle-bin storage.
 * The nonexistent volume supplies valid row identities, not decodable images.
 */
class CleanupReadFailureDeviceTest {
    @get:Rule val rule = createComposeRule()

    @Test fun failedFirstLoadCanRetry() = exercise(resume = false)
    @Test fun failedRestorePrefetchAndRefillKeepProgress() = exercise(resume = true)

    private fun exercise(resume: Boolean) {
        val ins = InstrumentationRegistry.getInstrumentation()
        val ctx = ins.targetContext
        check(Build.VERSION.SDK_INT == 35 && ctx.packageName == "com.tabula.v3.glass45.rc1")
        check(ins.context.packageName == "${ctx.packageName}.test")
        val emulator = ParcelFileDescriptor.AutoCloseInputStream(
            ins.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")
        ).bufferedReader().use { it.readText().trim() }
        check(emulator == "1")
        val prefs = AppPreferences.getInstance(ctx)
        check(prefs.currentCleanupAlbumId == null) { "Start outside dedicated cleanup" }
        val engine = AlbumCleanupEngine(ctx)
        val id = "synthetic-${UUID.randomUUID()}"
        val album = Album(id = id, name = id, systemAlbumPath = "Pictures/$id/")
        val rows = (1L..3L).map { index ->
            ImageFile(index, Uri.parse("content://media/$id/images/media/$index"), "row-$index.jpg",
                1000L, 1024L, 600, 600, id, volumeName = id, relativePath = album.systemAlbumPath)
        }
        val groups = if (resume) listOf(rows.take(2), rows.takeLast(1)) else listOf(rows)
        val ids = groups.map { similarGroupId(it) }
        val checkpoint = if (resume) listOf(ids.first()) to 1 else null
        val mounted = mutableStateOf(true)
        val failures = AtomicInteger()
        val permits = AtomicInteger()
        val storage = object : RecycleBinStorage {
            override fun read(): String? {
                if (permits.compareAndSet(1, 0)) return null
                failures.incrementAndGet()
                throw IOException("Injected cleanup read failure")
            }
            override fun write(content: String) = error("No recycle-bin writes expected")
        }
        val retry = "重新载入本组"
        fun expectFailure(count: Int) {
            rule.waitUntil(timeoutMillis = 15_000) {
                failures.get() >= count && rule.onAllNodesWithText(retry).fetchSemanticsNodes().size == 1
            }
            rule.onNodeWithText("无法读取回收站记录，整理进度已保留。").assertExists()
            check(!engine.isAlbumCompleted(id))
        }
        fun retryTo(group: Int, index: Int) {
            val before = failures.get()
            permits.set(1)
            rule.onNodeWithText(retry).performClick()
            // Only the foreground read can succeed. The next prefetch must fail
            // without replacing the live card, resetting its index or raising an error page.
            val expected = groups[group][index]
            rule.waitUntil(timeoutMillis = 15_000) {
                failures.get() > before && engine.getCheckpoint(id) == (listOf(ids[group]) to index) &&
                    rule.runOnIdle {
                        val card = CardLiveBadgeProbe.active?.invoke()
                        card?.photoUri == expected.uri.toString() && card.settled
                    }
            }
            rule.onNodeWithText(retry).assertDoesNotExist()
            check(!engine.isAlbumCompleted(id))
        }
        rule.runOnUiThread {
            check(!CardLiveBadgeProbe.enabled && CardLiveBadgeProbe.active == null)
            CardLiveBadgeProbe.enabled = true
        }
        try {
            RecycleBinManager.overrideForDebugTest(RecycleBinManager(storage, storage))
            prefs.saveCleanupDirectory(
                id, groups.associate { group -> similarGroupId(group) to group.map { it.mediaIdentityKey() } },
                rows.associate { it.mediaIdentityKey() to checkNotNull(it.cleanupMemberProof()) }
            )
            checkpoint?.let { engine.saveCheckpoint(id, it.first, it.second) }
            val savedAt = prefs.getAlbumCleanupCheckpointSavedAt(id)
            rule.setContent {
                if (mounted.value) TabulaTheme(darkTheme = false) {
                    DeckScreen(
                        allImages = rows, batchSize = rows.size, isLoading = false,
                        isAlbumCleanupMode = true, selectedCleanupAlbum = album,
                        albumCleanupEngine = engine, swipeStyle = SwipeStyle.SHUFFLE,
                        enableSwipeHaptics = false, onRemove = { _, _ -> error("unexpected delete") },
                        onNavigateToTrash = {}, onNavigateToSettings = {}
                    )
                }
            }
            expectFailure(1)
            check(engine.getCheckpoint(id) == checkpoint && prefs.getAlbumCleanupCheckpointSavedAt(id) == savedAt)
            check(prefs.getAlbumPermanentlyProcessedGroups(id).isEmpty())
            retryTo(group = 0, index = checkpoint?.second ?: 0)
            check(prefs.getAlbumPermanentlyProcessedGroups(id).isEmpty())
            if (resume) {
                val before = failures.get()
                rule.onNodeWithContentDescription(rows[1].displayName).performTouchInput { swipeLeft() }
                expectFailure(before + 1)
                // Current group really was reviewed. A failed refill may not
                // complete the remaining group or replay the one just finished.
                check(prefs.getAlbumPermanentlyProcessedGroups(id) == setOf(ids.first()))
                check(engine.getCheckpoint(id) == null)
                retryTo(group = 1, index = 0)
                check(prefs.getAlbumPermanentlyProcessedGroups(id) == setOf(ids.first()))
            }
        } finally {
            try {
                rule.runOnUiThread { mounted.value = false }
                rule.waitForIdle()
            } finally {
                RecycleBinManager.overrideForDebugTest(null)
                CardLiveBadgeProbe.enabled = false
                CardLiveBadgeProbe.active = null
                if (prefs.currentCleanupAlbumId == id) engine.exitCleanupMode()
                prefs.resetAlbumCleanupState(id)
            }
        }
    }
}
