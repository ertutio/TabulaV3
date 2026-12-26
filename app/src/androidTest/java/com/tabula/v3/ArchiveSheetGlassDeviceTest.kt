package com.tabula.v3

import android.os.Build
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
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

    private fun exercise(dark: Boolean, requested: Boolean, large: Boolean = false) {
        var selected = ""
        val album = Album(id = "fixture", name = "Fixture album")
        rule.setContent {
            TabulaTheme(darkTheme = dark, liquidGlassEnabled = requested && Build.VERSION.SDK_INT >= 35) {
                val current = LocalDensity.current
                val density = if (large) Density(current.density, 1.8f) else current
                CompositionLocalProvider(LocalDensity provides density) {
                    AlbumSelectionSheet(albums = listOf(album), allImages = emptyList(),
                        onAlbumSelected = { selected = it.id }, onCreateNewAlbum = {}, onDismiss = {})
                }
            }
        }
        rule.onNodeWithText("选择相册").assertIsDisplayed()
        rule.onNodeWithText("新建图集").assertIsDisplayed()
        rule.onNodeWithText("Fixture album").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        val layout = mutableListOf<TextLayoutResult>()
        rule.onNodeWithText("选择相册", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
        val title = layout.single()
        val actual = title.layoutInput.density
        check(kotlin.math.abs(actual.fontScale - (if (large) 1.8f else 1f)) < .01f)
        check(!title.hasVisualOverflow && title.lineCount == 1)
        val glyph = title.getBoundingBox(0)
        check(glyph.height / actual.density > if (large) 26f else 12f)
        val registry = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        if (androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("archiveCapture") == "true") {
            rule.waitForIdle()
            java.io.File(registry.targetContext.getExternalFilesDir(null), "font-$dark-$requested-$large.txt")
                .writeText("density=${actual.density} scale=${actual.fontScale} title=${title.size} glyph=$glyph overflow=${title.hasVisualOverflow}")
            android.os.SystemClock.sleep(450)
            val bitmap = requireNotNull(registry.uiAutomation.takeScreenshot())
            try {
                java.io.File(registry.targetContext.getExternalFilesDir(null),
                    "short-$dark-$requested-$large.png").outputStream().use {
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
            } finally { bitmap.recycle() }
        }
        rule.onNodeWithText("Fixture album").performClick()
        rule.runOnIdle { assertEquals("fixture", selected) }
    }
    @Test fun narrowRecentTargetsAndLongList() {
        val recent = listOf(
            Album(id = "a", name = "旅行", systemAlbumPath = "Pictures/West"),
            Album(id = "b", name = "旅行", systemAlbumPath = "Pictures/East"),
            Album(id = "c", name = "山海之间的长名字相册用于窄屏测试")
        )
        val chosen = mutableListOf<String>()
        rule.setContent {
            TabulaTheme(darkTheme = false, liquidGlassEnabled = true) {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density * 1.30f, 1.8f)) {
                    AlbumSelectionSheet(recent + (1..15).map { Album(id = "row$it", name = "Row $it") },
                        emptyList(), { chosen.add(it.id) }, {}, {}, recent)
                }
            }
        }
        val expand = rule.onNodeWithTag("archive_sheet_expand")
        if (Build.VERSION.SDK_INT >= 35) {
            expand.assertIsDisplayed().performClick()
        } else {
            expand.assertDoesNotExist()
        }
        rule.waitForIdle()
        rule.onNodeWithTag("archive_album_list").performSemanticsAction(SemanticsActions.ScrollToIndex) { it(1) }
        for (album in recent) {
            val chip = rule.onNodeWithTag("quick_${album.id}")
            chip.performScrollTo()
            rule.waitForIdle()
            val registry = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            val bitmap = requireNotNull(registry.uiAutomation.takeScreenshot())
            try {
                java.io.File(registry.targetContext.getExternalFilesDir(null), "narrow-${album.id}.png")
                    .outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            } finally { bitmap.recycle() }
            chip.assertIsDisplayed().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
        }
        rule.onNodeWithText("Row 15").let {
            rule.onNodeWithTag("archive_album_list").performSemanticsAction(SemanticsActions.ScrollToIndex) { scroll -> scroll(19) }
            it.assertIsDisplayed().performClick()
        }
        rule.runOnIdle { assertEquals(listOf("a", "b", "c", "row15"), chosen) }
    }

    @Test fun largeTextWithoutPhotoKeepsSelection() = exercise(false, true, large = true)
    @Test fun lightGlassOrSdkFallbackKeepsSelection() = exercise(false, true)
    @Test fun darkGlassOrSdkFallbackKeepsSelection() = exercise(true, true)
    @Test fun lightDisabledKeepsSelection() = exercise(false, false)
    @Test fun darkDisabledKeepsSelection() = exercise(true, false)
}
