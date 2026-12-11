package com.tabula.v3.ui.screens

import com.tabula.v3.data.intent.IntentBatchProgress
import org.junit.Assert.assertEquals
import org.junit.Test

class IntentProgressLabelTest {
    @Test
    fun unknownSizeAndLocalProgressDoNotInventATotal() {
        assertEquals("已检查 7 张", intentCheckLabel(null, null, 7, 0, null, false, 0))
        assertEquals("已检查 7 / 10 张", intentCheckLabel(null, null, 7, 0, 10, false, 0))
        assertEquals("已检查 7 张 · 待补扫 3 张", intentCheckLabel(null, null, 7, 3, 10, false, 0))
    }

    @Test
    fun cachedServiceCountsDoNotImplyAnActiveReviewAfterReturningToLocalMode() {
        assertEquals("本地检查完成 · 25 张", intentCheckLabel(null, null, 25, 0, 25, false, 1))
        assertEquals("本地检查完成 · 已复核 1 张", intentCheckLabel(null, null, 25, 0, 25, true, 1))
    }

    @Test
    fun remoteQueueAndPauseAreNotReportedAsLocalCompletion() {
        val review = IntentBatchProgress.ReviewingText(1, 2, setOf("primary|1"), failed = 0)
        assertEquals("文字复核 1 / 2 张", intentCheckLabel(review, review, 50, 0, 50, true, 1))
        assertEquals("已暂停 · 文字复核 1 / 2 张",
            intentCheckLabel(IntentBatchProgress.Stopped, review, 50, 0, 50, true, 1))
    }
}
