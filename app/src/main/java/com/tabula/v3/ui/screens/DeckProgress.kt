package com.tabula.v3.ui.screens

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.repository.AlbumCleanupBatch
import com.tabula.v3.data.repository.mediaIdentityKey
import com.tabula.v3.ui.components.BatchReceipt

internal typealias ActionReport = (DeckProgress.Outcome, String?) -> Unit

/**
 * One ordinary batch. Main-thread callbacks keep the batch they were issued for.
 * Only the unreviewed tail reaches disk, never actions or instructions to replay.
 */
internal class DeckProgress(
    private val write: (RecommendMode, List<ImageFile>) -> Unit
) {
    var current by mutableStateOf<Round?>(null)
        private set

    fun begin(mode: RecommendMode, resumed: Boolean, persist: Boolean) {
        current = Round(mode, resumed, persist)
    }

    // Retain only an interrupted, still-settling group while a nested route
    // removes the deck. No Activity, UI callback, bitmap or command is stored.
    var interruptedCleanup: InterruptedCleanup? = null
    fun detach() {
        current = null
        interruptedCleanup = null
    }

    enum class Outcome { CREATED, REUSED, BINNED, ALREADY_BINNED, FAILED, CANCELLED }

    inner class Round(
        val mode: RecommendMode,
        val resumed: Boolean,
        private val persist: Boolean
    ) {
        private val reviewed = mutableSetOf<String>()
        private val inFlight = linkedMapOf<Any, ImageFile>()
        private val retry = linkedMapOf<String, ImageFile>()
        private val finished = mutableSetOf<String>()
        private var remaining: List<ImageFile>? = null
        private var lastSaved: List<ImageFile>? = null
        var receipt by mutableStateOf(BatchReceipt(0, 0, 0, 0, 0, 0))
            private set

        fun keep(row: ImageFile) {
            if (reviewed.add(row.mediaIdentityKey())) receipt = receipt.copy(reviewed = reviewed.size)
        }

        // A failed action is offered as a fresh card, never replayed. A normal
        // recommendation would hide it behind the random-walk cooldown.
        fun retryRows(eligible: List<ImageFile>, excluded: Set<String>): List<ImageFile> {
            if (current !== this || inFlight.isNotEmpty() || retry.isEmpty()) return emptyList()
            val candidates = eligible.filter { it.mediaIdentityKey() in retry }.groupBy { it.mediaIdentityKey() }
            return retry.mapNotNull { (key, old) ->
                candidates[key]?.singleOrNull()?.takeIf { it == old && it.bucketDisplayName !in excluded }
            }
        }

        fun position(tail: List<ImageFile>) {
            if (current !== this) return
            remaining = tail
            capture()
        }

        fun pending(row: ImageFile): ActionReport {
            val token = Any()
            inFlight[token] = row
            capture()
            return settle@{ result, reason ->
                if (inFlight.remove(token) == null || current !== this) return@settle
                val key = row.mediaIdentityKey()
                if (result == Outcome.FAILED) {
                    retry[key] = row
                    receipt = receipt.copy(failed = receipt.failed + 1, lastFailure = reason)
                } else if (result != Outcome.CANCELLED) {
                    retry.remove(key)
                    finished.add(key)
                    keep(row)
                    receipt = when (result) {
                        Outcome.CREATED -> receipt.copy(created = receipt.created + 1)
                        Outcome.REUSED -> receipt.copy(reused = receipt.reused + 1)
                        Outcome.BINNED -> receipt.copy(binned = receipt.binned + 1)
                        else -> receipt
                    }
                }
                // During undo, wait for the UI to put the row back at the original position.
                if (result != Outcome.CANCELLED) capture()
                else receipt = receipt.copy(pending = inFlight.size)
            }
        }

        private fun capture() {
            if (current !== this) return
            receipt = receipt.copy(pending = inFlight.size)
            if (!persist) return
            val tail = remaining ?: return
            val next = (inFlight.values + retry.values +
                tail.filterNot { it.mediaIdentityKey() in finished }).distinctBy { it.mediaIdentityKey() }
            if (next != lastSaved) {
                lastSaved = next
                write(mode, next)
            }
        }
    }
}

internal data class InterruptedCleanup(
    val owner: String,
    val batch: AlbumCleanupBatch,
    val remaining: List<ImageFile>,
    val index: Int,
    val completed: Boolean,
    val marked: Int,
    val size: Int,
    val decisions: CleanupDecisions
)

// Group completion must wait for actual writes as well as the undo timeout.
// This object belongs to a single selected target. A late callback can only
// settle its own token, never the next target or the ordinary deck.
internal class CleanupDecisions {
    private val open = mutableSetOf<Any>()
    var pending by mutableStateOf(0)
        private set
    var failures by mutableStateOf<List<ImageFile>>(emptyList())
        private set

    fun pending(row: ImageFile): ActionReport {
        val token = Any()
        open.add(token)
        pending = open.size
        return settle@{ result, _ ->
            if (!open.remove(token)) return@settle
            if (result == DeckProgress.Outcome.FAILED) failures = failures + row
            pending = open.size
        }
    }

    fun clearFailures() { failures = emptyList() }
}
