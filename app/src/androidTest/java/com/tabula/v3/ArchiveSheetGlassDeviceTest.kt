package com.tabula.v3

import android.os.Build
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.SemanticsProperties
import org.junit.Assert.assertTrue
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileInputStream
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tabula.v3.data.model.Album
import com.tabula.v3.ui.components.AlbumSelectionSheet
import com.tabula.v3.ui.theme.TabulaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the actual selection sheet under both theme settings and the production SDK gate. */
@RunWith(AndroidJUnit4::class)
class ArchiveSheetGlassDeviceTest {
    @get:Rule val rule = createComposeRule()

    private fun exercise(dark: Boolean, requested: Boolean) {
        var selected = ""
        val album = Album(id = "fixture", name = "Fixture album")
        rule.setContent {
            TabulaTheme(darkTheme = dark, liquidGlassEnabled = requested && Build.VERSION.SDK_INT >= 35) {
                AlbumSelectionSheet(albums = listOf(album), allImages = emptyList(),
                    onAlbumSelected = { selected = it.id }, onCreateNewAlbum = {}, onDismiss = {})
            }
        }
        rule.onNodeWithText("选择相册").assertIsDisplayed()
        rule.onNodeWithText("新建图集").assertIsDisplayed()
        rule.onNodeWithText("Fixture album").assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        rule.runOnIdle { assertEquals("fixture", selected) }
    }
    @Test fun lightGlassOrSdkFallbackKeepsSelection() = exercise(false, true)
    @Test fun darkGlassOrSdkFallbackKeepsSelection() = exercise(true, true)
    @Test fun lightDisabledKeepsSelection() = exercise(false, false)
    @Test fun darkDisabledKeepsSelection() = exercise(true, false)

    /** Same sheet and fixture in one activity; raw package framestats are retained, never inferred from screenshots. */
    @Test fun pairedSheetScrollEvidence() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val ctx = ins.targetContext
        val out = File(requireNotNull(ctx.getExternalFilesDir(null)), "archive-glass-evidence").apply { mkdirs() }
        var requested by mutableStateOf(false)
        val albums = (1..25).map { Album(id = "$it", name = "Fixture album %02d".format(it)) }
        rule.setContent {
            TabulaTheme(darkTheme = false, liquidGlassEnabled = requested && Build.VERSION.SDK_INT >= 35) {
                AlbumSelectionSheet(albums = albums, allImages = emptyList(),
                    onAlbumSelected = {}, onCreateNewAlbum = {}, onDismiss = {})
            }
        }
        fun shell(command: String): String = ins.uiAutomation.executeShellCommand(command).use { p ->
            FileInputStream(p.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8) }
        }
        fun pixels(label: String, icon: Boolean): List<Float> {
            val node = if (icon) rule.onNodeWithContentDescription("新建", useUnmergedTree = true)
                else rule.onNodeWithText("选择相册")
            node.assertIsDisplayed()
            val image = node.captureToImage().toPixelMap()
            val values = (0 until image.height).flatMap { y ->
                (0 until image.width).map { x -> image[x, y].luminance() }
            }
            assertTrue("$label should contain visible foreground pixels", values.max() - values.min() > 0.12f)
            return values
        }
        val diagnostics = File(out, "diagnostics.txt")
        diagnostics.writeText("")
        fun record(message: String) { diagnostics.appendText("$message\n") }
        fun find(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.text?.toString() == text || node.contentDescription?.toString() == text) return node
            for (i in 0 until node.childCount) find(node.getChild(i), text)?.let { return it }
            return null
        }
        fun focused(stage: String, dismissLauncherAnr: Boolean) {
            var root = ins.uiAutomation.rootInActiveWindow
            if (dismissLauncherAnr && root != null &&
                find(root, "Pixel Launcher isn't responding") != null) {
                record("$stage recognized Pixel Launcher ANR; outside measurement")
                val label = requireNotNull(find(root, "Close app"))
                val button = generateSequence(label) { it.parent }.firstOrNull { it.isClickable }
                check(button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
                android.os.SystemClock.sleep(500)
                root = ins.uiAutomation.rootInActiveWindow
            }
            val owner = root?.packageName?.toString()
            val title = find(root, "选择相册")
            record("$stage owner=$owner titleVisible=${title?.isVisibleToUser} window=${root?.windowId}")
            check(owner == ctx.packageName && title?.isVisibleToUser == true) {
                "$stage target dialog not in active foreground: $owner"
            }
        }
        fun rowBounds(name: String): Rect {
            val root = requireNotNull(ins.uiAutomation.rootInActiveWindow)
            val node = requireNotNull(find(root, name)) { "Missing visible $name" }
            check(node.isVisibleToUser)
            return Rect().also(node::getBoundsInScreen)
        }
        var offTitle: List<Float>? = null
        var offIcon: List<Float>? = null
        val scrollEvidence = StringBuilder()
        for (enabled in listOf(false, true)) {
            rule.runOnIdle { requested = enabled }
            rule.waitForIdle()
            focused("before-${if (enabled) "on" else "off"}", dismissLauncherAnr = true)
            rule.onNodeWithTag("archive_album_list").performScrollToIndex(0)
            rule.waitForIdle()
            rule.onNodeWithText("选择相册").assertIsDisplayed()
            rule.onNodeWithText("Fixture album 01").assertIsDisplayed()
            val label = if (enabled) "on" else "off"
            val titlePixels = pixels("title", icon = false)
            val iconPixels = pixels("add icon", icon = true)
            if (!enabled) { offTitle = titlePixels; offIcon = iconPixels }
            else if (Build.VERSION.SDK_INT < 35) {
                assertEquals("API 31 fallback title pixels changed", offTitle, titlePixels)
                assertEquals("API 31 fallback icon pixels changed", offIcon, iconPixels)
            }
            requireNotNull(ins.uiAutomation.takeScreenshot()).let { screenshot ->
                try { File(out, "$label.png").outputStream().use { screenshot.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                finally { screenshot.recycle() }
            }
            shell("dumpsys gfxinfo ${ctx.packageName} reset")
            try {
            repeat(3) { round ->
                val list = rule.onNodeWithTag("archive_album_list")
                list.performScrollToIndex(0)
                rule.waitForIdle()
                focused("$label-$round-before", dismissLauncherAnr = false)
                val start = rowBounds("Fixture album 06")
                val end = rowBounds("Fixture album 02")
                val before = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
                val x = start.centerX()
                record("$label-$round swipe start=$start end=$end axisBefore=$before")
                shell("input swipe $x ${start.centerY()} $x ${end.centerY()} 500")
                rule.waitForIdle()
                focused("$label-$round-after", dismissLauncherAnr = false)
                val after = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
                record("$label-$round axisAfter=$after")
                assertTrue("$label round $round: scroll did not move: $before -> $after", after > before)
                scrollEvidence.append("$label round=$round before=$before after=$after\n")
                File(out, "scrolls.txt").writeText(scrollEvidence.toString())
            }
            rule.waitForIdle()
            } finally {
                File(out, "$label-framestats.txt").writeText(shell("dumpsys gfxinfo ${ctx.packageName} framestats"))
            }
        }
        File(out, "scrolls.txt").writeText(scrollEvidence.toString())
        File(out, "conditions.txt").writeText("sdk=${Build.VERSION.SDK_INT}\nrequested=off,on\neffectiveOn=${Build.VERSION.SDK_INT >= 35}\nscene=direct-composable-sheet; light; 25 identical album rows; 3 verified upward swipes, reset to top before each\n")
    }

}
