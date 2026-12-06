package com.tabula.v3

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.ui.components.RoundIntentBanner
import com.tabula.v3.ui.components.SwipeableCardStack
import com.tabula.v3.ui.components.rememberGenieAnimationController
import com.tabula.v3.ui.theme.TabulaTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DeckCardBoundsDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun shortCardAreaKeepsTallPhotoBetweenSourceActionsAndReason() {
        val style = mutableStateOf(SwipeStyle.SHUFFLE)
        val photo = ImageFile(
            1, Uri.parse("file:///missing-deck-bounds-fixture.jpg"),
            "deck-bounds-fixture.jpg", 0, 0, 1080, 2400, null
        )
        compose.setContent {
            TabulaTheme(darkTheme = false) {
                Column {
                    RoundIntentBanner("Screenshots", onAcceptIntent = {}, onDismissIntent = {})
                    Box(Modifier.size(width = 320.dp, height = 140.dp)) {
                        SwipeableCardStack(
                            images = listOf(photo),
                            currentIndex = 0,
                            onIndexChange = {},
                            onRemove = {},
                            modifier = Modifier.fillMaxSize(),
                            isAdaptiveCardStyle = true,
                            swipeStyle = style.value,
                            genieController = rememberGenieAnimationController()
                        )
                    }
                    Text("整理理由")
                }
            }
        }

        for (swipeStyle in SwipeStyle.entries) {
            compose.runOnIdle { style.value = swipeStyle }
            val action = compose.onNodeWithText("看这个").getUnclippedBoundsInRoot()
            val card = compose.onNodeWithContentDescription(photo.displayName).getUnclippedBoundsInRoot()
            val reason = compose.onNodeWithText("整理理由").getUnclippedBoundsInRoot()
            assertTrue("$swipeStyle card overlaps source action: $card, $action", card.top >= action.bottom)
            assertTrue("$swipeStyle card overlaps reason: $card, $reason", card.bottom <= reason.top)
            assertTrue("$swipeStyle card must remain visible: $card", card.bottom > card.top)
        }
    }
}
