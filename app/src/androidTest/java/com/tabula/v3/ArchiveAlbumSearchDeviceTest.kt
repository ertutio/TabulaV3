package com.tabula.v3

import android.view.KeyEvent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.model.Album
import com.tabula.v3.data.model.AlbumCopyTarget
import com.tabula.v3.ui.components.AlbumSelectionSheet
import com.tabula.v3.ui.components.archiveAlbumKey
import com.tabula.v3.ui.theme.TabulaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArchiveAlbumSearchDeviceTest {
    @get:Rule val rule = createComposeRule()

    @Test fun standardSheetSearchesLargeCollection() = exercise(glass = false, large = false)

    @SdkSuppress(minSdkVersion = 35)
    @Test fun glassSheetSearchesLargeCollectionAtLargeFont() = exercise(glass = true, large = true)

    private fun exercise(glass: Boolean, large: Boolean) {
        val recent = Album(id = "recent", name = "最近使用的相册")
        val east = Album(
            id = "shared", name = "旅行记忆 2025 Lake",
            copyTarget = AlbumCopyTarget("external_primary", "Pictures/东区/旅行记忆/")
        )
        val west = east.copy(copyTarget = AlbumCopyTarget("other", "Pictures/西区/旅行记忆/"))
        val albums = listOf(recent) + (1..120).map {
            Album(id = "fixture-$it", name = "图集 $it")
        } + listOf(east, west)
        val selected = mutableListOf<Album>()
        var creates = 0
        var dismisses = 0
        rule.setContent {
            TabulaTheme(darkTheme = false, liquidGlassEnabled = glass) {
                var open by remember { mutableStateOf(true) }
                val host = LocalDensity.current
                val width = LocalConfiguration.current.screenWidthDp
                val density = if (large) Density(host.density * maxOf(1f, width / 320f), 1.8f) else host
                CompositionLocalProvider(LocalDensity provides density) {
                    if (open) AlbumSelectionSheet(
                        albums = albums,
                        allImages = emptyList(),
                        onAlbumSelected = { selected.add(it) },
                        onCreateNewAlbum = { creates++ },
                        onDismiss = {
                            dismisses++
                            open = false
                        },
                        recentAlbums = listOf(recent)
                    )
                }
            }
        }

        fun capture(stage: String) {
            val ins = InstrumentationRegistry.getInstrumentation()
            val path = java.io.File(ins.targetContext.getExternalFilesDir(null), "search-$glass-$stage.png")
            val bitmap = requireNotNull(ins.uiAutomation.takeScreenshot())
            path.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
            android.util.Log.i("SearchProbe", "$stage glass=$glass dismisses=$dismisses " +
                listOf("quick_recent", "archive_album_list", "archive_album_search_field").map { tag ->
                    tag to rule.onAllNodesWithTag(tag).fetchSemanticsNodes().map { it.boundsInWindow }
                })
        }
        rule.onNodeWithTag("quick_recent").assertIsDisplayed()
        capture("start")
        val toggle = rule.onNodeWithTag("archive_album_search_toggle")
        val field = rule.onNodeWithTag("archive_album_search_field")
        val list = rule.onNodeWithTag("archive_album_list")
        toggle.performClick()
        field.performTextReplacement("旅行")
        field.performTextReplacement("2025")
        field.performTextReplacement("lAk")
        rule.onNodeWithTag("quick_recent").assertDoesNotExist()
        pressBack()
        field.assertIsDisplayed()
        for (album in listOf(east, west)) {
            val key = archiveAlbumKey(album)
            list.performScrollToKey(key)
            rule.onNodeWithTag("archive_album_$key").assertIsDisplayed().performClick()
        }
        rule.runOnIdle { assertEquals(listOf(east, west), selected) }

        field.performClick().performTextReplacement("没有对应图集")
        pressBack()
        list.performScrollToKey("search_no_matches")
        rule.onNodeWithText("没有匹配的相册").performScrollTo().assertIsDisplayed()
        list.performScrollToKey("create_new")
        rule.onNodeWithText("新建图集").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(1, creates) }

        capture("empty")
        pressBack()
        capture("back")
        field.assertDoesNotExist()
        rule.onNodeWithTag("quick_recent").assertIsDisplayed()
        rule.runOnIdle { assertEquals(0, dismisses) }
        pressBack()
        rule.onNodeWithTag("archive_album_list").assertDoesNotExist()
        rule.runOnIdle { assertEquals(1, dismisses) }
    }

    private fun pressBack() {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        rule.waitForIdle()
    }
}
