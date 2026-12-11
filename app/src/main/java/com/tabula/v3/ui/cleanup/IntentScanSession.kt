package com.tabula.v3.ui.cleanup

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tabula.v3.data.intent.CheckpointResult
import com.tabula.v3.data.intent.IntentAssistAuthorization
import com.tabula.v3.data.intent.IntentAssistService
import com.tabula.v3.data.intent.IntentAssistServiceSwitch
import com.tabula.v3.data.intent.IntentBatch
import com.tabula.v3.data.intent.IntentBatchProgress
import com.tabula.v3.data.intent.IntentCandidate
import com.tabula.v3.data.intent.IntentReviewSessionStore
import com.tabula.v3.data.intent.IntentScan
import com.tabula.v3.data.intent.IntentSelectionSnapshot
import com.tabula.v3.data.intent.IntentTesseractFactory
import com.tabula.v3.data.intent.IntentVerdict
import com.tabula.v3.data.intent.InvalidatableTextAssist
import com.tabula.v3.data.intent.PausedIntentScan
import com.tabula.v3.data.intent.fast.FastTextScreening
import com.tabula.v3.data.intent.intentIdentityOf
import com.tabula.v3.data.intent.resumeLocalIntentChecks
import com.tabula.v3.data.intent.reviewCachePrefix
import com.tabula.v3.data.intent.selectionImages
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.AppPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns one active cleanup session. Callbacks read the latest authorized media and navigation
 * state from the host. Only the session changes the published selection and scan checkpoints.
 */
