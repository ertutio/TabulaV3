package com.tabula.v3

import android.os.Build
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
}
