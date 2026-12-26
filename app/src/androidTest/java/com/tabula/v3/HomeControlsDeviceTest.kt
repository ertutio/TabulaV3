package com.tabula.v3

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.tabula.v3.ui.components.*
import androidx.compose.material.icons.outlined.Settings
import org.junit.Rule
import org.junit.Test

class HomeControlsDeviceTest {
    @get:Rule val rule = createComposeRule()

    @Test fun largeSettingsSelectionAndBack() {
        var picked by mutableStateOf(false)
        var backs = 0
        rule.setContent {
            CompositionLocalProvider(LocalLiquidGlassEnabled provides true,
                LocalDensity provides Density(LocalDensity.current.density, 1.8f)) {
                Column(Modifier.width(320.dp)) {
                    com.tabula.v3.ui.screens.OptionItem("跟随系统", picked,
                        androidx.compose.ui.graphics.Color.Blue, androidx.compose.ui.graphics.Color.Black) {
                        picked = !picked
                    }
                    RegularTool(androidx.compose.material.icons.Icons.Outlined.Settings, "返回设置",
                        androidx.compose.ui.graphics.Color.Black, true, Modifier) { backs++ }
                }
            }
        }
        rule.onNodeWithText("跟随系统").assertIsNotSelected().performClick().assertIsSelected()
        rule.onNodeWithContentDescription("返回设置").assertWidthIsAtLeast(48.dp).performClick()
        rule.runOnIdle { check(backs == 1) }
    }

    @Test fun narrowLargeTextAndEmptyFallback() {
        var changes = 0
        var settings = 0
        var album by mutableStateOf(false)
        var empty by mutableStateOf(false)
        val recycled = android.graphics.Bitmap.createBitmap(2,2,android.graphics.Bitmap.Config.ARGB_8888)
        recycled.recycle()
        rule.setContent {
            CompositionLocalProvider(LocalLiquidGlassEnabled provides true,
                LocalDensity provides Density(LocalDensity.current.density, 1.8f)) {
                Column(Modifier.width(320.dp)) {
                    TopBar(0, if (empty) 0 else 15, onTrashClick = {}, onSettingsClick = { settings++ },
                        onShareClick = if (empty) null else ({}), shareEnabled = false,
                        onAlbumCleanupClick = if (empty) null else ({}), photo = recycled)
                    ModeToggle(album, { album = it; changes++ })
                }
            }
        }
        rule.onNodeWithText("1/15").assertIsDisplayed()
        rule.onNodeWithContentDescription("分享当前照片").assertIsNotEnabled()
        rule.onNodeWithContentDescription("设置").assertWidthIsAtLeast(48.dp).performClick()
        rule.onNodeWithText("卡片").assertIsSelected().performClick()
        rule.onNodeWithText("图库").assertIsNotSelected().performClick().assertIsSelected()
        rule.onNodeWithText("卡片").performClick().assertIsSelected()
        rule.runOnIdle { check(settings == 1 && changes == 2); empty = true }
        rule.onNodeWithText("1/0").assertDoesNotExist()
        rule.onNodeWithContentDescription("分享当前照片").assertDoesNotExist()
        rule.onNodeWithContentDescription("回收站").assertIsDisplayed()
        rule.onNodeWithContentDescription("设置").assertIsDisplayed()
    }
}