internal class IntentScanSession(
    val context: Context,
    val scope: CoroutineScope,
    val preferences: AppPreferences,
    val runtime: IntentScanRuntime,
    mediaAccessRevision: Int,
    val isMediaSnapshotCurrent: (Int) -> Boolean,
    val currentImages: () -> List<ImageFile>,
    val retainedKeys: () -> Set<String>,
    val isCurrentHomeReviewPhoto: (ImageFile) -> Boolean,
    val inBatch: () -> Boolean,
    val activeHome: () -> Boolean,
    val saving: () -> Boolean
) {
    var intentBatch by mutableStateOf<IntentBatch?>(null)
    var intentOnHome by mutableStateOf(false)
    var intentReviewSource by mutableStateOf<Set<String>?>(null)
        private set
    var intentCardKey by mutableStateOf<String?>(null)
        private set
    var restoredIntentCardKey by mutableStateOf<String?>(null)
        private set
    var intentRecoveredCount by mutableIntStateOf(0)
        private set
    var changedIntentMediaKeys by mutableStateOf<Set<String>>(emptySet())
    var recoveredReviewCounts by mutableStateOf<Map<String, IntentReviewSessionStore.ReviewCounts>>(emptyMap())
    var recoveredIntentVerdicts by mutableStateOf<Map<String, IntentVerdict>>(emptyMap())
    var intentScan by mutableStateOf<IntentScan?>(null)
    val localIntentChecks = linkedMapOf<String, IntentCandidate>()
    var pausedIntentScan by mutableStateOf<PausedIntentScan?>(null)
        private set
    var intentSelectionNotice by mutableStateOf<String?>(null)
    var intentMediaRefreshPending by mutableStateOf(false)
        private set
    var intentMediaRevision by mutableIntStateOf(mediaAccessRevision)
        private set
    var intentBatchSelectedKeys by mutableStateOf<Set<String>>(emptySet())
    var intentBatchProgress by mutableStateOf<IntentBatchProgress?>(null)
    var intentReviewSummary by mutableStateOf<IntentBatchProgress.ReviewingText?>(null)
    var intentReviewSelected by mutableStateOf(false)
    var intentBatchEngineNote by mutableStateOf<String?>(null)
    var intentBatchStatus by mutableStateOf("")
    val intentAssistAuth = IntentAssistAuthorization()
    var detailedReviewProvider by mutableStateOf<IntentAssistService?>(null)
    var aggressiveRules by mutableStateOf(preferences.aggressiveIntentRules)
        private set
    // 仅用于触发重组：状态机内部是普通字段，Compose 不会自动观察到它的变化。
    var intentAssistRevision by mutableIntStateOf(0)
    var intentBatchJob by mutableStateOf<kotlinx.coroutines.Job?>(null)
    var intentBatchAssistant by mutableStateOf<InvalidatableTextAssist?>(null)
    var intentAssistService by mutableStateOf(preferences.intentAssistService)
    val fastScreeningSupported = FastTextScreening.isSupported()
    var fastScreeningInstalled by mutableStateOf(false)
    var fastScreeningEnabled by mutableStateOf(preferences.intentFastScreeningEnabled)
    val intentAssistKeyStores = IntentAssistService.entries.associateWith { it.keyStore(context) }

    fun intentMediaReady() = !intentMediaRefreshPending && isMediaSnapshotCurrent(intentMediaRevision)

    fun canRunIntentHere() = inBatch() || (intentOnHome && activeHome())

    fun changeSources(keys: Set<String>) {
        if (intentReviewSource != null) leaveIntentBatch()
        intentReviewSource = null
        pausedIntentScan = null
        preferences.stagedCleanupSourceKeys = keys
        preferences.hasStagedCleanupSourceChoice = true
    }

    fun beforeMediaRefresh() {
        if (intentMediaRefreshPending) return
        intentMediaRefreshPending = true
        if (intentOnHome) leaveIntentBatch()
        if (!inBatch()) return
        cancelIntentAnalysis()
        detailedReviewProvider = null
        intentAssistAuth.onRebuild()
        intentAssistRevision++
        intentBatchProgress = IntentBatchProgress.Preparing
    }

    fun afterMediaRefresh(revision: Int, reopen: () -> Unit) {
        intentMediaRevision = revision
        intentMediaRefreshPending = false
        if (!inBatch()) return
        intentBatchProgress = null
        if (intentReviewSource == null) return reopen()
        if (intentScan?.usedTextAssist != false) return reanalyzeCurrentBatch()
        val interruptedFirstSegment = intentScan?.let {
            it.checked.isEmpty() && it.pendingSelections.isNotEmpty()
        } == true
        if (!restoreCurrentLocalChecks(preserveRecoveredReviews = true)) reconcilePublishedIntentScan()
        if (interruptedFirstSegment) continueScan()
    }

    fun continueScan(toEnd: Boolean = false, scanDeferred: Boolean = false) {
        runIntentBatchAnalysis(
            revokeAssist = false, continuing = true, continueToEnd = toEnd, scanDeferred = scanDeferred
        )
    }

    fun changeRules(enabled: Boolean) {
        if (!intentMediaReady() || intentReviewSource == null || saving() ||
            intentBatchProgress != null || enabled == aggressiveRules
        ) return
        aggressiveRules = enabled
        preferences.aggressiveIntentRules = enabled
        recoveredIntentVerdicts = emptyMap()
        localIntentChecks.clear()
        runIntentBatchAnalysis(revokeAssist = false, recheckSelections = true)
    }

    fun viewCard(key: String) {
        if (!inBatch() || intentCardKey == key) return
        intentCardKey = key
        localIntentChecks[key]?.let { persistIntentReview(it, cursorOnly = true) }
    }

    fun select(candidate: IntentCandidate, toggle: Boolean): Boolean {
        if (saving() || !intentMediaReady() || candidate !in intentScan?.checked.orEmpty() ||
            !candidate.verdict.isSelectable
        ) return false
        val key = intentIdentityOf(candidate)
        intentBatchSelectedKeys = if (toggle && key in intentBatchSelectedKeys) {
            intentBatchSelectedKeys - key
        } else {
            intentBatchSelectedKeys + key
        }
        persistIntentReview(candidate)
        return true
    }

    fun selectionSnapshots(): Map<String, IntentSelectionSnapshot> {
        val scan = intentScan ?: return emptyMap()
        return scan.pendingSelections + scan.checked
            .filter { intentIdentityOf(it) in intentBatchSelectedKeys }
            .associate { intentIdentityOf(it) to IntentSelectionSnapshot(it.image) }
    }

    fun clearSelection() { intentBatchSelectedKeys = emptySet() }
    fun removeSubmitted(keys: Set<String>) { intentBatchSelectedKeys -= keys }

    fun background() {
        if (inBatch() || intentOnHome) persistIntentReview()
        if (intentOnHome) {
            intentOnHome = false
            invalidateIntentBatch()
        } else {
            detailedReviewProvider = null
            intentBatchJob?.cancel()
        }
    }

    /**
     * 作废当前批次的一切在途结果。
     *
     * 调用点：关开关、换来源、离开页面、删除 Key。三件事同时做，缺一不可：
     * 1. 代际 +1 → 已经在算的分析即使跑完，`Analysis.stale` 为 true，不会被应用；
     * 2. 取消在途 Job → 尽快停掉原生 OCR 与网络 IO（省电、省流量）；
     * 3. 让共用的文字辅助失效 → 它的 classify 之后一律返回空/过期建议。
     */
    fun cancelIntentAnalysis() {
        runtime.invalidate()
        intentBatchJob?.cancel()
        intentBatchJob = null
        intentBatchAssistant?.invalidate()
        intentBatchAssistant = null
        intentBatchProgress = null
        intentReviewSummary = null
    }

    fun beginIntentAssistBatch() {
        detailedReviewProvider = null
        intentAssistAuth.onRebuild()
        if (preferences.hasPersistentIntentAssistPermission(intentAssistService) &&
            intentAssistKeyStores.getValue(intentAssistService).hasKey()
        ) {
            intentAssistAuth.acknowledgeNotice()
            intentAssistAuth.onUserToggle(true)
        }
        intentAssistRevision++
    }

    fun invalidateIntentBatch() {
        detailedReviewProvider = null
        cancelIntentAnalysis()
        intentScan = null
        // 离开页面 = 这次授权结束
        intentAssistAuth.onRebuild()
        intentAssistRevision++
    }

    fun intentScopeIsCurrent(source: Set<String>?) =
        intentMediaReady() && source != null && source == intentReviewSource &&
            source == preferences.stagedCleanupSourceKeys

    suspend fun refreshIntentReviewCounts(
        source: Set<String>,
        provider: String,
        generation: Int,
        nowMillis: Long
    ): Map<String, IntentReviewSessionStore.Review>? {
        val uncertainImages = localIntentChecks.values.filter {
            it.verdict.recommendation == com.tabula.v3.data.intent.IntentRecommendation.UNCERTAIN
        }.map { it.image }
        val reviews = runtime.store.readReviews(
            source, uncertainImages, IntentTesseractFactory.get(context).engineId, provider, nowMillis
        )
        if (runtime.generation.get() != generation || !intentMediaReady() ||
            source != intentReviewSource || !canRunIntentHere()
        ) return null
        recoveredReviewCounts = recoveredReviewCounts + (provider to IntentReviewSessionStore.ReviewCounts(
            completed = reviews.values.count { it.verdict != null },
            unfinished = reviews.values.count { it.interrupted }
        ))
        return reviews
    }

    fun persistIntentReview(changed: IntentCandidate? = null, cursorOnly: Boolean = false) {
        val sources = intentReviewSource ?: return
        if (!intentScopeIsCurrent(sources)) return
        val scan = intentScan ?: return
        val revision = runtime.persistence.nextRevision()
        val engineId = IntentTesseractFactory.get(context).engineId
        val aggressive = aggressiveRules
        val generation = runtime.generation.get()
        val cursor = intentCardKey
        val selectedKeys = intentBatchSelectedKeys
        // Fully materialize only checkpoints. A tap on a published row carries just one candidate.
        val checked = if (changed == null) localIntentChecks.values.toList() else null
        scope.launch(NonCancellable, start = CoroutineStart.UNDISPATCHED) {
            val result = runtime.persistence.write(revision) {
                if (changed != null) {
                    return@write if (cursorOnly) {
                        runtime.store.saveCursor(sources, changed.image, engineId, aggressive)
                    } else {
                        runtime.store.saveSelection(
                            sources, changed, intentIdentityOf(changed) in selectedKeys, engineId, aggressive
                        )
                    }
                }
                val selected = withContext(Dispatchers.Default) {
                    scan.selectionImages(selectedKeys)
                }
                if (runtime.store.save(sources, checkNotNull(checked), selected, cursor, engineId, aggressive)) {
                    CheckpointResult.SAVED
                } else CheckpointResult.FAILED
            }
            if (generation != runtime.generation.get() || !intentScopeIsCurrent(sources)) return@launch
            when (result) {
                CheckpointResult.NEEDS_SNAPSHOT -> persistIntentReview()
                CheckpointResult.FAILED -> intentSelectionNotice = "进度未保存，请检查存储空间后重试"
                else -> Unit
            }
        }
    }

    fun leaveIntentBatch() {
        intentOnHome = false
        persistIntentReview()
        intentReviewSelected = false
        val selections = selectionSnapshots()
        pausedIntentScan = localIntentChecks.values.takeIf { it.isNotEmpty() }?.let {
            PausedIntentScan(preferences.stagedCleanupSourceKeys, it.toList(), selections)
        }
        invalidateIntentBatch()
        localIntentChecks.clear()
        // 离开后不再保留任何一批的界面状态，避免下次进入看到失效的旧列表
        intentBatch = null
        intentBatchSelectedKeys = emptySet()
        intentSelectionNotice = null
        intentBatchStatus = ""
        intentBatchEngineNote = null
    }

    fun open() {
        if (intentOnHome && intentScopeIsCurrent(intentReviewSource) && intentScan != null) {
            intentOnHome = false
            return
        }
        intentOnHome = false
        // Reset the previous batch's permission while restoring its local checkpoint.
        invalidateIntentBatch()
        intentBatch = null
        intentBatchSelectedKeys = emptySet()
        intentBatchEngineNote = null
        intentBatchStatus = ""
        val paused = pausedIntentScan
        pausedIntentScan = null
        val fresh = currentImages()
        val now = System.currentTimeMillis()
        val sources = preferences.stagedCleanupSourceKeys.toSet()
        val generation = runtime.generation.get()
        intentReviewSource = null
        intentCardKey = null
        restoredIntentCardKey = null
        intentRecoveredCount = 0
        changedIntentMediaKeys = emptySet()
        recoveredReviewCounts = emptyMap()
        recoveredIntentVerdicts = emptyMap()
        intentBatchProgress = IntentBatchProgress.Preparing
        intentBatchJob = scope.launch {
            val saved = runtime.persistence.exclusive {
                if (!runtime.store.activate(sources)) null
                else runtime.store.restore(
                    sources, fresh, IntentTesseractFactory.get(context).engineId, now,
                    activeProvider = intentAssistService.reviewCachePrefix(), aggressive = aggressiveRules
                )
            }
            if (runtime.generation.get() != generation || !intentMediaReady() ||
                sources != preferences.stagedCleanupSourceKeys
            ) return@launch
            intentReviewSource = sources
            val inMemory = paused?.takeIf { it.sourceKeys == sources }
            val checked = saved?.checked ?: resumeLocalIntentChecks(inMemory?.checked.orEmpty(), fresh, now)
            val selections = saved?.selections?.mapValues { IntentSelectionSnapshot(it.value) }
                ?: inMemory?.selections.orEmpty()
            val hadSession = checked.isNotEmpty() || selections.isNotEmpty() || saved?.cursor != null
            intentCardKey = saved?.cursor
            restoredIntentCardKey = saved?.cursor
            intentRecoveredCount = checked.size
            intentSelectionNotice = saved?.protectedSelectionCount?.takeIf { it > 0 }?.let {
                "$it 张照片仍需保留，已从待清单移除"
            }
            changedIntentMediaKeys = saved?.changedMediaKeys.orEmpty()
            recoveredReviewCounts = saved?.reviewCounts.orEmpty()
            recoveredIntentVerdicts = saved?.completedReviews?.get(intentAssistService.reviewCachePrefix()).orEmpty()
            intentBatchProgress = null
            if (!hadSession) {
                rebuildIntentBatch()
            } else {
                restoreLocalIntentBatch(checked, fresh, selections, now, recoveredIntentVerdicts)
                beginIntentAssistBatch()
                if (checked.size < fresh.size || intentAssistAuth.effective) {
                    runIntentBatchAnalysis(
                        revokeAssist = false,
                        continuing = true,
                        continueToEnd = true,
                        refreshAssist = intentAssistAuth.effective
                    )
                }
            }
        }
    }

    fun reanalyzeCurrentBatch(
        undoReceipt: Long? = null,
        retryInterruptedReview: Boolean = false
    ) {
        if (!intentMediaReady() || !inBatch()) return
        val resumed = restoreCurrentLocalChecks(keepLocalScan = true)
        runIntentBatchAnalysis(
            revokeAssist = false,
            continuing = resumed,
            recheckSelections = !resumed,
            refreshAssist = resumed,
            retryInterruptedReview = retryInterruptedReview,
            undoReceipt = undoReceipt
        )
    }

    fun resumeLocalAfterChange(undoReceipt: Long? = null) {
        detailedReviewProvider = null
        intentAssistAuth.onRebuild()
        intentAssistRevision++
        reanalyzeCurrentBatch(undoReceipt)
    }

    /** 批次内容变了（提交 / 长期保留 / 范围变化 / 手动重来）：吊销授权后重建。 */
    fun rebuildIntentBatch(recheckSelections: Boolean = false, undoReceipt: Long? = null) {
        localIntentChecks.clear()
        runIntentBatchAnalysis(revokeAssist = true, recheckSelections = recheckSelections, undoReceipt = undoReceipt)
    }

    fun selectIntentAssistService(service: IntentAssistService) {
        if (service != intentAssistService) detailedReviewProvider = null
        val changed = IntentAssistServiceSwitch.revokeForServiceChange(
            current = intentAssistService,
            next = service,
            // 吊销**只做这一次**：走既有状态机 onRebuild（granted=false、epoch+1、
            // noticeAcknowledged 清掉）。代际号由下面的重算推进，两者分工不重叠，
            // 因此 epoch 每次切换恰好 +1（有测试钉住）。
            onRebuild = {
                intentAssistAuth.onRebuild()
                intentAssistRevision++
            }
        )
        intentAssistService = service
        preferences.intentAssistService = service
        if (!changed) return
        if (preferences.hasPersistentIntentAssistPermission(service) &&
            intentAssistKeyStores.getValue(service).hasKey()
        ) {
            intentAssistAuth.acknowledgeNotice()
            intentAssistAuth.onUserToggle(true)
        }
        Toast.makeText(
            context,
            if (intentAssistAuth.effective) "已切换到 ${service.displayName}，使用已确认的长期授权"
            else "已切换到 ${service.displayName}，文字辅助已关闭",
            Toast.LENGTH_SHORT
        ).show()
        // 作废旧服务的在途请求，再用目标服务当前的授权重算。
        reanalyzeCurrentBatch()
    }

}
