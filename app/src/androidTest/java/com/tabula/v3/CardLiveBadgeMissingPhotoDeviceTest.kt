package com.tabula.v3

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import com.tabula.v3.ui.components.ImageCard
import com.tabula.v3.ui.theme.TabulaTheme
import org.junit.Rule
import org.junit.Test

class CardLiveBadgeMissingPhotoDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun missingCurrentImageKeepsTheOriginalBadge() {
        val labEnabled = mutableStateOf(false)
        CardLiveBadgeProbe.enabled = true
        try {
            compose.setContent {
                TabulaTheme(darkTheme = false, liquidGlassEnabled = labEnabled.value) {
                    Box(Modifier.size(200.dp, 260.dp)) {
                        ImageCard(
                            imageFile = ImageFile(
                                0, Uri.parse("file:///nonexistent-card-live-fixture.jpg"),
                                "missing-fixture.jpg", 0, 0, 0, 0, null
                            ),
                            badges = listOf("Live"),
                            isCurrentDeckCard = true,
                            isDeckCardSettled = true
                        )
                    }
                }
            }
            val badge = compose.onNodeWithText("Live").assertIsDisplayed()
            val original = badge.captureToImage().toPixelMap()
            compose.runOnIdle { labEnabled.value = true }
            val fallback = badge.captureToImage().toPixelMap()
            check(original.width == fallback.width && original.height == fallback.height)
            for (y in 0 until original.height) {
                for (x in 0 until original.width) {
                    check(original[x, y] == fallback[x, y])
                }
            }
            compose.runOnIdle {
                val observed = requireNotNull(CardLiveBadgeProbe.active?.invoke())
                check(observed.settled && observed.badgeWindow != null)
                check(!observed.photoDecoded && !observed.eligibleSource && observed.backdrop == null)
            }
        } finally {
            CardLiveBadgeProbe.enabled = false
            CardLiveBadgeProbe.active = null
        }
    }
}
