package com.tabula.v3

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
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
        CardLiveBadgeProbe.enabled = true
        try {
            compose.setContent {
                TabulaTheme(darkTheme = false, liquidGlassEnabled = true) {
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
            compose.onNodeWithText("Live").assertIsDisplayed()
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
