package com.tabula.v3

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.tabula.v3.ui.components.UndoSnackbar
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class OrganizerUpgradeDeviceTest {
    @get:Rule val rule = createComposeRule()

    @Test fun eachReceiptGetsItsOwnUndoWindow() {
        val sequence = mutableStateOf(1L)
        val dismissed = mutableListOf<Long>()
        val undone = mutableListOf<Long>()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val id = sequence.value
            UndoSnackbar(visible = true, operationId = id, animate = false,
                message = if (id == 1L) "归档" else "移入回收站",
                onUndo = { undone.add(id) }, onDismiss = { dismissed.add(id) })
        }
        rule.mainClock.advanceTimeBy(2200)
        rule.runOnUiThread { sequence.value = 2L }
        rule.mainClock.advanceTimeBy(1500)
        rule.runOnIdle { assertEquals(emptyList<Long>(), dismissed) }
        rule.mainClock.advanceTimeBy(1800)
        rule.runOnIdle { assertEquals(listOf(2L), dismissed) }
        rule.runOnUiThread { sequence.value = 3L }
        rule.mainClock.advanceTimeBy(300)
        rule.onNodeWithText("撤销").performClick()
        rule.runOnIdle { assertEquals(listOf(3L), undone) }
    }
}
