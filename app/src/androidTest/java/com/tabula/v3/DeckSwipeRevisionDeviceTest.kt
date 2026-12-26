package com.tabula.v3

import android.net.Uri
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import com.tabula.v3.ui.screens.DeckProgress
import com.tabula.v3.ui.screens.DeckScreen
import com.tabula.v3.ui.theme.TabulaTheme
import org.junit.Rule
import org.junit.Test

/** Drive the real card animations against app resources and an in-memory media snapshot. */
class DeckSwipeRevisionDeviceTest {
    @get:Rule val rule = createComposeRule()

    @Test fun shuffle() = exercise(SwipeStyle.SHUFFLE)
    @Test fun draw() = exercise(SwipeStyle.DRAW)

    private fun exercise(style: SwipeStyle) {
        val pkg = InstrumentationRegistry.getInstrumentation().targetContext.packageName
        val all = listOf(R.drawable.cat_seq_01, R.drawable.cat_seq_02, R.drawable.cat_seq_03)
            .mapIndexed { index, res ->
                ImageFile(index + 1L, Uri.parse("android.resource://$pkg/$res"), "swipe-$index.png",
                    1000L, 1024L, 600, 600, "Swipe", volumeName = "synthetic")
            }
        val pool = mutableStateOf(all)
        val revision = mutableStateOf(0)
        val kept = mutableListOf<ImageFile>()
        val writes = mutableListOf<List<ImageFile>>()
        val progress = DeckProgress { _, tail -> writes.add(tail) }
        val direction = if (style == SwipeStyle.DRAW) 1 else -1
        fun checkFront(expected: List<ImageFile>, reviewed: Int) {
            rule.mainClock.advanceTimeBy(800L)
            rule.runOnIdle {
                val card = CardLiveBadgeProbe.active?.invoke()
                check(card?.photoUri == expected.first().uri.toString() && card.settled) {
                    "$style expected ${expected.first().displayName}, got $card"
                }
                check(writes.lastOrNull() == expected && progress.current?.receipt?.reviewed == reviewed) {
                    "$style wrong checkpoint $writes or receipt ${progress.current?.receipt}"
                }
            }
        }
        fun move(row: ImageFile, backwards: Boolean = false, interrupt: Boolean = false) {
            rule.onNodeWithContentDescription(row.displayName).performTouchInput {
                val dx = width * 0.32f * direction * (if (backwards) -1 else 1)
                val start = center - Offset(dx, 0f)
                val end = center + Offset(dx, 0f)
                if (interrupt) {
                    down(start)
                    for (step in 1..12) moveTo(start + (end - start) * (step / 12f), 16L)
                } else {
                    swipe(start, end, durationMillis = 250L)
                }
            }
            if (interrupt) {
                rule.mainClock.advanceTimeByFrame()
                rule.runOnIdle {
                    check(CardLiveBadgeProbe.active?.invoke()?.settled == false)
                    // Same exact rows, new permission epoch. The next drag must use
                    // the new closure even when pointerInput itself is not restarted.
                    revision.value++
                }
                rule.mainClock.advanceTimeByFrame()
                rule.onRoot().performTouchInput { up() }
            }
        }
        rule.runOnUiThread {
            check(!CardLiveBadgeProbe.enabled && CardLiveBadgeProbe.active == null)
            CardLiveBadgeProbe.enabled = true
        }
        try {
            rule.setContent {
                val issued = revision.value
                TabulaTheme(darkTheme = false) {
                    DeckScreen(
                        allImages = pool.value, batchSize = all.size, isLoading = false,
                        libraryIsCurrent = { issued == revision.value },
                        progress = progress, swipeStyle = style, enableSwipeHaptics = false,
                        getRecommendedBatch = { rows, _ ->
                            progress.begin(RecommendMode.RANDOM_WALK, resumed = false, persist = true)
                            rows
                        },
                        onKeep = { kept.add(it) }, onRemove = { _, _ -> error("unexpected delete") },
                        onNavigateToTrash = {}, onNavigateToSettings = {}
                    )
                }
            }
            rule.waitForIdle()
            rule.mainClock.autoAdvance = false
            checkFront(all, 0)
            move(all.first(), interrupt = true)
            checkFront(all, 0)
            if (style == SwipeStyle.SHUFFLE) {
                move(all.first())
                // Still in the 90 ms delayed handoff. Replace A with B at index zero.
                rule.mainClock.advanceTimeByFrame()
                rule.runOnIdle { check(CardLiveBadgeProbe.active?.invoke()?.settled == false) }
            }
            val remaining = all.drop(1)
            rule.runOnUiThread { pool.value = remaining }
            checkFront(remaining, 0)
            rule.runOnIdle { check(kept.isEmpty()) }
            move(remaining.first())
            checkFront(remaining.takeLast(1), 1)
            move(remaining.last(), backwards = true, interrupt = true)
            checkFront(remaining.takeLast(1), 1)
            move(remaining.last(), backwards = true)
            checkFront(remaining, 1)
            move(remaining.first())
            checkFront(remaining.takeLast(1), 1)
            move(remaining.last())
            rule.mainClock.advanceTimeByFrame()
            val edited = remaining.last().copy(dateModified = 2000L, relativePath = "Pictures/Moved/")
            rule.runOnUiThread { pool.value = listOf(remaining.first(), edited) }
            checkFront(listOf(edited), 1)
            move(edited)
            rule.mainClock.advanceTimeBy(800L)
            rule.runOnIdle {
                check(writes.last().isEmpty() && progress.current?.receipt?.reviewed == 2)
                check(kept == listOf(remaining.first(), remaining.first()))
            }
        } finally {
            rule.mainClock.autoAdvance = true
            rule.runOnUiThread {
                CardLiveBadgeProbe.enabled = false
                CardLiveBadgeProbe.active = null
            }
        }
    }
}
