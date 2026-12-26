package com.tabula.v3

import android.util.Log
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tabula.v3.data.model.Album
import com.tabula.v3.data.model.AlbumCopyTarget
import com.tabula.v3.ui.components.AlbumSelectionSheet
import com.tabula.v3.ui.components.archiveAlbumKey
import com.tabula.v3.ui.theme.TabulaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArchiveAlbumDisambiguationDeviceTest {
    @get:Rule val rule = createComposeRule()

    @Test fun plainSheetKeepsTargetsReadableAndSelectable() = exercise(glass = false, large = true)

    @Test fun glassSheetKeepsTargetsReadableAndSelectable() = exercise(glass = true, large = true)

    @Test fun plainSheetAtStandardSize() = exercise(glass = false, large = false)

    @Test fun glassSheetAtStandardSize() = exercise(glass = true, large = false)

    private fun exercise(glass: Boolean, large: Boolean) {
        val recent = listOf(
            Album(id = "east", name = "每年春天相机拍摄的城市散步风景东区"),
            Album(id = "west", name = "每年春天相机拍摄的城市散步风景西区")
        )
        val path = "Pictures/同一次拍摄行程的整理目录/东区/旅行"
        val destinations = listOf(
            AlbumCopyTarget("external_primary", path),
            AlbumCopyTarget("external_primary", "Pictures/同一次拍摄行程的整理目录/西区/旅行"),
            AlbumCopyTarget("4648-17ac", path)
        ).map { Album(id = "旅行", name = "旅行", imageCount = 1, copyTarget = it) }
        val unresolved = Album(
            id = "ambiguous",
            name = "旧图集",
            copyTarget = AlbumCopyTarget(null, null, ambiguous = true)
        )
        val albums = recent + destinations + unresolved
        val chosen = mutableListOf<Album>()
        rule.setContent {
            TabulaTheme(darkTheme = false, liquidGlassEnabled = glass) {
                val host = LocalDensity.current
                val width = LocalConfiguration.current.screenWidthDp
                val density = if (large) {
                    Density(host.density * maxOf(1f, width / 320f), 1.8f)
                } else {
                    Density(host.density, 1f)
                }
                CompositionLocalProvider(LocalDensity provides density) {
                    AlbumSelectionSheet(
                        albums = albums,
                        allImages = emptyList(),
                        onAlbumSelected = { chosen.add(it) },
                        onCreateNewAlbum = {},
                        onDismiss = {},
                        recentAlbums = recent
                    )
                }
            }
        }

        scrollToRow(1)
        for (album in recent) {
            val tag = "quick_${album.id}"
            val shortcut = rule.onNodeWithTag(tag)
            shortcut.performScrollTo()
            assertUntruncatedText(tag, album.name)
            shortcut.assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        }
        val details = listOf(
            "内部存储\n$path",
            "内部存储\nPictures/同一次拍摄行程的整理目录/西区/旅行",
            "存储卷 4648-17ac\n$path"
        )
        for ((index, album) in albums.withIndex()) {
            scrollToRow(index + 2)
            val tag = "archive_album_${archiveAlbumKey(album)}"
            assertUntruncatedText(tag, album.name)
            val row = rule.onNodeWithTag(tag).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
            if (album == unresolved) {
                assertUntruncatedText(tag, "多个位置有同名相册，无法确定归档位置")
                row.assertIsNotEnabled()
            } else {
                if (album in destinations) {
                    assertUntruncatedText(tag, details[destinations.indexOf(album)])
                }
                row.performClick()
            }
        }
        rule.runOnIdle { assertEquals(recent + recent + destinations, chosen) }
    }

    private fun scrollToRow(index: Int) {
        rule.onNodeWithTag("archive_album_list")
            .performSemanticsAction(SemanticsActions.ScrollToIndex) { it(index) }
    }

    private fun assertUntruncatedText(tag: String, text: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        rule.onNode(hasText(text) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
            .assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val input = layout.layoutInput
        val end = layout.getLineEnd(layout.lineCount - 1, visibleEnd = true)
        val lineIndices = 0 until layout.lineCount
        val left = lineIndices.minOf(layout::getLineLeft)
        val right = lineIndices.maxOf(layout::getLineRight)
        val dimensions = "tag=$tag text=${text.replace('\n', ' ')} size=${layout.size} " +
            "paragraph=${layout.multiParagraph.width}x${layout.multiParagraph.height} " +
            "constraints=${input.constraints} density=${input.density.density} " +
            "fontScale=${input.density.fontScale} lines=${layout.lineCount} lineBounds=$left..$right " +
            "overflowWidth=${layout.didOverflowWidth} overflowHeight=${layout.didOverflowHeight} " +
            "visibleEnd=$end expectedEnd=${text.length}"
        Log.i("ArchiveAlbumTextLayout", dimensions)
        assertFalse(dimensions, layout.hasVisualOverflow)
        assertEquals(dimensions, text.length, end)
        assertTrue(dimensions, left >= -1f && right <= layout.size.width + 1f)
    }
}
