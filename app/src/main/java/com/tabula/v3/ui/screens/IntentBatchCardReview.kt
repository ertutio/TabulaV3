package com.tabula.v3.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tabula.v3.data.intent.IntentCandidate
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.ui.components.GenieEffectOverlay
import com.tabula.v3.ui.components.SwipeableCardStack
import com.tabula.v3.ui.components.ViewerState
import com.tabula.v3.ui.components.rememberGenieAnimationController

internal data class IntentCardOrder(val keys: List<String> = emptyList(), val index: Int = 0) {
    fun update(available: Set<String>, published: List<String>): IntentCardOrder {
        val ordered = (keys.filter { it in available } + published).distinct()
        val current = keys.getOrNull(index)
        val retainedIndex = if (current == null) -1 else ordered.indexOf(current)
        val nextIndex = if (retainedIndex >= 0) retainedIndex else index.coerceAtMost(ordered.lastIndex.coerceAtLeast(0))
        return IntentCardOrder(ordered, nextIndex)
    }
}

@Composable
internal fun IntentBatchCardReview(
    order: IntentCardOrder,
    candidates: Map<String, IntentCandidate>,
    selectedKeys: Set<String>,
    swipeStyle: SwipeStyle,
    adaptiveCards: Boolean,
    enabled: Boolean,
    textColor: Color,
    modifier: Modifier,
    onNavigate: (Int) -> Unit,
    onMark: (IntentCandidate) -> Boolean,
    onPreview: (ViewerState) -> Unit
) {
    val card = candidates.getValue(order.keys[order.index])
    val images = order.keys.map { candidates.getValue(it).image }
    val genie = rememberGenieAnimationController()
    DisposableEffect(genie) { onDispose { genie.reset() } }

    val navigate = rememberUpdatedState(onNavigate)
    val mark = rememberUpdatedState<(ImageFile) -> Unit> { image ->
        if (enabled && image == card.image && onMark(card) && order.index < order.keys.lastIndex) {
            onNavigate(order.index + 1)
        }
    }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            "${order.index + 1} / ${order.keys.size} · ${categoryLabel(card.verdict.category)}",
            color = textColor,
            fontSize = 13.sp,
            modifier = Modifier
                .padding(top = 6.dp)
                .semantics { contentDescription = "当前候选 ${card.image.displayName}" }
        )
        Box(Modifier.weight(1f).fillMaxWidth()) {
            SwipeableCardStack(
                images = images,
                currentIndex = order.index,
                onIndexChange = { navigate.value(it) },
                onRemove = { mark.value(it) },
                onCardClick = { image, source -> onPreview(ViewerState(image, source)) },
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
        Text(card.verdict.reason, color = textColor, fontSize = 14.sp, maxLines = 2, modifier = Modifier.padding(horizontal = 16.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            TextButton(onClick = { onNavigate(order.index - 1) }, enabled = order.index > 0) { Text("上一张") }
            TextButton(
                onClick = { mark.value(card.image) },
                enabled = enabled && (order.keys[order.index] !in selectedKeys || order.index < order.keys.lastIndex)
            ) {
                Text(if (order.keys[order.index] in selectedKeys) "已加入待清" else "加入待清")
            }
            TextButton(onClick = { onNavigate(order.index + 1) }, enabled = order.index < order.keys.lastIndex) {
                Text("下一张")
            }
        }
    }
}
