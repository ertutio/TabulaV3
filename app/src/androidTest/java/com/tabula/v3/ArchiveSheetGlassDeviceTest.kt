package com.tabula.v3

import android.os.Build
import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.onNodeWithTag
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
        for (enabled in listOf(false, true)) {
            rule.runOnIdle { requested = enabled }
            rule.waitForIdle()
            rule.onNodeWithText("选择相册").assertIsDisplayed()
            rule.onNodeWithTag("archive_album_list").performScrollToIndex(0)
            rule.waitForIdle()
            val label = if (enabled) "on" else "off"
            requireNotNull(ins.uiAutomation.takeScreenshot()).let { screenshot ->
                try { File(out, "$label.png").outputStream().use { screenshot.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                finally { screenshot.recycle() }
            }
            shell("dumpsys gfxinfo ${ctx.packageName} reset")
            repeat(3) {
                rule.onNodeWithTag("archive_album_list").performTouchInput { swipeUp() }
                rule.onNodeWithTag("archive_album_list").performTouchInput { swipeDown() }
            }
            rule.waitForIdle()
            File(out, "$label-framestats.txt").writeText(shell("dumpsys gfxinfo ${ctx.packageName} framestats"))
        }
        File(out, "conditions.txt").writeText("sdk=${Build.VERSION.SDK_INT}\nrequested=off,on\neffectiveOn=${Build.VERSION.SDK_INT >= 35}\nscene=direct-composable-sheet; light; 25 identical album rows; 3 swipe pairs\n")
    }

}
