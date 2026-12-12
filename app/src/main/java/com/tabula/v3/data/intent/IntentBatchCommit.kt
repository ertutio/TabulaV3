package com.tabula.v3.data.intent

import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.RecycleBinManager
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** The review screen and the click handler use the same eligibility rule, at their respective times. */
internal fun waitingSelections(
    checked: List<IntentCandidate>,
    selected: Set<String>,
    progress: IntentBatchProgress?,
    usingAssist: Boolean
): Int = when {
    progress == null || progress == IntentBatchProgress.Stopped -> 0
    progress is IntentBatchProgress.ReviewingText -> selected.count { it in progress.waitingIdentities }
    !usingAssist -> 0
    else -> checked.count {
        it.verdict.recommendation == IntentRecommendation.UNCERTAIN && intentIdentityOf(it) in selected
    }
}

/** Immutable selection captured at the last user confirmation, never a position in the deck. */
internal class IntentBatchCommit private constructor(val selected: List<IntentCandidate>) {
    companion object {
        fun freeze(
            checked: List<IntentCandidate>,
            published: Set<String>,
            selectedNow: Set<String>,
            waiting: Int
        ): IntentBatchCommit? {
            if (waiting != 0) return null
            val selected = checked.filter { candidate ->
                val key = intentIdentityOf(candidate)
                candidate.verdict.isSelectable && key in published && key in selectedNow
            }
            return if (selected.isEmpty()) null else IntentBatchCommit(selected)
        }
    }

    fun review(
        gallery: List<ImageFile>,
        recycled: List<ImageFile>,
        retainedKeys: Set<String>,
        sourceKeys: Set<String>
    ): IntentCommitGuard.Report {
        val frozen = selected.associateBy(::intentIdentityOf)
        return IntentCommitGuard.review(
            selected = selected.map { it.image },
            currentLibrary = gallery,
            retainedIdentityKeys = retainedKeys,
            recycledIdentityKeys = recycled.mapTo(mutableSetOf(), ::cleanupIdentityKey),
            stagedSourceKeys = sourceKeys,
            protectCandidate = { frozen[cleanupIdentityKey(it)]?.verdict?.isSelectable != true }
        )
    }

    data class Receipt(
        val report: IntentCommitGuard.Report,
        val addition: RecycleBinManager.BatchAddition
    ) {
        val confirmed get() = addition.added
        val confirmedKeys = confirmed.mapTo(mutableSetOf(), ::cleanupIdentityKey)
        val notConfirmed = report.eligible.count { cleanupIdentityKey(it) !in confirmedKeys }
        val message = listOfNotNull(
            notConfirmed.takeIf { it > 0 }?.let { "$it 张未能移入回收站" },
            report.describe().takeIf { it.isNotEmpty() }?.let { "跳过 ${report.skipped.size} 张：$it" }
        ).joinToString("，")
    }

    /**
     * The writer checks [claim] under the recycle-bin lock. Once it has accepted the write, publish
     * exactly that addition (including its timestamps) even if the originating screen is disposed.
     */
    suspend fun write(
        report: IntentCommitGuard.Report,
        claim: () -> Boolean,
        insert: suspend (List<ImageFile>, () -> Boolean) -> RecycleBinManager.BatchAddition,
        publish: (Receipt) -> Unit
    ): Boolean {
        if (report.eligible.isEmpty() || !claim()) return false
        return withContext(NonCancellable) {
            val addition = insert(report.eligible, claim)
            if (addition.stale) return@withContext false
            publish(Receipt(report, addition))
            true
        }
    }
}
