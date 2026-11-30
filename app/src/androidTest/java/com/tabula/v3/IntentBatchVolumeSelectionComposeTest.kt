package com.tabula.v3

import android.net.Uri
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tabula.v3.data.intent.ExpiryState
import com.tabula.v3.data.intent.IntentBatch
import com.tabula.v3.data.intent.IntentBatchBuilder
import com.tabula.v3.data.intent.IntentCandidate
import com.tabula.v3.data.intent.IntentCategory
import com.tabula.v3.data.intent.IntentRecommendation
import com.tabula.v3.data.intent.IntentVerdict
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.ui.screens.IntentBatchContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IntentBatchVolumeSelectionComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun sameIdOnTwoVolumesKeepsIndependentSelectionWhenResultChanges() {
        // The emulator exposes one photo volume. Inject a second volume identity at the UI boundary.
        val primary = photo("external_primary")
        val removable = photo("1234-5678")
        val selected = mutableStateOf(emptySet<String>())
        val secondSegment = mutableStateOf(false)
        var submitted = emptySet<String>()

        composeRule.setContent {
            IntentBatchContent(
                title = "凑一批",
                batch = IntentBatch(
                    recommended = if (secondSegment.value) listOf(removable) else listOf(primary, removable),
                    lowerPriority = emptyList(),
                    uncertain = emptyList()
                ),
                selectedIdentityKeys = selected.value,
                analysisProgress = null,
                isSaving = false,
                engineNote = null,
                statusLine = "本地识别",
                sourceCount = 2,
                assistAvailable = false,
                assistKeyConfigured = false,
                assistEnabledForBatch = false,
                assistNoticeAcknowledged = false,
                onToggleAssistForBatch = {},
                onAcknowledgeAssistNotice = {},
                onOpenAssistSettings = {},
                onToggleImage = {
                    val key = IntentBatchBuilder.cleanupIdentity(it.image)
                    selected.value = if (key in selected.value) selected.value - key else selected.value + key
                },
                onRetainSelected = {},
                onConfirm = { submitted = selected.value },
                onAnalyze = {},
                onStopAnalysis = {},
                onNavigateBack = {},
                checkedCount = if (secondSegment.value) 2 else 1,
                totalCount = 2,
                selectedOutsideResult = if (secondSegment.value && "external_primary|17" in selected.value) {
                    listOf(primary)
                } else {
                    emptyList()
                },
                onContinue = { secondSegment.value = true }
            )
        }

        val primaryRow = composeRule.onNodeWithContentDescription(primary.image.displayName)
        val removableRow = composeRule.onNodeWithContentDescription(removable.image.displayName)
        primaryRow.assertIsOff().performClick().assertIsOn()
        removableRow.assertIsOff()

        composeRule.onNodeWithText("继续扫描").performClick()
        composeRule.onNodeWithText("仍可提交的已选照片").assertIsDisplayed()
        primaryRow.assertIsOn()
        removableRow.assertIsOff()
        composeRule.onNodeWithText("移入回收站").performClick()
        composeRule.runOnIdle { assertEquals(setOf("external_primary|17"), submitted) }
    }

    private fun photo(volume: String) = IntentCandidate(
        image = ImageFile(
            id = 17,
            uri = Uri.parse("content://media/$volume/images/media/17"),
            displayName = "$volume.jpg",
            dateModified = 1_700_000_000_000L,
            size = 1000L,
            width = 1080,
            height = 1440,
            bucketDisplayName = "Screenshots",
            volumeName = volume
        ),
        verdict = IntentVerdict(
            category = IntentCategory.EXPIRED_COUPON,
            recommendation = IntentRecommendation.RECOMMEND,
            expiry = ExpiryState.EXPIRED,
            reason = "优惠已到期"
        ),
        savedAtMillis = 1_700_000_000_000L
    )
}
