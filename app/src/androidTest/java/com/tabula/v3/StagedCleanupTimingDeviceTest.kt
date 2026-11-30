package com.tabula.v3

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.repository.LocalImageRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StagedCleanupTimingDeviceTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val context = instrument.targetContext
    private val preferences = AppPreferences(context)
    private val inserted = mutableListOf<Uri>()

    @Test
    fun timeFirstSourcePickerAndChangedSourceCandidate() {
        val originalOnboarding = preferences.hasCompletedOnboarding
        val originalDisclaimer = preferences.hasAcknowledgedDisclaimer
        val originalMode = preferences.recommendMode
        val originalChoice = preferences.hasStagedCleanupSourceChoice
        val originalKeys = preferences.stagedCleanupSourceKeys
        try {
            preferences.hasCompletedOnboarding = true
            preferences.hasAcknowledgedDisclaimer = true
            preferences.recommendMode = RecommendMode.RANDOM_WALK
            seedLibrary()
            await("exact fixture snapshot and aged candidate photos") {
                val library = runBlocking { LocalImageRepository(context).loadAllData().allImages }
                if (library.map { it.uri }.toSet() == inserted.toSet() &&
                    library.filter { it.uri in inserted.take(2) }.all {
                        it.dateAdded in 1L until (System.currentTimeMillis() - 8 * DAY_MS)
                    }
                ) library.size else null
            }
            repeat(SAMPLE_COUNT) { sample ->
                preferences.hasStagedCleanupSourceChoice = false
                preferences.stagedCleanupSourceKeys = emptySet()
                val activity = instrument.startActivitySync(
                    Intent(context, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                )
                try {
                    measure(sample + 1)
                } finally {
                    instrument.runOnMainSync { activity.finish() }
                    instrument.waitForIdleSync()
                }
            }
        } finally {
            inserted.forEach { context.contentResolver.delete(it, null, null) }
            preferences.hasCompletedOnboarding = originalOnboarding
            preferences.hasAcknowledgedDisclaimer = originalDisclaimer
            preferences.recommendMode = originalMode
            preferences.stagedCleanupSourceKeys = originalKeys
            preferences.hasStagedCleanupSourceChoice = originalChoice
        }
    }

    private fun measure(sample: Int) {
        awaitScreen("gallery ready") {
            it.target("设置", requireEnabled = true) != null && it.any { node ->
                node.label.startsWith("fixture-") && node.label.endsWith(".jpg")
            }
        }
        tap(awaitTarget("设置").bounds)
        val entry = awaitScreen("settings staged-cleanup entry") { nodes ->
            nodes.target("外观") != null && nodes.target("暂存清理") != null
        }.target("暂存清理")!!

        val entryStarted = tap(entry.bounds)
        val initialPicker = awaitScreen("first picker with two fixture sources and enabled confirm") {
            it.target(SOURCE_A_ROW) != null && it.target(SOURCE_B_ROW) != null &&
                it.target("查看 2 个来源的旧图", requireEnabled = true) != null
        }
        val entryElapsed = SystemClock.elapsedRealtimeNanos() - entryStarted
        tap(initialPicker.target("查看 2 个来源的旧图", requireEnabled = true)!!.bounds)

        val previous = awaitScreen("two-source candidates") {
            it.target(PHOTO_A) != null && it.target("换来源") != null
        }
        val changeStarted = tap(previous.target("换来源")!!.bounds)
        val changedPicker = awaitScreen("change-source picker with no sources checked") {
            it.target(SOURCE_B_ROW) != null && it.target("请选择至少一个来源") != null
        }
        val changePickerElapsed = SystemClock.elapsedRealtimeNanos() - changeStarted
        tap(changedPicker.target(SOURCE_B_ROW)!!.bounds)

        val confirm = awaitTarget("查看 1 个来源的旧图", requireEnabled = true)
        val confirmStarted = tap(confirm.bounds)
        val candidate = awaitScreen("only the new source fixture is actionable") {
            it.target(PHOTO_B, requireEnabled = true) != null &&
                it.target(PHOTO_A) == null && it.target("已选中") == null &&
                it.target("本轮 1 个来源 · 点击查看") != null
        }.target(PHOTO_B, requireEnabled = true)!!
        val candidateReady = SystemClock.elapsedRealtimeNanos()
        tap(candidate.bounds)
        awaitScreen("the new source photo becomes selected") { nodes ->
            val photo = nodes.target(PHOTO_B, requireEnabled = true)
            photo != null && nodes.any { node ->
                node.label == "已选中" && photo.bounds.contains(node.bounds)
            }
        }
        instrument.sendStatus(
            2,
            Bundle().apply {
                putString(
                    "staged_cleanup_timing",
                    JSONObject()
                        .put("sample", sample)
                        .put("libraryRows", inserted.size)
                        .put("entryToPickerNs", entryElapsed)
                        .put("changeToPickerNs", changePickerElapsed)
                        .put("confirmToCandidateNs", candidateReady - confirmStarted)
                        .put("scriptedChangeToCandidateNs", candidateReady - changeStarted)
                        .toString()
                )
            }
        )
    }

    private fun seedLibrary() {
        val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        try {
            insertPhoto(bitmap, "Pictures/TabulaPerf/Screenshots/", PHOTO_A, old = true)
            insertPhoto(bitmap, "Pictures/TabulaPerf/Download/", PHOTO_B, old = true)
            repeat(12) { folder ->
                repeat(16) { photo ->
                    insertPhoto(bitmap, "Pictures/TabulaPerf/Album-$folder/", "fixture-$folder-$photo.jpg")
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun insertPhoto(bitmap: Bitmap, path: String, name: String, old: Boolean = false) {
        val resolver = context.contentResolver
        val uri = requireNotNull(resolver.insert(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, path)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        ))
        inserted += uri
        bitmap.eraseColor(name.hashCode() or -0x1000000)
        requireNotNull(resolver.openOutputStream(uri)).use {
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 88, it))
        }
        check(resolver.update(uri, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
            if (old) {
                val oldSeconds = (System.currentTimeMillis() - 10 * DAY_MS) / 1000
                put(MediaStore.MediaColumns.DATE_ADDED, oldSeconds)
                put(MediaStore.MediaColumns.DATE_MODIFIED, oldSeconds)
            }
        }, null, null) == 1)
    }

    private fun awaitTarget(label: String, requireEnabled: Boolean = false) =
        awaitScreen(label) { it.target(label, requireEnabled) != null }
            .target(label, requireEnabled)!!

    private fun List<VisibleNode>.target(label: String, requireEnabled: Boolean = false) =
        firstOrNull { it.label == label && (!requireEnabled || it.enabled) }

    private fun awaitScreen(description: String, ready: (List<VisibleNode>) -> Boolean): List<VisibleNode> {
        var last = emptyList<VisibleNode>()
        return await(description, diagnostic = { last.map { it.label }.take(40).toString() }) {
            last = visibleNodes()
            last.takeIf(ready)
        }
    }

    private fun <T : Any> await(description: String, diagnostic: () -> String = { "" }, probe: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + 30_000
        while (SystemClock.uptimeMillis() < deadline) {
            probe()?.let { return it }
            SystemClock.sleep(16)
        }
        error("Timed out waiting for $description. ${diagnostic()}")
    }

    private data class VisibleNode(val label: String, val bounds: Rect, val enabled: Boolean)

    private fun visibleNodes(): List<VisibleNode> {
        val root = instrument.uiAutomation.rootInActiveWindow ?: return emptyList()
        if (root.packageName?.toString() != context.packageName) return emptyList()
        val visible = mutableListOf<VisibleNode>()
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 24 || !node.isVisibleToUser) return
            val bounds = Rect().also(node::getBoundsInScreen)
            if (!bounds.isEmpty) {
                listOfNotNull(node.text, node.contentDescription).forEach {
                    visible += VisibleNode(it.toString(), bounds, node.isEnabled)
                }
            }
            repeat(node.childCount) { node.getChild(it)?.let { child -> visit(child, depth + 1) } }
        }
        visit(root, 0)
        return visible
    }

    private fun tap(bounds: Rect): Long {
        val input = instrument.uiAutomation
        val down = SystemClock.uptimeMillis()
        val started = SystemClock.elapsedRealtimeNanos()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(
                down, SystemClock.uptimeMillis(), action,
                bounds.exactCenterX(), bounds.exactCenterY(), 0
            )
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                check(input.injectInputEvent(event, true)) { "Unable to tap $bounds" }
            } finally {
                event.recycle()
            }
        }
        return started
    }

    private companion object {
        const val SAMPLE_COUNT = 3
        const val DAY_MS = 24L * 60 * 60 * 1000
        const val PHOTO_A = "tabula-perf-screenshot.jpg"
        const val PHOTO_B = "tabula-perf-download.jpg"
        const val SOURCE_A_ROW = "1 张 · pictures/tabulaperf/screenshots"
        const val SOURCE_B_ROW = "1 张 · pictures/tabulaperf/download"
    }
}
