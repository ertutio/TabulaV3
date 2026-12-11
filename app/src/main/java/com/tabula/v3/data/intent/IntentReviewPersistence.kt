package com.tabula.v3.data.intent

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class CheckpointResult { SAVED, NEEDS_SNAPSHOT, STALE, FAILED }

/**
 * One queue across Activity recreation. Reserve the revision on the UI thread when the event occurs,
 * before starting its coroutine. A late snapshot may not overwrite a more recent edit or activation.
 * Regular edits start undispatched and queue in UI order, including the last edit before leaving.
 */
internal class IntentReviewPersistence {
    private val mutex = Mutex()
    private val issued = AtomicLong()
    private var applied = 0L

    fun nextRevision(): Long = issued.incrementAndGet()

    suspend fun write(revision: Long, action: suspend () -> CheckpointResult): CheckpointResult =
        mutex.withLock {
            if (revision <= applied) return@withLock CheckpointResult.STALE
            applied = revision
            action()
        }

    suspend fun <T> exclusive(action: suspend () -> T): T {
        val revision = nextRevision()
        return mutex.withLock {
            applied = maxOf(applied, revision)
            action()
        }
    }
}
