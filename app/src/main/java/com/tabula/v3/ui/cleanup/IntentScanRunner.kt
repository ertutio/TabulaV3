package com.tabula.v3.ui.cleanup

import android.os.SystemClock
import android.util.Log
import com.tabula.v3.BuildConfig
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.intent.INTENT_FIRST_PUBLICATION_OCR_ATTEMPTS
import com.tabula.v3.data.intent.INTENT_SCAN_OCR_BUDGET
import com.tabula.v3.data.intent.IntentBatch
import com.tabula.v3.data.intent.IntentBatchAnalyzer
import com.tabula.v3.data.intent.IntentBatchBuilder
import com.tabula.v3.data.intent.IntentBatchProgress
import com.tabula.v3.data.intent.IntentBatchTimings
import com.tabula.v3.data.intent.IntentScan
import com.tabula.v3.data.intent.IntentScanDebug
import com.tabula.v3.data.intent.IntentTesseractFactory
import com.tabula.v3.data.intent.MAX_INTENT_BATCH
import com.tabula.v3.data.intent.applyRecoveredIntentReviews
import com.tabula.v3.data.intent.fast.FastTextScreening
import com.tabula.v3.data.intent.intentBenchmarkCandidateDigest
import com.tabula.v3.data.intent.intentIdentityOf
import com.tabula.v3.data.intent.resolveSelections
import com.tabula.v3.data.intent.reviewCachePrefix
import com.tabula.v3.logIntentUndoTiming
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun IntentScanSession.manualIntentSegments() =
    BuildConfig.DEBUG && (IntentScanDebug.manualSegments ||
        IntentScanDebug.earlyPublication != null)

