package com.tabula.v3

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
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

    @Test
    fun realDeckArchiveEvidence() {
        val paired = InstrumentationRegistry.getArguments().getString("archiveMode") == "paired"
        out.mkdirs()
        File(out, "diagnostics.txt").writeText("")
        File(out, "scrolls.txt").writeText("")
        File(out, "conditions.txt").writeText(
            "sdk=${Build.VERSION.SDK_INT}\nmode=${if (paired) "paired" else "probe"}\n" +
                "requested=${if (paired) "off,on" else "off"}\neffectiveOn=${paired && Build.VERSION.SDK_INT >= 35}\n" +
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
        var media: Uri? = null
        try {
            prefs.hasCompletedOnboarding = true
            prefs.hasAcknowledgedDisclaimer = true
            prefs.tagSelectionMode = TagSelectionMode.LIST_POPUP
            prefs.recommendMode = RecommendMode.RANDOM_WALK
            val permission = if (Build.VERSION.SDK_INT >= 33) "android.permission.READ_MEDIA_IMAGES"
                else "android.permission.READ_EXTERNAL_STORAGE"
            shell("pm grant ${context.packageName} $permission")
            media = insertPhoto()
            runBlocking {
                manager.initialize()
                for (index in 1..25) albumIds += manager.createAlbum(albumName(index)).id
            }
            val off = measure("off", false, if (paired) 3 else 1, prefs)
            if (paired) {
                val on = measure("on", true, 3, prefs)
                val changed = off.zip(on).count { (a, b) -> a != b }
                record("title rendering changed pixels=$changed out of ${off.size}/${on.size}")
                check(off.size == on.size && if (Build.VERSION.SDK_INT < 35) changed == 0 else changed > 0) {
                    "Unexpected API ${Build.VERSION.SDK_INT} title surface comparison: $changed"
                }
                prefs.themeMode = ThemeMode.DARK
                ActivityScenario.launch(MainActivity::class.java).use {
                    val window = openSheet("dark-on")
                    screenshot("dark-on", window)
                    val album = visibleRows(window.root).minBy { it.first }
                    tap(bounds(album.second))
                    waitForWindow("archive selection", "已添加到「${albumName(album.first)}」")
                    check(targetWindow(sheetTitle) == null) { "sheet remained open after archive selection" }
                    record("selected ${albumName(album.first)} and observed actual Deck archive confirmation")
                    waitForWindow("undo archive", "撤销").let { undo ->
                        tap(bounds(requireNotNull(find(undo.root, "撤销"))))
                    }
                    waitForWindow("after archive undo", deckHint)
                }
            }
        } finally {
            val restoreInfo = automation.serviceInfo
            restoreInfo.flags = previousFlags
            automation.serviceInfo = restoreInfo
            prefs.themeMode = originalTheme
            prefs.liquidGlassLabEnabled = originalGlass
            prefs.tagSelectionMode = originalTagMode
            prefs.recommendMode = originalRecommend
            prefs.hasCompletedOnboarding = originalOnboarding
            prefs.hasAcknowledgedDisclaimer = originalDisclaimer
            media?.let { runCatching { context.contentResolver.delete(it, null, null) } }
            runBlocking { albumIds.forEach { runCatching { manager.deleteAlbum(it) } } }
        }
    }

    private fun measure(label: String, enabled: Boolean, rounds: Int, prefs: AppPreferences): List<Int> {
        prefs.themeMode = ThemeMode.LIGHT
        prefs.liquidGlassLabEnabled = enabled
        return ActivityScenario.launch(MainActivity::class.java).use {
            var window = openSheet(label)
            val pixels = screenshot(label, window)
            shell("dumpsys gfxinfo ${context.packageName} reset")
            try {
                repeat(rounds) { round ->
                    if (round != 0) {
                        shell("input keyevent KEYCODE_BACK")
                        waitForWindow("$label-$round Deck", deckHint)
                        check(targetWindow(sheetTitle) == null) { "prior archive sheet still visible" }
                        window = openSheet("$label-$round")
                    }
                    val before = visibleRows(window.root).sortedBy { bounds(it.second).centerY() }
                    val first = before.first()
                    val last = before.last()
                    val from = bounds(last.second)
                    val to = bounds(first.second)
                    check(from.centerY() - to.centerY() > 120) { "too little visible list for a real swipe" }
                    record("$label round=$round swipe from=$from to=$to visible=${before.map { it.first }}")
                    shell("input swipe ${from.centerX()} ${from.centerY()} ${from.centerX()} ${to.centerY()} 450")
                    val end = SystemClock.uptimeMillis() + 6_000
                    var after = emptyList<Int>()
                    while (SystemClock.uptimeMillis() < end) {
                        val current = targetWindow(sheetTitle)
                        if (current?.window?.id == window.window.id) {
                            after = visibleRows(current.root).sortedBy { bounds(it.second).centerY() }.map { it.first }
                            if (after.isNotEmpty() && after.first() > first.first) break
                        }
                        SystemClock.sleep(180)
                    }
                    record("$label round=$round after=$after")
                    check(after.isNotEmpty() && after.first() > first.first) {
                        "$label round $round first visible fixture did not advance: ${first.first} -> $after"
                    }
                    File(out, "scrolls.txt").appendText("$label round=$round before=${first.first} after=${after.first()}\n")
                }
            } finally {
                File(out, "$label-framestats.txt").writeText(shell("dumpsys gfxinfo ${context.packageName} framestats"))
            }
            pixels
        }
    }

    private data class AppWindow(val window: AccessibilityWindowInfo, val root: AccessibilityNodeInfo)

    private fun openSheet(stage: String): AppWindow {
        val deck = waitForWindow("$stage Deck", deckHint)
        val bar = Rect().also(deck.window::getBoundsInScreen)
        check(!bar.isEmpty)
        val x = bar.centerX()
        val top = bar.top + (bar.height() * .30).toInt()
        val bottom = bar.top + (bar.height() * .86).toInt()
        shell("input swipe $x $top $x $bottom 400")
        val sheet = waitForWindow("$stage sheet", sheetTitle)
        check(sheet.window.id != deck.window.id) { "archive UI did not open in its modal window" }
        check(visibleRows(sheet.root).size >= 3) { "archive window did not have fixture list rows" }
        record("$stage Deck=${deck.window.id} sheet=${sheet.window.id} owner=${sheet.root.packageName} title=$sheetTitle rows=${visibleRows(sheet.root).map { it.first }}")
        return sheet
    }

    private fun targetWindow(title: String): AppWindow? =
        automation.windows.asSequence().filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (it.isFocused || it.isActive) }
            .mapNotNull { window -> window.root?.let { AppWindow(window, it) } }
            .firstOrNull { it.root.packageName?.toString() == context.packageName &&
                find(it.root, title)?.isVisibleToUser == true }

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

    private fun albumName(index: Int) = "$albumPrefix${index.toString().padStart(2, '0')}"
    private fun bounds(node: AccessibilityNodeInfo): Rect = Rect().also(node::getBoundsInScreen)
    private fun tap(rect: Rect) = shell("input tap ${rect.centerX()} ${rect.centerY()}")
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

    private fun insertPhoto(): Uri {
        val resolver = context.contentResolver
        val photo = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "archive-deck-fixture.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/ArchiveBench/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        try {
            val image = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
            try {
                image.eraseColor(0xff3575a3.toInt())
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
