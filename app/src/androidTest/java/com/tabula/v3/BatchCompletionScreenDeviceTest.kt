package com.tabula.v3

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tabula.v3.ui.components.BatchCompletionScreen
import com.tabula.v3.ui.components.BatchReceipt
import com.tabula.v3.ui.theme.TabulaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BatchCompletionScreenDeviceTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun receiptShowsActualOperationsAndActionsInCompactDarkLayout() {
        val actions = mutableListOf<String>()
        rule.setContent {
            TabulaTheme(darkTheme = true, liquidGlassEnabled = true) {
                val density = Density(LocalDensity.current.density, fontScale = 1.8f)
                CompositionLocalProvider(LocalDensity provides density) {
                    Box(Modifier.width(320.dp).height(240.dp)) {
                        BatchCompletionScreen(
                            totalReviewed = 99,
                            totalMarked = 88,
                            onContinue = { actions.add("continue") },
                            onViewMarked = { actions.add("bin") },
                            receipt = BatchReceipt(
                                reviewed = 4,
                                created = 2,
                                reused = 3,
                                binned = 1,
                                failed = 2,
                                pending = 1,
                                lastFailure = "目标相册暂时不可用"
                            ),
                            onOpenHistory = { actions.add("history") }
                        )
                    }
                }
            }
        }
        for (text in listOf(
            "整理结果待确认",
            "已处理 4 张照片",
            "已归档 5 次",
            "新建副本 2 次 · 复用已有副本 3 次",
            "已移入回收站 1 次",
            "待确认 1 次",
            "失败 2 次",
            "最近一次失败：目标相册暂时不可用"
        )) {
            rule.onNodeWithText(text).performScrollTo().assertIsDisplayed()
        }
        rule.onNodeWithText("已浏览 99 张照片").assertDoesNotExist()
        rule.onNodeWithText("本组整理结果").assertDoesNotExist()
        for (label in listOf("再来一组", "查看标记", "整理历史")) {
            rule.onNodeWithText(label).performScrollTo().assertIsDisplayed().performClick()
        }
        rule.runOnIdle { assertEquals(listOf("continue", "bin", "history"), actions) }
    }

    @Test
    fun legacyCleanupUsesMarkedLabelAndPreservesLoadingAndBinAction() {
        var binVisits = 0
        rule.setContent {
            TabulaTheme(darkTheme = false, liquidGlassEnabled = false) {
                BatchCompletionScreen(
                    totalReviewed = 12,
                    totalMarked = 3,
                    onContinue = { error("Loading prevents continuing") },
                    onViewMarked = { binVisits++ },
                    isLoading = true,
                    onOpenHistory = { error("Legacy cleanup has no receipt") }
                )
            }
        }
        rule.onNodeWithText("已浏览 12 张照片").assertIsDisplayed()
        rule.onNodeWithText("已标记 3 张照片").assertIsDisplayed()
        rule.onNodeWithText("整理历史").assertDoesNotExist()
        rule.onNodeWithText("正在准备照片…").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("查看标记").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(1, binVisits) }
    }
}