internal fun IntentScanSession.runIntentBatchAnalysis(
    revokeAssist: Boolean,
    continuing: Boolean = false,
    recheckSelections: Boolean = false,
    continueToEnd: Boolean = false,
    undoReceipt: Long? = null,
    refreshAssist: Boolean = false,
    retryInterruptedReview: Boolean = false,
    scanDeferred: Boolean = false
) {
    if (!intentScopeIsCurrent(intentReviewSource) || !canRunIntentHere()) return
    val checkpoint = if (continuing) {
        val current = intentScan ?: return
        if (scanDeferred) {
            if (current.deferredImageKeys.isEmpty()) return
            val checkedKeys = current.checked.mapTo(mutableSetOf(), ::intentIdentityOf)
            val images = current.checked.map { it.image } +
                current.images.filterNot { cleanupIdentityKey(it) in checkedKeys }
            current.copy(
                images = images,
                deferredImageKeys = emptySet(),
                scanWithoutPrefilter = true,
                benchmarkCandidateDigest = intentBenchmarkCandidateDigest(images)
            )
        } else current
    } else null
    if (checkpoint != null && !refreshAssist &&
        (intentBatchProgress != null && intentBatchProgress != IntentBatchProgress.Stopped ||
            saving() || checkpoint.processedCount >= checkpoint.images.size)
    ) return
    // Capture the checked version before discarding the old batch.
    val selectionsToRecheck = if (recheckSelections) {
        selectionSnapshots()
    } else {
        emptyMap()
    }
    cancelIntentAnalysis()
    if (recheckSelections) intentBatchSelectedKeys = emptySet()
    if (checkpoint == null) {
        intentScan = null
        intentBatch = null
        intentBatchStatus = ""
    }
    if (revokeAssist) beginIntentAssistBatch()

    intentBatchProgress = if (checkpoint == null) IntentBatchProgress.Preparing
    else IntentBatchProgress.Checking(
        checkpoint.checked.size, checkpoint.images.size, checkpoint.deferredImageKeys.size
    )
    intentBatchEngineNote = null
    val generationAtStart = runtime.generation.get()
    val reviewSource = intentReviewSource
    val assistService = intentAssistService
    val assistKeyStore = intentAssistKeyStores.getValue(assistService)
    val reviewProvider = assistService.reviewCachePrefix()
    val detailed = detailedReviewProvider == assistService
    val aggressive = aggressiveRules
    val changedMedia = changedIntentMediaKeys

    // 辅助授权和在途请求绑定当前服务、批次和有效密钥。
    val allowAssist = (intentAssistAuth.effective || detailed || retryInterruptedReview) && assistKeyStore.hasKey()
    val assistant = if (allowAssist) {
        assistService.createAssistant(context, runtime.generation)
    } else null
    intentBatchAssistant = assistant

    // 已完整检查的本地结果可以直接复用。
    if (refreshAssist && !allowAssist && checkpoint != null && checkpoint.processedCount == checkpoint.images.size) {
        intentBatchProgress = null
        return
    }
    val initialScan = checkpoint?.let {
        if (!refreshAssist) it else it.copy(
            usedTextAssist = allowAssist,
            cacheReader = if (allowAssist) null else runtime.verdictCache.snapshotReader()
        )
    } ?: IntentScan(
        images = currentImages(),
        nowMillis = (if (BuildConfig.DEBUG) IntentScanDebug.decisionTime else null)
            ?: System.currentTimeMillis(),
        timeZone = java.util.TimeZone.getDefault(),
        retainedKeys = preferences.stagedCleanupRetainedIdentityKeys,
        usedTextAssist = allowAssist,
        cacheReader = if (allowAssist) null else runtime.verdictCache.snapshotReader(),
        pendingSelections = selectionsToRecheck
    )
    if (initialScan.images.isNotEmpty()) intentScan = initialScan
    val scanAll = (scanDeferred || continueToEnd || !manualIntentSegments()) && !allowAssist
    val earlyPublication = checkpoint == null && !allowAssist &&
        (!BuildConfig.DEBUG || IntentScanDebug.earlyPublication != false)

    intentBatchJob = scope.launch {
        try {
            var scan = initialScan
            if (scan.images.isEmpty()) {
                if (runtime.generation.get() == generationAtStart) {
                    intentBatch = IntentBatch(emptyList(), emptyList(), emptyList(), emptyList(), 0)
                    intentBatchStatus = "这些来源里没有候选"
                }
                return@launch
            }
            if (BuildConfig.DEBUG && undoReceipt != null) logIntentUndoTiming("intent-rebuild-start", undoReceipt)
            val analyzer = IntentBatchAnalyzer(
                context = context,
                recognizer = IntentTesseractFactory.get(context),
                cache = runtime.verdictCache,
                ocrCache = runtime.ocrCache,
                textAssist = assistant,
                batchGeneration = { runtime.generation.get() },
                // 服务进缓存键：换服务后「证据不足」的那些图必须重新判，
                // 不能复用另一家算出的结论（assistCachePrefix 见该参数注释）。
                assistCachePrefix = reviewProvider
            )
            do {
                val segmentStart = scan
                val ocrBudget = segmentStart.firstSegmentOcrRemaining ?: INTENT_SCAN_OCR_BUDGET
                if (scanAll) {
                    intentBatchProgress = IntentBatchProgress.Checking(
                        scan.checked.size, scan.images.size, scan.deferredImageKeys.size
                    )
                }
                val cachedBefore = scan.benchmarkCandidateDigest?.let {
                    withContext(Dispatchers.Default) { runtime.verdictCache.retainedIdentityKeys() }
                }
                var timings: IntentBatchTimings? = null
                // Local scans allow deferral after publishing a candidate in a prior segment.
                // Assisted scans can publish that first candidate inside the analyzer.
                val prefilterAllowed = !segmentStart.scanWithoutPrefilter &&
                    (allowAssist || segmentStart.checked.any { it.verdict.isSelectable }) &&
                    (!BuildConfig.DEBUG || IntentScanDebug.earlyPublication == null)
                // Keep the next segment waiting until any canceled native call has returned.
                val analysis = runtime.analyzerMutex.withLock {
                    analyzer.analyze(
                        images = scan.images,
                        batchLimit = MAX_INTENT_BATCH,
                        nowMillis = scan.nowMillis,
                        retainedIdentityKeys = scan.retainedKeys,
                        timeZone = scan.timeZone,
                        allowTextAssist = allowAssist,
                        startedGeneration = generationAtStart,
                        onTimings = if (BuildConfig.DEBUG) ({ timings = it }) else null,
                        maxOcrAttempts = ocrBudget.takeUnless { allowAssist },
                        previouslyChecked = segmentStart.checked,
                        cacheReader = segmentStart.cacheReader,
                        publishAfterOcrAttempts = INTENT_FIRST_PUBLICATION_OCR_ATTEMPTS.takeIf { earlyPublication && segmentStart.checked.isEmpty() },
                        publishLocalBeforeAssist = INTENT_FIRST_PUBLICATION_OCR_ATTEMPTS.takeIf { allowAssist },
                        retryInterruptedReview = retryInterruptedReview,
                        detailedReview = detailed,
                        canContinueTextReview = {
                            withContext(Dispatchers.Main.immediate) {
                                canRunIntentHere() && intentScopeIsCurrent(reviewSource) &&
                                    intentAssistService == assistService &&
                                    runtime.generation.get() == generationAtStart
                            }
                        },
                        isTextReviewPhotoEligible = { photo ->
                            withContext(Dispatchers.Main.immediate) { isCurrentHomeReviewPhoto(photo) }
                        },
                        aggressive = aggressive,
                        reviewSession = runtime.store,
                        reviewSource = reviewSource,
                        changedMediaKeys = changedMedia,
                        previouslyDeferred = segmentStart.deferredImageKeys,
                        deferWithoutOcr = if (prefilterAllowed) { image ->
                            val enabled = withContext(Dispatchers.Main.immediate) {
                                fastScreeningEnabled && fastScreeningInstalled
                            }
                            enabled && cleanupIdentityKey(image) !in segmentStart.pendingSelections &&
                                FastTextScreening.shouldDefer(context, image)
                        } else null,
                        onLocalChecked = { candidate ->
                            withContext(Dispatchers.Main.immediate) {
                                if (runtime.generation.get() == generationAtStart) {
                                    localIntentChecks[intentIdentityOf(candidate)] = candidate
                                }
                            }
                        },
                        onPartialResult = { partial, commit ->
                            withContext(Dispatchers.Main.immediate) {
                                commit {
                                    if (!allowAssist) {
                                        intentBatchProgress = IntentBatchProgress.Checking(
                                            partial.checkedCandidates.size, segmentStart.images.size,
                                            partial.deferredImageKeys.size
                                        )
                                    }
                                    scan = publish(scan, allowAssist, partial, segmentStart,
                                        if (allowAssist) null else ocrBudget - partial.ocrAttemptCount)
                                }
                            }
                        },
                        onCompleteResult = { completed, commit ->
                            withContext(Dispatchers.Main.immediate) {
                                val accepted = commit { scan = publish(scan, allowAssist, completed, segmentStart) }
                                if (allowAssist && accepted) persistIntentReview()
                                accepted
                            }
                        }
                    ) { progress ->
                        withContext(Dispatchers.Main.immediate) {
                            if (runtime.generation.get() == generationAtStart) {
                                intentBatchProgress = if (progress is IntentBatchProgress.Checking) {
                                    progress.copy(
                                        ocrAttempts = segmentStart.ocrAttempts + (progress.ocrAttempts ?: 0),
                                        reused = segmentStart.cacheHits + (progress.reused ?: 0)
                                    )
                                } else progress
                                if (progress is IntentBatchProgress.ReviewingText) intentReviewSummary = progress
                            }
                        }
                    }
                }
                // 代际不符 = 用户已经换了批/关了开关/离开了页面：**丢弃**，不写界面
                if (analysis.stale || runtime.generation.get() != generationAtStart) {
                    return@launch
                }
                if (BuildConfig.DEBUG) {
                    val cacheEvidence = cachedBefore?.let {
                        withContext(Dispatchers.Default) {
                            val cachedAfter = runtime.verdictCache.retainedIdentityKeys()
                            " cacheCapacity=${runtime.verdictCache.maxEntries} assist=$allowAssist" +
                                " candidateDigest=${scan.benchmarkCandidateDigest}" +
                                " cachedBefore=${it.size} cachedAfter=${cachedAfter.size}" +
                                " cacheAdded=${(cachedAfter - it).size} cacheEvicted=${(it - cachedAfter).size}"
                        }
                    }.orEmpty()
                    if (runtime.generation.get() != generationAtStart) return@launch
                    Log.i(
                        "IntentBatchBenchmark",
                        "finished=${SystemClock.elapsedRealtime()} " +
                            "analyzerMs=${analysis.elapsedMillis} attempts=${analysis.ocrAttemptCount} " +
                            "hits=${analysis.usedCacheCount} decoded=${timings?.decodedSizes?.size ?: 0} " +
                            "decodeNanos=${timings?.decodeNanos ?: 0} recognitionNanos=${timings?.nativeRecognitionNanos ?: 0} " +
                            "checked=${analysis.checkedCandidates.size} total=${scan.images.size}" + cacheEvidence +
                            " deferred=${analysis.deferredImageKeys.size}"
                    )
                }
                intentBatchEngineNote = analysis.engineNote
                if (!analysis.engineAvailable) return@launch
            } while (scanAll && scan.processedCount < scan.images.size &&
                runtime.generation.get() == generationAtStart && intentMediaReady())
            if (reviewSource != null && scan.processedCount == scan.images.size) {
                val reviews = refreshIntentReviewCounts(
                    reviewSource, reviewProvider, generationAtStart, scan.nowMillis
                )
                if (!allowAssist && reviews != null) {
                    recoveredIntentVerdicts = reviews.mapNotNull { (key, review) ->
                        review.verdict?.let { key to it }
                    }.toMap()
                    val visible = applyRecoveredIntentReviews(scan.checked, recoveredIntentVerdicts)
                    val selectable = visible.filter { it.verdict.isSelectable }
                        .mapTo(mutableSetOf(), ::intentIdentityOf)
                    intentBatchSelectedKeys = intentBatchSelectedKeys.intersect(selectable)
                    intentScan = scan.copy(checked = visible)
                    intentBatch = IntentBatchBuilder.assembleCandidates(visible, MAX_INTENT_BATCH)
                    persistIntentReview()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("TabulaApp", "Intent batch analysis failed", e)
            if (runtime.generation.get() == generationAtStart) {
                intentBatchEngineNote = "本地识别没能完成，先不排序"
            }
        } finally {
            if (BuildConfig.DEBUG && undoReceipt != null) logIntentUndoTiming("intent-rebuild-end", undoReceipt)
            if (runtime.generation.get() == generationAtStart) {
                intentBatchProgress = null
            }
        }
    }
}

private fun IntentScanSession.publish(
    scan: IntentScan,
    allowAssist: Boolean,
    analysis: IntentBatchAnalyzer.Analysis,
    segmentStart: IntentScan,
    firstSegmentOcrRemaining: Int? = null
): IntentScan {
    val visibleChecks = if (allowAssist || recoveredIntentVerdicts.isEmpty()) analysis.checkedCandidates
    else applyRecoveredIntentReviews(analysis.checkedCandidates, recoveredIntentVerdicts)
    val selection = scan.resolveSelections(visibleChecks, intentBatchSelectedKeys)
    val updatedScan = scan.copy(
        checked = visibleChecks,
        deferredImageKeys = analysis.deferredImageKeys,
        pendingSelections = selection.pending,
        ocrAttempts = segmentStart.ocrAttempts + analysis.ocrAttemptCount,
        cacheHits = segmentStart.cacheHits + analysis.usedCacheCount,
        elapsedMillis = segmentStart.elapsedMillis + analysis.elapsedMillis,
        firstSegmentOcrRemaining = firstSegmentOcrRemaining
    )
    intentBatch = if (visibleChecks === analysis.checkedCandidates) analysis.batch
    else IntentBatchBuilder.assembleCandidates(visibleChecks, MAX_INTENT_BATCH)
    intentScan = updatedScan
    if (selection.removed > 0) {
        intentSelectionNotice = "${selection.removed} 张已选照片无法继续提交，已取消勾选"
    }
    intentBatchSelectedKeys = selection.keys
    intentBatchStatus = buildString {
        append("本地识别 ${updatedScan.ocrAttempts} 张")
        if (updatedScan.cacheHits > 0) append("，复用缓存 ${updatedScan.cacheHits} 张")
        if (analysis.assistRequestCount > 0) append("，文字辅助 ${analysis.assistRequestCount} 次")
        append("，用时 ${updatedScan.elapsedMillis} ms")
    }
    if (BuildConfig.DEBUG && IntentScanDebug.earlyPublication != null) {
        val selectable = analysis.batch.ordered.size + analysis.batch.uncertain.size
        Log.i("IntentBatchBenchmark", "publication=${updatedScan.ocrAttempts} " +
            "selectable=$selectable early=${firstSegmentOcrRemaining != null}")
    }
    if (!allowAssist || intentReviewSummary == null) persistIntentReview()
    return updatedScan
}
