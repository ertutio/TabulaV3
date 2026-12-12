package com.tabula.v3.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.ui.components.GenieEffectOverlay
import com.tabula.v3.ui.components.SwipeableCardStack
import com.tabula.v3.ui.components.ViewerState
import com.tabula.v3.ui.components.rememberGenieAnimationController


/**
 * The swipe animation can finish after the user has changed photos. Resolve callbacks
 * against the latest image and enabled state. The deck cannot write to the recycle bin.
 */
@Composable
internal fun CleanupCardDeck(
    images: List<ImageFile>,
    index: Int,
    caption: String,
    selected: Boolean,
    swipeStyle: SwipeStyle,
    adaptiveCards: Boolean,
    enabled: Boolean,
    textColor: Color,
    backgroundColor: Color,
    modifier: Modifier,
    onNavigate: (Int) -> Unit,
    onMark: (ImageFile) -> Boolean,
    onPreview: (ViewerState) -> Unit
) {
    val current = images[index]
    val genie = rememberGenieAnimationController()
    DisposableEffect(genie) { onDispose { genie.reset() } }

    val navigate = rememberUpdatedState<(ImageFile, Int) -> Unit> { from, delta ->
        if (enabled && from == current) onNavigate(index + delta)
    }
    val mark = rememberUpdatedState<(ImageFile) -> Unit> { image ->
        if (enabled && image == current && onMark(image)) {
            onNavigate(index + 1)
        }
    }
    val preview = rememberUpdatedState<(ViewerState) -> Unit> { state ->
        if (enabled && state.image == current) onPreview(state)
    }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
            SwipeableCardStack(
                images = images,
                currentIndex = index,
                onIndexChange = { navigate.value(current, it - index) },
                onRemove = { mark.value(it) },
                onCardClick = { image, source -> preview.value(ViewerState(image, source)) },
                modifier = Modifier.fillMaxSize(),
                isAdaptiveCardStyle = adaptiveCards,
                swipeStyle = swipeStyle,
                enableDownSwipeClassify = false,
                genieController = genie
            )
            if (genie.isAnimating) {
                GenieEffectOverlay(
                    bitmap = genie.bitmap,
                    sourceBounds = genie.sourceBounds,
                    targetX = genie.targetX,
                    targetY = genie.targetY,
                    progress = genie.progress,
                    screenHeight = genie.screenHeight,
                    direction = genie.direction,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
        Text(
            "${index + 1} / ${images.size}   " + caption,
            maxLines = 3,
            color = textColor,
            fontSize = 13.sp,
            modifier = Modifier
                .fillMaxWidth()
                .background(backgroundColor)
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .semantics {
                    contentDescription = "当前候选 ${current.displayName}"
                    if (enabled && !selected) {
                        customActions = listOf(CustomAccessibilityAction("加入待清") {
                            mark.value(current)
                            true
                        })
                    }
                }
        )
    }
}
