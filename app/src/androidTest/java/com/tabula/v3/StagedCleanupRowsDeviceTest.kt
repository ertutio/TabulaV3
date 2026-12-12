package com.tabula.v3

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.ViewTreeObserver
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tabula.v3.data.cleanup.StagedCleanupRules
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.ui.screens.STAGED_CLEANUP_THUMBNAIL_TEST_TAG_PREFIX
import com.tabula.v3.ui.screens.STAGED_CLEANUP_VIEWPORT_TEST_TAG
import com.tabula.v3.ui.screens.StagedCleanupCandidateContent
import com.tabula.v3.ui.screens.StagedCleanupViewportProbe
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Fixed local JPEGs, no MediaStore rows or OCR. Count composed thumbnails independently of elapsed time. */
@RunWith(AndroidJUnit4::class)
class StagedCleanupRowsDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun sameDay() = measure("same-day", 1_000L)
    @Test fun manyDays() = measure("many-days", 86_400_000L)
    @Test fun unknown() = measure("unknown", 0L)

    private fun measure(distribution: String, spacing: Long) {
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val ctx = compose.activity
        val root = File(ctx.cacheDir, "staged-$distribution-${System.nanoTime()}").apply { check(mkdirs()) }
        val photos = fixtures(root, spacing)
        val selection = StagedCleanupRules.select(
            photos, listOf(requireNotNull(StagedCleanupRules.stagedSourceKeyOf(photos.first()))),
            nowMillis = 1_750_000_000_000L
        )
        val expected = selection.allCandidateImages.map(::cleanupIdentityKey)
        assertEquals(300, expected.toSet().size)
        if (spacing > 0) assertEquals(if (spacing == 1000L) 1 else 300, selection.oldGroups.size)
        val selected = mutableStateOf(emptySet<String>())
        val thread = HandlerThread("StagedFrames").apply { start() }
        val window = ctx.window
        val scrolling = AtomicBoolean()
        val frames = CopyOnWriteArrayList<Long>()
        val firstDraw = AtomicLong()
        val listener = Window.OnFrameMetricsAvailableListener { _, frame, _ ->
            if (scrolling.get()) frames.add(frame.getMetric(FrameMetrics.TOTAL_DURATION))
        }
        val observer = ViewTreeObserver.OnDrawListener {
            if (firstDraw.get() == 0L && StagedCleanupViewportProbe.active?.snapshot()?.visibleItems?.isNotEmpty() == true) {
                firstDraw.compareAndSet(0L, SystemClock.elapsedRealtimeNanos())
            }
        }
        try {
            compose.runOnUiThread {
                StagedCleanupViewportProbe.enabled = true
                window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
                window.decorView.viewTreeObserver.addOnDrawListener(observer)
            }
            val start = SystemClock.elapsedRealtimeNanos()
            compose.setContent {
                StagedCleanupCandidateContent(
                    selection = selection, selectedIdentityKeys = selected.value, isSaving = false,
                    onToggleImage = { selected.value = selected.value + cleanupIdentityKey(it) },
                    onToggleGroup = { images, add ->
                        selected.value = if (add) images.mapTo(hashSetOf(), ::cleanupIdentityKey) else emptySet()
                    },
                    onSelectAllOld = {}, onClearSelection = {}, onSkip = {}, onRetainSelected = {},
                    onConfirm = {}, onNavigateBack = {}, onChangeSources = {}
                )
            }
            compose.waitUntil(30_000) { firstDraw.get() != 0L }
            val initial = snapshot()
            assertEquals(expected, initial.input.flatMap { it.identities })
            val count = compose.onAllNodes(
                hasContentDescription("row-fixture-", substring = true), useUnmergedTree = true
            ).fetchSemanticsNodes().size
            assertTrue(count in 1..300)
            val firstTag = STAGED_CLEANUP_THUMBNAIL_TEST_TAG_PREFIX + expected.first()
            compose.waitUntil(30_000) {
                compose.onAllNodes(androidx.compose.ui.test.hasTestTag(firstTag), useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            val firstLoaded = SystemClock.elapsedRealtimeNanos()
            if (spacing > 0) {
                val size = selection.oldGroups.first().images.size
                compose.onAllNodesWithText("$size 张 · 全选这天")[0].performClick()
                compose.runOnIdle { assertEquals(expected.take(size).toSet(), selected.value) }
                compose.onNodeWithText("$size 张 · 取消这天").performClick()
            }
            compose.runOnIdle { assertTrue(selected.value.isEmpty()) }
            val bounds = compose.onNodeWithTag(STAGED_CLEANUP_VIEWPORT_TEST_TAG).fetchSemanticsNode().boundsInWindow
            val x = bounds.center.x.toInt()
            val y = bounds.center.y.toInt()
            val dy = (bounds.height * .32f).toInt()
            scrolling.set(true)
            repeat(2) {
                PartialSelectionUi.shell("input swipe $x ${y+dy} $x ${y-dy} 680")
                compose.waitForIdle()
            }
            scrolling.set(false)
            val after = snapshot()
            assertTrue("the real list must move", after.firstVisibleIndex > 0 || after.firstVisibleOffset > 0)
            val result = JSONObject()
                .put("case", distribution).put("images", expected.size).put("initialComposed", count)
                .put("firstDrawMs", (firstDraw.get() - start) / 1_000_000)
                .put("firstLoadedObservedMs", (firstLoaded - start) / 1_000_000)
                .put("listItems", initial.measuredItemCount).put("visibleItems", initial.visibleItems.size)
                .put("afterIndex", after.firstVisibleIndex).put("afterOffset", after.firstVisibleOffset)
                .put("scrollTotalNs", JSONArray(frames))
            Log.i("StagedRows", result.toString())
            assertTrue("composition should scale with the viewport, not the day",
                count <= (initial.visibleItems.size + 2) * 3)
            assertTrue(initial.input.all { it.identities.size <= 3 })
            val last = selection.allCandidateImages.last()
            compose.runOnIdle {
                val page = requireNotNull(StagedCleanupViewportProbe.active)
                val slot = after.input.single { expected.last() in it.identities }
                checkNotNull(page.scrollTo(expected.last(), slot))
            }
            compose.onNodeWithContentDescription(last.displayName).assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(setOf(expected.last()), selected.value) }
        } finally {
            compose.runOnUiThread {
                window.decorView.viewTreeObserver.removeOnDrawListener(observer)
                window.removeOnFrameMetricsAvailableListener(listener)
                StagedCleanupViewportProbe.enabled = false
                StagedCleanupViewportProbe.active = null
            }
            thread.quitSafely()
            root.deleteRecursively()
        }
    }

    private fun snapshot() = compose.runOnIdle {
        requireNotNull(StagedCleanupViewportProbe.active).snapshot().also { state ->
            assertEquals(state.input.size, state.measuredItemCount)
            assertTrue(state.visibleItems.isNotEmpty())
            state.visibleItems.forEach { assertEquals(state.input[it.index].key, it.key) }
        }
    }

    private fun fixtures(root: File, spacing: Long): List<ImageFile> {
        val bitmap = Bitmap.createBitmap(128, 96, Bitmap.Config.ARGB_8888)
        return try {
            List(300) { i ->
                val file = File(root, "row-fixture-$i.jpg")
                bitmap.eraseColor(Color.rgb(i % 255, i * 11 % 255, i * 7 % 255))
                file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
                ImageFile(i + 1L, Uri.fromFile(file), file.name, 1_700_000_000_000L,
                    file.length(), 128, 96, "Screenshots", volumeName = "external_primary",
                    relativePath = "Pictures/Screenshots/",
                    dateAdded = if (spacing == 0L) 0L else 1_700_000_000_000L - i * spacing)
            }
        } finally {
            bitmap.recycle()
        }
    }
}
