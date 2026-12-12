package com.tabula.v3.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.tabula.v3.data.intent.IntentBatchBuilder
import com.tabula.v3.data.intent.IntentCandidate
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.ui.components.ViewerState

/** Rank once per publication, independently of cursor changes or recomposition. */
internal class IntentCardPool(candidates: List<IntentCandidate>) {
    val byKey = candidates.associateBy { IntentBatchBuilder.cleanupIdentity(it.image) }
        .filterValues { it.verdict.isSelectable }
    private val ranked = IntentBatchBuilder.assembleCandidates(byKey.values.toList(), byKey.size)
    private val priority = ranked.ordered.map { IntentBatchBuilder.cleanupIdentity(it.image) }
    private val pending = ranked.uncertain.map { IntentBatchBuilder.cleanupIdentity(it.image) }

    fun publish(order: IntentCardOrder, resume: String?): IntentCardOrder {
        val locked = order.keys.take(maxOf(order.index, order.seenThrough) + 1)
        val restore = resume?.takeIf { it in byKey }
        val available = if (priority.isEmpty()) byKey.keys else
            (priority + locked.filter { it in byKey } + listOfNotNull(restore)).toSet()
        val rankedKeys = if (priority.isEmpty()) pending else priority
        val updated = order.update(available, listOfNotNull(restore), rankedKeys)
        return if (restore == null) updated else updated.moveTo(updated.keys.indexOf(restore))
    }
}

internal data class IntentCardOrder(
    val keys: List<String> = emptyList(),
    val index: Int = 0,
    val seenThrough: Int = 0
) {
    fun moveTo(next: Int): IntentCardOrder =
        if (next !in keys.indices) this else copy(index = next, seenThrough = maxOf(index, seenThrough, next))

    fun update(
        available: Set<String>,
        published: List<String>,
        preferred: List<String> = emptyList()
    ): IntentCardOrder {
        val lockedCount = maxOf(index, seenThrough) + 1
        val locked = keys.take(lockedCount).filter { it in available }
        val ordered = (locked + preferred + keys.drop(lockedCount) + published)
            .filter { it in available }.distinct()
        val current = keys.getOrNull(index)
        val retainedIndex = if (current == null) -1 else ordered.indexOf(current)
        val nextIndex = if (retainedIndex >= 0) retainedIndex
            else keys.take(index).count { it in available }.coerceAtMost(ordered.lastIndex.coerceAtLeast(0))
        return IntentCardOrder(ordered, nextIndex, maxOf(locked.lastIndex, nextIndex))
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
    backgroundColor: Color,
    modifier: Modifier,
    onNavigate: (Int) -> Unit,
    onMark: (IntentCandidate) -> Boolean,
    onPreview: (ViewerState) -> Unit
) {
    val card = candidates.getValue(order.keys[order.index])
    val images = remember(order.keys, candidates) { order.keys.map { candidates.getValue(it).image } }
    CleanupCardDeck(
        images = images,
        index = order.index,
        caption = intentReviewReason(card.verdict),
        selected = order.keys[order.index] in selectedKeys,
        swipeStyle = swipeStyle,
        adaptiveCards = adaptiveCards,
        enabled = enabled,
        textColor = textColor,
        backgroundColor = backgroundColor,
        modifier = modifier,
        onNavigate = onNavigate,
        onMark = { onMark(card) },
        onPreview = onPreview
    )
}
