package com.tabula.v3

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ContentUris
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.provider.MediaStore
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.preferences.TagSelectionMode
import com.tabula.v3.data.preferences.ThemeMode
import com.tabula.v3.data.repository.AlbumManager
import com.tabula.v3.ui.components.ArchiveSheetListProbe
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class ArchiveSheetRealDeckDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val automation = instrumentation.uiAutomation
    private val out = File(requireNotNull(context.getExternalFilesDir(null)), "archive-glass-evidence")
    private val albumPrefix = "Archive bench "
    private val sheetTitle = "选择相册"
    private val deckHint = "↓ 下滑选择图集"
    private val observeNativeList = Build.VERSION.SDK_INT >= 35

    @Test
    fun realDeckArchiveEvidence() {
        val mode = InstrumentationRegistry.getArguments().getString("archiveMode")
        val undoOnly = mode == "undo"
        val paired = mode == "paired" || undoOnly
        out.mkdirs()
        File(out, "diagnostics.txt").writeText("")
        File(out, "scrolls.txt").writeText("")
        File(out, "conditions.txt").writeText(
            "sdk=${Build.VERSION.SDK_INT}\nmode=${if (paired) "paired" else "probe"}\n" +
                "requested=${if (paired) "off,on" else "off"}\neffectiveOn=${paired && Build.VERSION.SDK_INT >= 35}\n" +
                "windowObservation=${if (Build.VERSION.SDK_INT >= 34) "clearCache" else "resetSameServiceInfo"}\n" +
                "scrollObservation=${if (observeNativeList) "focusedModalLazyListState" else "freshAccessibilityTree"}\n" +
                "scene=real Deck swipe to archive; opaque sheet; light paired frames; 25 fixture albums\n"
        )
        val serviceInfo = automation.serviceInfo
        val previousFlags = serviceInfo.flags
        serviceInfo.flags = previousFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = serviceInfo

        val prefs = AppPreferences(context)
        val originalTheme = prefs.themeMode
        val originalGlass = prefs.liquidGlassLabEnabled
        val originalTagMode = prefs.tagSelectionMode
        val originalRecommend = prefs.recommendMode
        val originalOnboarding = prefs.hasCompletedOnboarding
        val originalDisclaimer = prefs.hasAcknowledgedDisclaimer
        val manager = AlbumManager.getInstance(context)
        val albumIds = mutableListOf<String>()
        val media = mutableListOf<Uri>()
        try {
            instrumentation.runOnMainSync { ArchiveSheetListProbe.enabled = observeNativeList }
            prefs.hasCompletedOnboarding = true
            prefs.hasAcknowledgedDisclaimer = true
            prefs.tagSelectionMode = TagSelectionMode.LIST_POPUP
            prefs.recommendMode = RecommendMode.RANDOM_WALK
            val permission = if (Build.VERSION.SDK_INT >= 33) "android.permission.READ_MEDIA_IMAGES"
                else "android.permission.READ_EXTERNAL_STORAGE"
            shell("pm grant ${context.packageName} $permission")
            phase("media-insert")
            val warmPhoto = insertPhoto().also(media::add)
            runBlocking {
                manager.initialize()
                for (index in 1..25) albumIds += manager.createAlbum(albumName(index)).id
            }
            phase("fixture-ready")
            val off = if (undoOnly) emptyList() else measure("off", false, if (paired) 3 else 1, prefs)
            if (paired) {
                if (!undoOnly) {
                    val on = measure("on", true, 3, prefs)
                    val changed = off.zip(on).count { (a, b) -> a != b }
                    record("title rendering changed pixels=$changed out of ${off.size}/${on.size}")
                    check(off.size == on.size && (Build.VERSION.SDK_INT >= 35 || changed == 0)) {
                        "Unexpected API ${Build.VERSION.SDK_INT} title surface comparison: $changed"
                    }
                }
                prefs.themeMode = ThemeMode.DARK
                prefs.liquidGlassLabEnabled = false
                ActivityScenario.launch(MainActivity::class.java).use {
                    screenshot("dark-off", openSheet("dark-off"))
                    check(readBackdrop()?.sampled != true)
                }
                val coolPhoto = insertPhoto(warm = false).also(media::add)
                prefs.liquidGlassLabEnabled = true
                ActivityScenario.launch(MainActivity::class.java).use {
                    val first = deckPalette("first fixture")
                    val reference = captureDeck("first-deck")
                    var window = openSheet("dark-on")
                    screenshot("dark-on", window)
                    val firstPatch = if (observeNativeList && !undoOnly) readPatch("dark-first", reference) else null
                    reference.recycle()
                    if (firstPatch != null) {
                        check(firstPatch.isWarm() == first)
                        verifyBitmapReuse("dark-first")
                    }
                    else if (!undoOnly) check(readBackdrop()?.sampled != true)
                    shell("input keyevent KEYCODE_BACK")
                    val deck = waitForWindow("switch Deck photo", deckHint)
                    val screen = Rect().also(deck.window::getBoundsInScreen)
                    val x = screen.centerX()
                    val y = screen.centerY()
                    val distance = (screen.width() * .42).toInt()
                    shell("input swipe $x $y ${x - distance} $y 420")
                    if (runCatching { deckPalette("left swipe", !first, 3_000) }.isFailure) {
                        shell("input swipe $x $y ${x + distance} $y 420")
                    }
                    val second = deckPalette("second fixture", !first)
                    val newReference = captureDeck("second-deck")
                    window = openSheet("dark-after-switch")
                    screenshot("dark-after-switch", window)
                    if (firstPatch != null) {
                        val secondPatch = readPatch("dark-second", newReference)
                        check(secondPatch.bounds == firstPatch.bounds && secondPatch.isWarm() == second)
                        verifyBitmapReuse("dark-second")
                    } else if (!undoOnly) check(readBackdrop()?.sampled != true)
                    newReference.recycle()
                    val album = visibleRows(window.root).minBy { it.first }
                    tap(bounds(album.second))
                    waitForWindow("archive selection", "已添加到「${albumName(album.first)}」")
                    check(targetWindow(sheetTitle) == null) { "sheet remained open after archive selection" }
                    phase("archive-undo")
                    val selected = if (second) warmPhoto else coolPhoto
                    val photoId = ContentUris.parseId(selected)
                    val albumId = albumIds[album.first - 1]
                    val action = requireNotNull(manager.getLastPendingArchive()) { "archive was not queued" }
                    check(action.imageId == photoId && action.imageUri == selected.toString() &&
                        action.albumId == albumId) { "archive selected an unexpected photo or album: $action" }
                    record("selected ${albumName(album.first)} and observed actual Deck archive confirmation")
                    waitForWindow("undo archive", "撤销").let { undo ->
                        tap(bounds(requireNotNull(find(undo.root, "撤销"))))
                    }
                    waitForWindow("after archive undo", deckHint)
                    val until = SystemClock.uptimeMillis() + 5_000
                    while (manager.getLastPendingArchive()?.id == action.id) {
                        check(SystemClock.uptimeMillis() < until) { "archive undo did not remove fixture $photoId from $albumId" }
                        SystemClock.sleep(100)
                    }
                    check(deckPalette("undo restored fixture", second) == second)
                    check(runBlocking { manager.getImageIdsForAlbum(albumId).isEmpty() })
                    record("archive queued and undo canceled for media=$photoId album=$albumId")
                }
            }
        } finally {
            instrumentation.runOnMainSync {
                ArchiveSheetListProbe.enabled = false
                ArchiveSheetListProbe.active = null
                ArchiveSheetListProbe.backdrop = null
            }
            val restoreInfo = automation.serviceInfo
            restoreInfo.flags = previousFlags
            automation.serviceInfo = restoreInfo
            prefs.themeMode = originalTheme
            prefs.liquidGlassLabEnabled = originalGlass
            prefs.tagSelectionMode = originalTagMode
            prefs.recommendMode = originalRecommend
            prefs.hasCompletedOnboarding = originalOnboarding
            prefs.hasAcknowledgedDisclaimer = originalDisclaimer
            media.forEach { runCatching { context.contentResolver.delete(it, null, null) } }
            runBlocking { albumIds.forEach { runCatching { manager.deleteAlbum(it) } } }
        }
    }

    private data class Patch(val bounds: androidx.compose.ui.unit.IntRect, val red: Int, val blue: Int) {
        fun isWarm(): Boolean {
            check(abs(red - blue) > 30) { "wrong photo palette: $this" }
            return red > blue
        }
    }

    private fun captureDeck(label: String): Bitmap {
        val bitmap = requireNotNull(automation.takeScreenshot())
        File(out, "$label.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return bitmap
    }

    private fun deckPalette(label: String, expected: Boolean? = null, timeout: Long = 10_000): Boolean {
        val until = SystemClock.uptimeMillis() + timeout
        var previous: Boolean? = null
        do {
            val bitmap = requireNotNull(automation.takeScreenshot())
            val pixel = try { bitmap.getPixel(bitmap.width / 2, bitmap.height / 2) }
            finally { bitmap.recycle() }
            val delta = Color.red(pixel) - Color.blue(pixel)
            val current = (delta > 0).takeIf { abs(delta) > 65 }
            if (current != null && current == previous && (expected == null || current == expected)) return current
            previous = current
            SystemClock.sleep(120)
        } while (SystemClock.uptimeMillis() < until)
        error("$label did not show the expected Deck fixture palette (expected=$expected last=$previous)")
    }

    private fun readBackdrop(): ArchiveSheetListProbe.Backdrop? {
        var reading: ArchiveSheetListProbe.Backdrop? = null
        instrumentation.runOnMainSync { reading = ArchiveSheetListProbe.backdrop?.invoke() }
        return reading
    }

    private fun verifyBitmapReuse(label: String) {
        var preparation: ArchiveSheetListProbe.BitmapPreparation? = null
        instrumentation.runOnMainSync {
            preparation = ArchiveSheetListProbe.active?.bitmapPreparation?.invoke()
        }
        val state = requireNotNull(preparation) { "$label: no modal bitmap preparation" }
        record("$label bitmap preparation=$state")
        val expectedCopies = if (state.config == Bitmap.Config.HARDWARE) 1 else 0
        check(state.ready && state.attempts == 1 && state.hardwareCopies == expectedCopies) {
            "$label: expected one preparation ($expectedCopies hardware copies); got $state"
        }
    }

    private fun readPatch(label: String, deck: Bitmap? = null): Patch {
        val until = SystemClock.uptimeMillis() + 8_000
        var reading = readBackdrop()
        while (reading?.sampled != true && SystemClock.uptimeMillis() < until) {
            SystemClock.sleep(80)
            reading = readBackdrop()
        }
        check(reading?.sampled == true) { "$label: photo patch not painted, last=$reading" }
        val patch = reading.patch
        val source = reading.source
        check(patch.left > source.left && patch.top > source.top &&
            patch.right < source.right && patch.bottom < source.bottom &&
            patch.width > 0 && patch.height > 0) { "$label: sample escaped photo $reading" }
        fun greenDelta(bitmap: Bitmap): Double {
            fun half(from: Int, to: Int): Double = (from until to).map { x ->
                Color.green(bitmap.getPixel(x, patch.top + 3))
            }.average()
            return half(patch.left + patch.width / 8, patch.left + patch.width / 3) -
                half(patch.right - patch.width / 3, patch.right - patch.width / 8)
        }
        val deckDelta = deck?.let(::greenDelta)
        check(deckDelta == null || abs(deckDelta) > 18)
        val visibleBy = SystemClock.uptimeMillis() + 2_000
        var last: Patch? = null
        var lastLandmark: Double? = null
        do {
            val screenshot = requireNotNull(automation.takeScreenshot())
            try {
                val points = buildList {
                    for (y in patch.top + 2 until patch.bottom - 2) {
                        for (x in patch.left + patch.width / 4 until patch.right - patch.width / 4) {
                            add(screenshot.getPixel(x, y))
                        }
                    }
                }
                check(points.isNotEmpty())
                val result = Patch(patch, points.map(Color::red).average().toInt(), points.map(Color::blue).average().toInt())
                val patchDelta = deckDelta?.let { greenDelta(screenshot) }
                last = result
                lastLandmark = patchDelta
                if (readBackdrop() == reading && abs(result.red - result.blue) > 30 &&
                    (deckDelta == null || (patchDelta != null && abs(patchDelta) > 8 && deckDelta * patchDelta > 0))
                ) {
                    if (deckDelta != null) record("$label spatial landmark at $patch: deck=$deckDelta sampled=$patchDelta")
                    save(screenshot, "sample-$label")
                    record("$label source=$source patch=$result pixels=" + points.size)
                    return result
                }
                if (SystemClock.uptimeMillis() >= visibleBy) save(screenshot, "sample-$label-failure")
            } finally {
                screenshot.recycle()
            }
            SystemClock.sleep(80)
        } while (SystemClock.uptimeMillis() <= visibleBy + 80)
        error("$label: sampled pixels did not settle at $patch: $last, deck=$deckDelta sampled=$lastLandmark")
    }

    private fun measure(label: String, enabled: Boolean, rounds: Int, prefs: AppPreferences): List<Int> {
        prefs.themeMode = ThemeMode.LIGHT
        prefs.liquidGlassLabEnabled = enabled
        return ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var deckToken: IBinder? = null
            if (observeNativeList) scenario.onActivity { deckToken = it.window.decorView.windowToken }
            phase("$label Deck")
            var window = openSheet(label)
            phase("$label modal visible")
            var measuredModal: NativeArchiveList? = null
            var firstModal: NativeArchiveList? = null
            val pixels = screenshot(label, window)
            val initialPatch = if (enabled && observeNativeList) {
                readPatch("warm-light").also {
                    check(it.isWarm())
                    verifyBitmapReuse("warm-light")
                }
            } else {
                check(readBackdrop()?.sampled != true)
                null
            }
            phase("$label initial render verified")
            shell("dumpsys gfxinfo ${context.packageName} reset")
            try {
                repeat(rounds) { round ->
                    if (round != 0 && !observeNativeList) {
                        shell("input keyevent KEYCODE_BACK")
                        waitForWindow("$label-$round Deck", deckHint)
                        check(targetWindow(sheetTitle) == null) { "prior archive sheet still visible" }
                        window = openSheet("$label-$round")
                    }
                    val roundWindow = waitForScrollWindow(label, round, window.window.id)
                    val before = roundWindow.rows
                    val first = before.first()
                    val list = roundWindow.scrollable
                    val listBounds = bounds(list)
                    val from = bounds(before[before.lastIndex - 1].second).centerY()
                    // Scroll toward the end without pulling the bottom sheet down at list start.
                    val to = if (observeNativeList) {
                        bounds(before[before.lastIndex - 3].second).centerY()
                    } else bounds(before[1].second).centerY()
                    val x = listBounds.centerX()
                    check(from - to > 120 && listBounds.contains(x, from) && listBounds.contains(x, to)) {
                        "too little visible list for a real swipe"
                    }
                    record("$label round=$round window=${window.window.id} list=$listBounds " +
                        "actions=${list.actionList.map { it.id }} swipe=$x,$from->$x,$to before=${rowPositions(before)}")
                    val nativeBefore = if (observeNativeList) {
                        requireNotNull(awaitNativeList("binding archive window ${window.window.id}") {
                            it.snapshot.windowToken != requireNotNull(deckToken) &&
                                it.snapshot.visibleItems.any { row -> row.key == albumName(first.first) }
                        }) { "archive list did not bind to focused modal ${window.window.id}" }
                    } else null
                    if (nativeBefore != null) record("$label round=$round native before=${nativeBefore.describe()}")
                    if (nativeBefore != null) {
                        val initialModal = firstModal
                        if (initialModal == null) firstModal = nativeBefore
                        else check(nativeBefore.sameModal(initialModal)) { "archive sheet remounted between scrolls" }
                    }
                    touchSwipe(x, from, to) {
                        if (initialPatch != null) {
                            check(readBackdrop()?.sampled != true) {
                                "photo sample remained active during a moving album list"
                            }
                            if (round == rounds - 1) {
                                val frame = requireNotNull(automation.takeScreenshot())
                                val rect = initialPatch.bounds
                                val colors = (rect.left + rect.width / 4 until rect.right - rect.width / 4).map {
                                    val pixel = frame.getPixel(it, rect.top + 3)
                                    Color.red(pixel) - Color.blue(pixel)
                                }
                                val delta = colors.average()
                                save(frame, "$label-during-scroll")
                                record("moving frame sampled area red-blue=$delta")
                                check(abs(delta) < 30) { "previous warm sample remained visible during scroll ($delta)" }
                            }
                        }
                    }
                    val advancedTo = if (nativeBefore != null) {
                        val moved = awaitNativeList("after physical swipe in window ${window.window.id}") {
                            it.sameModal(nativeBefore) && it.hasAdvancedFrom(nativeBefore)
                        }
                        measuredModal = moved
                        record("$label round=$round native after=${moved?.describe()}")
                        moved?.firstAlbum()
                    } else {
                        val moved = observeRows(window.window.id, first.first, 6_000)
                        record("$label round=$round after=${rowPositions(moved)}")
                        moved.firstOrNull()?.first?.takeIf { it > first.first }
                    }
                    if (advancedTo == null) {
                        automation.takeScreenshot()?.let { save(it, "$label-physical-scroll-failure") }
                        error("$label round $round no verified album advance after physical scroll from ${first.first}")
                    }
                    val movement = if (nativeBefore != null) {
                        val after = requireNotNull(measuredModal).snapshot
                        "viewport=${nativeBefore.snapshot.firstIndex}:${nativeBefore.snapshot.firstOffset}" +
                            "->${after.firstIndex}:${after.firstOffset}"
                    } else "firstAlbum=${first.first}->$advancedTo"
                    File(out, "scrolls.txt").appendText("$label round=$round $movement\n")
                    if (initialPatch != null) {
                        check(readPatch("warm-stopped-${round + 1}").isWarm())
                        verifyBitmapReuse("warm-stopped-${round + 1}")
                    }
                }
            } finally {
                val frames = File(out, "$label-framestats.txt")
                if (!frames.isFile) frames.writeText(shell("dumpsys gfxinfo ${context.packageName} framestats"))
            }
            val finalModal = measuredModal
            val sameModal = if (finalModal != null) {
                readNativeList()?.sameModal(finalModal) == true
            } else {
                targetWindow(windowId = window.window.id) != null
            }
            check(sameModal) { "archive modal changed after the measured scroll" }
            if (initialPatch != null) check(readPatch("warm-after-scroll").isWarm())
            save(requireNotNull(automation.takeScreenshot()), "$label-after-scroll")
            pixels
        }
    }

    private data class AppWindow(val window: AccessibilityWindowInfo, val root: AccessibilityNodeInfo)

    private inner class NativeArchiveList(
        val source: ArchiveSheetListProbe.Sheet,
        val snapshot: ArchiveSheetListProbe.Snapshot
    ) {
        fun firstAlbum(): Int? = snapshot.visibleItems.sortedBy { it.index }.firstNotNullOfOrNull {
            it.key.takeIf { key -> key.startsWith(albumPrefix) }?.removePrefix(albumPrefix)?.toIntOrNull()
        }

        fun sameModal(other: NativeArchiveList): Boolean =
            source === other.source && snapshot.windowToken == other.snapshot.windowToken

        fun hasAdvancedFrom(before: NativeArchiveList): Boolean {
            val previous = before.snapshot
            val anchorAdvanced = snapshot.firstIndex > previous.firstIndex ||
                (snapshot.firstIndex == previous.firstIndex && snapshot.firstOffset > previous.firstOffset)
            if (!anchorAdvanced) return false
            return previous.visibleItems.any { old ->
                snapshot.visibleItems.any { current ->
                    current.index == old.index && current.key == old.key && old.offset - current.offset >= 48
                }
            }
        }

        fun describe(): String = "token=${snapshot.windowToken} firstIndex=${snapshot.firstIndex} " +
            "offset=${snapshot.firstOffset} visible=${snapshot.visibleItems}"
    }

    private fun readNativeList(): NativeArchiveList? {
        var result: NativeArchiveList? = null
        instrumentation.runOnMainSync {
            val sheet = ArchiveSheetListProbe.active
            val snapshot = sheet?.snapshot()
            if (sheet != null && snapshot != null) result = NativeArchiveList(sheet, snapshot)
        }
        return result
    }

    private fun awaitNativeList(label: String, matches: (NativeArchiveList) -> Boolean): NativeArchiveList? {
        val end = SystemClock.uptimeMillis() + 6_000
        var last: NativeArchiveList? = null
        while (SystemClock.uptimeMillis() < end) {
            last = readNativeList()
            if (last != null && matches(last)) return last
            SystemClock.sleep(150)
        }
        record("$label timed out; last native observation=${last?.describe()}")
        return null
    }

    private fun openSheet(stage: String): AppWindow {
        val deck = waitForWindow("$stage Deck", deckHint)
        val bar = Rect().also(deck.window::getBoundsInScreen)
        check(!bar.isEmpty)
        val x = bar.centerX()
        val top = bar.top + (bar.height() * .30).toInt()
        val bottom = bar.top + (bar.height() * .86).toInt()
        shell("input swipe $x $top $x $bottom 400")
        var sheet = waitForWindow("$stage sheet", sheetTitle)
        check(sheet.window.id != deck.window.id) { "archive UI did not open in its modal window" }
        val sheetId = sheet.window.id
        val readyBy = SystemClock.uptimeMillis() + 5_000
        while (visibleRows(sheet.root).size < 3 && SystemClock.uptimeMillis() < readyBy) {
            SystemClock.sleep(100)
            targetWindow(windowId = sheetId)?.let { sheet = it }
        }
        check(visibleRows(sheet.root).size >= 3) { "archive window did not have fixture list rows" }
        record("$stage Deck=${deck.window.id} sheet=${sheet.window.id} owner=${sheet.root.packageName} title=$sheetTitle rows=${visibleRows(sheet.root).map { it.first }}")
        return sheet
    }

    private data class ScrollWindow(
        val rows: List<Pair<Int, AccessibilityNodeInfo>>,
        val scrollable: AccessibilityNodeInfo
    )

    private fun waitForScrollWindow(label: String, round: Int, windowId: Int): ScrollWindow {
        val end = SystemClock.uptimeMillis() + 6_000
        var observation = "no matching focused or active window"
        do {
            val current = targetWindow(windowId = windowId) { observation = it }
            if (current != null) {
                val rows = visibleRows(current.root).sortedBy { bounds(it.second).centerY() }
                val list = scrollableList(current.root)
                if (rows.size >= 4 && list != null) return ScrollWindow(rows, list)
                val title = find(current.root, sheetTitle)
                observation = "owner=${current.root.packageName} titlePresent=${title != null} " +
                    "titleVisible=${title?.isVisibleToUser} rows=${rows.size} scrollable=${list != null}"
            }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < end)
        val windows = automation.windows.joinToString { window ->
            "id=${window.id} type=${window.type} active=${window.isActive} focused=${window.isFocused}"
        }
        val failure = "$label round=${round + 1} window=$windowId timeout ($observation) windows=[$windows]"
        record(failure)
        automation.takeScreenshot()?.let { save(it, "$label-round-${round + 1}-window-timeout") }
        error(failure)
    }

    private fun targetWindow(
        title: String? = null,
        windowId: Int? = null,
        onUnavailable: (String) -> Unit = {}
    ): AppWindow? {
        require(title != null || windowId != null)
        // A scrolled Dialog can keep serving cached descendants from its previous viewport.
        if (Build.VERSION.SDK_INT >= 34) {
            automation.clearCache()
        } else {
            // Android 12 clears the client cache when it reapplies these unchanged settings.
            automation.serviceInfo = automation.serviceInfo
        }
        val candidates = automation.windows.filter {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (it.isFocused || it.isActive) &&
                (windowId == null || it.id == windowId)
        }
        for (window in candidates) {
            val root = window.root
            if (root?.packageName?.toString() == context.packageName && root != null &&
                (title == null || find(root, title)?.isVisibleToUser == true)
            ) return AppWindow(window, root)
            onUnavailable(if (root == null) "window present but root missing" else "owner=${root.packageName}")
        }
        if (candidates.isEmpty()) onUnavailable("no matching focused or active window")
        return null
    }

    private fun waitForWindow(stage: String, title: String): AppWindow {
        val end = SystemClock.uptimeMillis() + 25_000
        while (SystemClock.uptimeMillis() < end) {
            targetWindow(title)?.let { return it }
            SystemClock.sleep(180)
        }
        record("$stage timeout title=$title windows=" + automation.windows.joinToString { window ->
            "id=${window.id} type=${window.type} owner=${window.root?.packageName} active=${window.isActive} focused=${window.isFocused}"
        })
        automation.takeScreenshot()?.let { save(it, "failure") }
        error("$stage: no focused/active Tabula window showing $title")
    }

    private fun allNodes(node: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence {
        yield(node)
        for (index in 0 until node.childCount) node.getChild(index)?.let { yieldAll(allNodes(it)) }
    }

    private fun find(root: AccessibilityNodeInfo, label: String) = allNodes(root).firstOrNull {
        it.text?.toString() == label || it.contentDescription?.toString() == label
    }

    private fun visibleRows(root: AccessibilityNodeInfo): List<Pair<Int, AccessibilityNodeInfo>> =
        allNodes(root).mapNotNull { node ->
            val name = node.text?.toString() ?: node.contentDescription?.toString() ?: return@mapNotNull null
            val index = name.takeIf { it.startsWith(albumPrefix) }?.removePrefix(albumPrefix)?.toIntOrNull()
                ?: return@mapNotNull null
            if (!node.isVisibleToUser || bounds(node).isEmpty) null else index to node
        }.distinctBy { it.first }.toList()

    private fun scrollableList(root: AccessibilityNodeInfo) = allNodes(root).firstOrNull { node ->
        node.isVisibleToUser && node.isScrollable && visibleRows(node).size >= 3
    }

    private fun rowPositions(rows: List<Pair<Int, AccessibilityNodeInfo>>) =
        rows.map { (index, node) -> "$index@${bounds(node).top}" }

    private fun observeRows(windowId: Int, previousFirst: Int, timeoutMs: Long): List<Pair<Int, AccessibilityNodeInfo>> {
        val end = SystemClock.uptimeMillis() + timeoutMs
        var rows = emptyList<Pair<Int, AccessibilityNodeInfo>>()
        while (SystemClock.uptimeMillis() < end) {
            val current = targetWindow(windowId = windowId)
            if (current != null) {
                rows = visibleRows(current.root).sortedBy { bounds(it.second).centerY() }
                if (rows.firstOrNull()?.first?.let { it > previousFirst } == true) break
            }
            SystemClock.sleep(150)
        }
        return rows
    }

    private fun touchSwipe(x: Int, fromY: Int, toY: Int, during: () -> Unit) {
        val downTime = SystemClock.uptimeMillis()
        for (step in 0..16) {
            val action = when (step) {
                0 -> MotionEvent.ACTION_DOWN
                16 -> MotionEvent.ACTION_UP
                else -> MotionEvent.ACTION_MOVE
            }
            val y = fromY + (toY - fromY) * step / 16f
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x.toFloat(), y, 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                check(automation.injectInputEvent(event, true)) { "archive touch injection rejected: step=$step y=$y" }
            } finally {
                event.recycle()
            }
            SystemClock.sleep(25)
            if (step == 8) during()
        }
        record("archive touch injection accepted all 17 events")
    }

    private fun albumName(index: Int) = "$albumPrefix${index.toString().padStart(2, '0')}"
    private fun bounds(node: AccessibilityNodeInfo): Rect = Rect().also(node::getBoundsInScreen)
    private fun tap(rect: Rect) = shell("input tap ${rect.centerX()} ${rect.centerY()}")
    private fun phase(label: String) {
        record("phase=$label")
        instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nphase=$label\n") })
    }

    private fun record(line: String) = File(out, "diagnostics.txt").appendText("$line\n")

    private fun screenshot(label: String, window: AppWindow): List<Int> {
        val title = bounds(requireNotNull(find(window.root, sheetTitle)))
        val bitmap = requireNotNull(automation.takeScreenshot())
        check(title.intersect(0, 0, bitmap.width, bitmap.height))
        val colors = IntArray(title.width() * title.height())
        bitmap.getPixels(colors, 0, title.width(), title.left, title.top, title.width(), title.height())
        val tones = colors.map { color -> (color shr 16) and 0xff }
        save(bitmap, label)
        check(abs(tones.max() - tones.min()) >= 90) { "$label: title pixels lack visible light/dark separation" }
        return colors.toList()
    }

    private fun save(bitmap: Bitmap, label: String) {
        try { File(out, "$label.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { bitmap.recycle() }
    }

    private fun insertPhoto(warm: Boolean = true): Uri {
        val resolver = context.contentResolver
        val photo = requireNotNull(resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, if (warm) "archive-deck-warm.jpg" else "archive-deck-cool.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/ArchiveBench/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        try {
            val image = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(image)
                val paint = Paint()
                if (warm) {
                    canvas.drawColor(0xffed2514.toInt())
                    paint.color = 0xffed7b14.toInt()
                    canvas.drawRect(160f, 0f, 320f, 240f, paint)
                    paint.color = 0x20900010
                    for (x in 0 until 320 step 38) canvas.drawRect(x.toFloat(), 0f, x + 12f, 240f, paint)
                } else {
                    canvas.drawColor(0xff147bed.toInt())
                    paint.color = 0xff1420ed.toInt()
                    canvas.drawRect(160f, 0f, 320f, 240f, paint)
                    paint.color = 0x20001090
                    for (y in 0 until 240 step 34) canvas.drawRect(0f, y.toFloat(), 320f, y + 11f, paint)
                }
                requireNotNull(resolver.openOutputStream(photo)).use {
                    check(image.compress(Bitmap.CompressFormat.JPEG, 88, it))
                }
            } finally { image.recycle() }
            check(resolver.update(photo, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null) == 1)
            return photo
        } catch (failure: Exception) {
            runCatching { resolver.delete(photo, null, null) }
            throw failure
        }
    }

    private fun shell(command: String): String = automation.executeShellCommand(command).use { result ->
        FileInputStream(result.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8) }
    }
}
