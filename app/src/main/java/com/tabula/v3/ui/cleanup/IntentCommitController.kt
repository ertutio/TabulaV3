package com.tabula.v3.ui.cleanup

import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tabula.v3.BuildConfig
import com.tabula.v3.data.intent.IntentBatchCommit
import com.tabula.v3.data.intent.waitingSelections
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.data.repository.mediaIdentityKey
import com.tabula.v3.ui.navigation.AppScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal class BatchRecycleUndo(
    val records: List<ImageFile>,
    val source: AppScreen,
    val groupId: String? = null,
    val report: String = ""
) {
    fun canShowOn(screen: AppScreen): Boolean =
        screen == source || (source == AppScreen.BURST_SELECTION && screen == AppScreen.DECK) ||
            (source == AppScreen.INTENT_BATCH && (screen == AppScreen.STAGED_CLEANUP || screen == AppScreen.DECK))
}

internal fun logIntentUndoTiming(phase: String, receipt: Long, at: Long = SystemClock.elapsedRealtime()) {
    Log.i("SubmitUndoBenchmark", JSONObject()
        .put("phase", phase).put("receipt", receipt).put("atElapsedMs", at)
        .put("mainThread", Looper.myLooper() == Looper.getMainLooper()).toString())
}

internal fun IntentScanSession.waitingSelectedCount() = waitingSelections(
    intentScan?.checked.orEmpty(), intentBatchSelectedKeys, intentBatchProgress, review.enabled || review.detailed
)

/**
 * The permission gate can dispose the screen after the bin has claimed a write. Only the guard,
 * refresh revision and exact undo receipts live across compositions. No Activity is retained.
 */
internal object IntentCommitController {
    var saving by mutableStateOf(false)
        private set
    var revision by mutableIntStateOf(0)
        private set
    var undos by mutableStateOf<List<BatchRecycleUndo>>(emptyList())
        private set

    fun dismiss(undo: BatchRecycleUndo) { undos -= undo }

    fun submit(
        session: IntentScanSession,
        published: Set<String>,
        undoPending: Boolean,
        bin: RecycleBinManager,
        applyReceipt: (IntentBatchCommit.Receipt) -> Unit,
        refresh: (Long?, () -> Unit) -> Unit,
        notify: (String) -> Unit
    ) {
        if (saving || undoPending || !session.inBatch() ||
            !session.intentScopeIsCurrent(session.intentReviewSource)
        ) return
        val commit = IntentBatchCommit.freeze(
            session.intentScan?.checked.orEmpty(), published, session.intentBatchSelectedKeys,
            session.waitingSelectedCount()
        ) ?: return

        session.cancelIntentAnalysis()
        val runtime = session.runtime
        val generation = runtime.generation.get()
        val current = { runtime.generation.get() == generation }
        val stale = "图库访问范围或批次已变化，本次未提交"
        val prefs = session.preferences
        saving = true
        session.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var persisted = false
            try {
                val start = if (BuildConfig.DEBUG) SystemClock.elapsedRealtime() else 0L
                val gallery = LocalImageRepository(session.context).loadAllData().allImages
                val loaded = if (BuildConfig.DEBUG) SystemClock.elapsedRealtime() else 0L
                val recycled = bin.readRecycleBinForReview()
                if (BuildConfig.DEBUG) {
                    val end = SystemClock.elapsedRealtime()
                    Log.i("SubmitUndoBenchmark", JSONObject()
                        .put("phase", "submit-review").put("atElapsedMs", end)
                        .put("libraryRows", gallery.size).put("loadAllDataMs", loaded - start)
                        .put("loadRecycleBinMs", end - loaded).put("binRows", recycled.size)
                        .put("selectedIdentityKeys", JSONArray(commit.selected.map { it.image.mediaIdentityKey() }.sorted()))
                        .toString())
                }
                val report = commit.review(
                    gallery, recycled, prefs.stagedCleanupRetainedIdentityKeys, prefs.stagedCleanupSourceKeys
                )
                if (!current()) {
                    notify(stale)
                    return@launch
                }
                if (report.eligible.isEmpty()) {
                    notify("没有可移入的照片：" + report.describe())
                    session.clearSelection()
                    session.intentSelectionNotice = report.describe()
                    refresh(null) { if (session.inBatch() && current()) session.resumeLocalAfterChange() }
                    return@launch
                }
                val accepted = commit.write(
                    report,
                    claim = { synchronized(runtime.verdictCache) { current() } },
                    insert = { items, claim -> writeBin(bin, items, claim) }
                ) { receipt ->
                    val confirmed = receipt.confirmed
                    persisted = confirmed.isNotEmpty()
                    val undoId = if (BuildConfig.DEBUG) confirmed.firstOrNull()?.deletedAt else null
                    if (undoId != null) logIntentUndoTiming("intent-postwrite-main-start", undoId)
                    if (persisted) {
                        revision++
                        undos += BatchRecycleUndo(confirmed, AppScreen.INTENT_BATCH, report = receipt.message)
                        if (undoId != null) {
                            Log.i("SubmitUndoBenchmark", JSONObject()
                                .put("phase", "intent-undo-published").put("receipt", undoId)
                                .put("atElapsedMs", SystemClock.elapsedRealtime())
                                .put("identityKeys", JSONArray(confirmed.map { it.mediaIdentityKey() }.sorted()))
                                .toString())
                        }
                    }
                    prefs.totalReviewedCount += confirmed.size
                    prefs.totalDeletedCount += confirmed.size
                    applyReceipt(receipt)
                    if (current()) {
                        session.clearSelection()
                        session.intentSelectionNotice = report.describe().takeIf { it.isNotEmpty() }
                    }
                    refresh(undoId) {
                        if (session.inBatch() && session.intentMediaReady()) {
                            if (current()) session.resumeLocalAfterChange(undoId)
                            else {
                                session.removeSubmitted(receipt.confirmedKeys)
                                session.reconcilePublishedIntentScan()
                            }
                        }
                    }
                    if (!persisted && receipt.message.isNotEmpty()) notify(receipt.message)
                }
                if (!accepted) notify(stale)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("TabulaApp", "Intent batch could not reach the recycle bin", e)
                // Once a receipt has been published a screen refresh error cannot undo the write.
                if (!persisted) {
                    val failure = "未能保存回收站记录，照片未移入；请重试"
                    if (current()) session.intentSelectionNotice = failure
                    notify(failure)
                }
            } finally {
                saving = false
            }
        }
    }

    private suspend fun writeBin(
        bin: RecycleBinManager,
        items: List<ImageFile>,
        claim: () -> Boolean
    ): RecycleBinManager.BatchAddition {
        val start = if (BuildConfig.DEBUG) SystemClock.elapsedRealtime() else 0L
        val addition = bin.addBatchToRecycleBin(items, claim)
        if (BuildConfig.DEBUG) {
            val end = SystemClock.elapsedRealtime()
            Log.i("SubmitUndoBenchmark", JSONObject()
                .put("phase", "submit-bin-write").put("atElapsedMs", end).put("binWriteMs", end - start)
                .put("addedRows", addition.added.size).put("receipt", addition.added.firstOrNull()?.deletedAt)
                .put("addedIdentityKeys", JSONArray(addition.added.map { it.mediaIdentityKey() }.sorted()))
                .toString())
        }
        return addition
    }
}
