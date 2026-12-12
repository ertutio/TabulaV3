package com.tabula.v3.ui.cleanup

import com.tabula.v3.data.intent.IntentOcrCache
import com.tabula.v3.data.intent.IntentReviewPersistence
import com.tabula.v3.data.intent.IntentReviewSessionStore
import com.tabula.v3.data.intent.IntentVerdictCache
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.sync.Mutex

/** Shared by the Activity permission gate and the current cleanup session. */
internal class IntentScanRuntime(
    val verdictCache: IntentVerdictCache,
    val ocrCache: IntentOcrCache,
    val store: IntentReviewSessionStore,
    val persistence: IntentReviewPersistence
) {
    val generation = AtomicInteger()
    val analyzerMutex = Mutex()

    fun invalidate() {
        synchronized(verdictCache) { generation.incrementAndGet() }
    }
}
