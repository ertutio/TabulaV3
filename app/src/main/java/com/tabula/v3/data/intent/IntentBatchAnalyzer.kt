package com.tabula.v3.data.intent

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.tabula.v3.data.model.ImageFile
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

sealed interface IntentBatchProgress {
    data object Preparing : IntentBatchProgress
    data class Checking(val checked: Int, val total: Int) : IntentBatchProgress
    data object Organizing : IntentBatchProgress
    data class OrganizingChecked(val checked: Int) : IntentBatchProgress
    data class ReviewingText(
        val completed: Int,
        val total: Int,
        val waitingIdentities: Set<String>,
        val failed: Int
    ) : IntentBatchProgress
    data object Stopped : IntentBatchProgress
}

data class IntentBatchTimings(
    val initializationNanos: Long,
    val decodeNanos: Long,
    val nativeRecognitionNanos: Long,
    val cacheWriteNanos: Long,
    val decodedSizes: List<Pair<Int, Int>>
)

/**
 * 「按整理目的凑一批图」的编排层：把暂存清理已经筛好的候选 → OCR → 规则 → 可选文字辅助 → 排序。
 *
 * 与其它模块的分工（尽量不重叠，减少并行开发冲突）：
 * - **不做全库扫描**：范围由调用方给定（暂存清理来源 + 用户勾选）。
 * - **不碰回收站/偏好/原图**：这里只读 URI 解码位图做 OCR，结果只用于排序与解释。
 * - **不做连拍/去重/随机漫步**：那些入口完全不受影响。
 *
 * 缓存：每张图判定结果按「媒体内容 + 规则版本 + 引擎版本 + 辅助开关」缓存，
 * 命中缓存就不再解码图片（省电、省时间）。缓存里只有分类与脱敏理由。
 *
 * 失败处理：
 * - 单张解码失败/OCR 失败 → 该张记成 [IntentCategory.UNCERTAIN]（不删除、不阻塞整批）；
 * - OCR 引擎不可用 → 整批直接返回空批次并带原因，界面据此如实说明；
 * - 权限撤回导致读不到 → 记为该张不确定，调用方下一次媒体快照刷新时自然把它移出候选。
 */
class IntentBatchAnalyzer(
    private val context: Context,
    private val recognizer: TextRecognizer,
    private val cache: IntentVerdictCache,
    private val textAssist: TextAssist? = null,
    /**
     * 批次代际号。上层每开一个新批次就 +1；分析结束时若代际已变，
     * 本次结果**整体作废**，不会写回界面或缓存。
     *
     * 这是「旧结果不得覆盖新批次」的最后一层：即使 OCR/网络都已返回，
     * 只要代际不符，结果就被丢弃。
     */
    private val batchGeneration: () -> Int = { 0 },
    /**
     * 文字辅助的**服务标识**，进缓存键（`assistTag`）。
     *
     * 为什么必须进键：同一个批次换成另一个服务后，「证据不足」的那些图会被重新判断；
     * 旧服务的判定不能拿来当新服务的结果——那样用户切了服务却看不到任何变化，
     * 而且缓存里会留下一条无法解释为何如此的结果。
     *
     * 默认 "assist"，于是 #95 的缓存键（`assist-on` / `assist-off`）**逐字不变**，
     * 老用户升级后不丢已有缓存；OpenCode Go 传 "assist-opencode-go"。
     */
    private val assistCachePrefix: String = "assist",
    private val ocrCache: IntentOcrCache? = null
) {

    /** 一次分析的结果。 */
    data class Analysis(
        val batch: IntentBatch,
        val engineAvailable: Boolean,
        val engineNote: String?,
        val usedCacheCount: Int,
        val ocrAttemptCount: Int,
        val assistRequestCount: Int,
        val elapsedMillis: Long,
        /** 结果是否已过期（代际不符）。为 true 时调用方不得应用它。 */
        val stale: Boolean = false,
        /** Checked candidates in scan order, including rows outside the display limit. */
        val checkedCandidates: List<IntentCandidate> = emptyList()
    )

    /**
     * 分析一批候选。
     *
     * @param images 暂存清理给出的候选（已限定范围并扣除保留/跳过/已回收）
     * @param batchLimit 这一批最多凑多少张高置信候选
     * @param retainedIdentityKeys 长期保留集合（双保险）
     * @param allowTextAssist 用户是否**在本批次**主动启用了文字辅助
     */
    suspend fun analyze(
        images: List<ImageFile>,
        batchLimit: Int,
        nowMillis: Long,
        retainedIdentityKeys: Set<String> = emptySet(),
        allowTextAssist: Boolean = false,
        timeZone: TimeZone = TimeZone.getDefault(),
        startedGeneration: Int = batchGeneration(),
        onTimings: ((IntentBatchTimings) -> Unit)? = null,
        maxOcrAttempts: Int? = null,
        previouslyChecked: List<IntentCandidate> = emptyList(),
        cacheReader: ((String, String, String, String, Long) -> IntentVerdict?)? = null,
        publishAfterOcrAttempts: Int? = null,
        onPartialResult: (suspend (Analysis, commit: (() -> Unit) -> Boolean) -> Boolean)? = null,
        onCompleteResult: (suspend (Analysis, commit: (() -> Unit) -> Boolean) -> Boolean)? = null,
        publishLocalBeforeAssist: Int? = null,
        onLocalChecked: (suspend (IntentCandidate) -> Unit)? = null,
        retryInterruptedReview: Boolean = false,
        onProgress: (suspend (IntentBatchProgress) -> Unit)? = null
    ): Analysis = withContext(Dispatchers.Default) {
        val startedAt = System.currentTimeMillis()
        val assistEnabled = allowTextAssist && textAssist?.isEnabled == true
        val localTag = "$assistCachePrefix-off"
        val assistedTag = "$assistCachePrefix-on"
        val pendingTag = "$assistCachePrefix-pending"

        require(maxOcrAttempts == null || (maxOcrAttempts > 0 && !assistEnabled))
        require(publishAfterOcrAttempts == null ||
            (onPartialResult != null && maxOcrAttempts != null && publishAfterOcrAttempts in 1 until maxOcrAttempts))
        require(previouslyChecked.size <= images.size)
        val readCache = cacheReader ?: cache::read
        val inputs = mutableListOf<IntentCandidateInput>()
        val cacheableFingerprints = mutableMapOf<Int, String>()
        var cachedCount = 0
        var ocrCount = 0
        var assistCount = 0
        val timings = onTimings?.let { Timings() }
        var classifiedPrefix = emptyList<IntentBatchBuilder.Classified>()

        fun classify(fromIndex: Int) = IntentBatchBuilder.classifyAll(
            candidates = inputs.subList(fromIndex, inputs.size),
            nowMillis = nowMillis,
            timeZone = timeZone,
            retainedIdentityKeys = retainedIdentityKeys
        )

        fun result(
            refined: List<IntentBatchBuilder.Classified>,
            checkedPrefix: List<IntentCandidate> = previouslyChecked
        ): Analysis {
            val checked = checkedPrefix + refined.map { it.toCandidate() }
            return Analysis(
                batch = IntentBatchBuilder.assembleCandidates(checked, batchLimit),
                engineAvailable = true,
                engineNote = null,
                usedCacheCount = cachedCount,
                ocrAttemptCount = ocrCount,
                assistRequestCount = assistCount,
                elapsedMillis = System.currentTimeMillis() - startedAt,
                checkedCandidates = checked
            )
        }

        val analysisContext = currentCoroutineContext()
        suspend fun publishResult(
            analysis: Analysis,
            refined: List<IntentBatchBuilder.Classified>,
            publish: (suspend (Analysis, commit: (() -> Unit) -> Boolean) -> Boolean)?
        ) {
            // Refinement preserves input order. Assembly truncates some rows for display.
            val writes = refined.mapIndexedNotNull { index, item ->
                cacheableFingerprints[index]?.let { fingerprint ->
                    IntentVerdictCache.Write(IntentBatchBuilder.cleanupIdentity(item.input.image), item.verdict, fingerprint)
                }
            }
            while (batchGeneration() == startedGeneration) {
                analysisContext.ensureActive()
                val prepareStart = System.nanoTime()
                val prepared = writes.takeIf { it.isNotEmpty() }?.let {
                    cache.prepareWriteBatch(it, recognizer.engineId, localTag)
                }
                if (prepared != null) timings?.let { it.cacheWriteNanos += System.nanoTime() - prepareStart }
                // MainActivity advances the generation under this same lock. Only apply and
                // publish run in that critical section, without a suspension between them.
                val commit: (() -> Unit) -> Boolean = { publishCheckpoint ->
                    synchronized(cache) {
                        analysisContext.ensureActive()
                        if (batchGeneration() != startedGeneration) {
                            false
                        } else {
                            val applyStart = System.nanoTime()
                            val applied = prepared == null || cache.applyPreparedWrite(prepared) {
                                analysisContext.ensureActive()
                            }
                            if (prepared != null) timings?.let { it.cacheWriteNanos += System.nanoTime() - applyStart }
                            if (applied) publishCheckpoint()
                            applied
                        }
                    }
                }
                if (publish?.invoke(analysis, commit) ?: commit {}) return
                // A concurrent cache writer changed the snapshot. Retry preparation on Default.
            }
        }

        fun staleAnalysis() = Analysis(
            batch = IntentBatch(emptyList(), emptyList(), emptyList(), emptyList(), batchLimit),
            engineAvailable = true,
            engineNote = null,
            usedCacheCount = cachedCount,
            ocrAttemptCount = ocrCount,
            assistRequestCount = assistCount,
            elapsedMillis = System.currentTimeMillis() - startedAt,
            stale = true
        )

        if (batchGeneration() != startedGeneration) return@withContext staleAnalysis()
        val initializationStart = timings?.let { System.nanoTime() }
        val engineAvailable = (previouslyChecked.isNotEmpty() && previouslyChecked.size == images.size) || recognizer.isAvailable
        if (timings != null && initializationStart != null) {
            timings.initializationNanos = System.nanoTime() - initializationStart
        }
        if (!engineAvailable) {
            return@withContext Analysis(
                batch = IntentBatch(emptyList(), emptyList(), emptyList(), emptyList(), batchLimit),
                engineAvailable = false,
                engineNote = "本地 OCR 不可用，先不排序",
                usedCacheCount = 0,
                ocrAttemptCount = 0,
                assistRequestCount = 0,
                elapsedMillis = 0,
                stale = batchGeneration() != startedGeneration
            )
        }

        var lastProgressAt = SystemClock.elapsedRealtime()
        suspend fun publishChecked(checked: Int, initial: Boolean = false) {
            if (onProgress == null || batchGeneration() != startedGeneration) return
            val now = SystemClock.elapsedRealtime()
            if (initial || checked <= 1 || checked == images.size || now - lastProgressAt >= 200L) {
                onProgress(IntentBatchProgress.Checking(checked, images.size))
                lastProgressAt = now
            }
        }

        publishChecked(previouslyChecked.size, initial = true)
        // Local previews are provisional and must never populate an assisted verdict cache.
        suspend fun publishLocal(classified: List<IntentBatchBuilder.Classified>) {
            if (classified.any { it.verdict.recommendation.isCleanable }) {
                publishResult(result(classified), emptyList(), onPartialResult)
            }
        }

        suspend fun checkpointLatest() {
            if (onLocalChecked != null) {
                val local = classify(inputs.lastIndex).single().toCandidate()
                if (!local.verdict.assistantUsed) onLocalChecked(local)
            }
        }

        for (index in previouslyChecked.size until images.size) {
            if (assistEnabled && inputs.size == publishLocalBeforeAssist) {
                classifiedPrefix = classify(fromIndex = 0)
                publishLocal(classifiedPrefix)
            }
            val image = images[index]
            ensureActive()
            if (batchGeneration() != startedGeneration) return@withContext staleAnalysis()
            val identity = IntentBatchBuilder.cleanupIdentity(image)
            val fingerprint = IntentVerdictCache.mediaFingerprint(
                image.volumeName, image.id, image.size, image.dateModified
            )
            val cached = readCache(identity, fingerprint, recognizer.engineId, localTag, nowMillis)
            if (cached != null) {
                cachedCount++
                inputs += IntentCandidateInput(
                    image = image,
                    savedAtMillis = image.dateAdded,
                    ocrLines = emptyList(),
                    ocrConfidence = cached.ocrConfidence,
                    precomputedVerdict = cached
                )
                checkpointLatest()
                publishChecked(index + 1)
                continue
            }
            val remembered = ocrCache?.let {
                withContext(Dispatchers.IO) { it.read(recognizer.engineId, fingerprint) }
            }
            if (remembered == null && maxOcrAttempts != null && ocrCount == maxOcrAttempts) break
            val ocr = remembered ?: runCatching { recognizeOne(image, timings) }.getOrElse { error ->
                if (error is CancellationException) throw error
                OcrResult.Failed(error.javaClass.simpleName)
            }
            if (remembered == null) {
                ocrCount++
                ensureActive()
                if (batchGeneration() != startedGeneration) return@withContext staleAnalysis()
                if (ocrCache != null) withContext(Dispatchers.IO) {
                    ocrCache.write(recognizer.engineId, fingerprint, ocr) {
                        analysisContext.ensureActive()
                        batchGeneration() == startedGeneration
                    }
                }
            } else {
                cachedCount++
            }
            // Retention is batch context, and its protective override isn't part of the cache key.
            if ((ocr is OcrResult.Success || ocr == OcrResult.Empty) && identity !in retainedIdentityKeys) {
                cacheableFingerprints[inputs.size] = fingerprint
            }
            val (lines, confidence) = when (ocr) {
                is OcrResult.Success -> ocr.lines to ocr.meanConfidence
                OcrResult.Empty -> emptyList<String>() to 0f
                is OcrResult.Failed -> emptyList<String>() to 0f
                is OcrResult.Unavailable -> {
                    return@withContext Analysis(
                        batch = IntentBatch(emptyList(), emptyList(), emptyList(), emptyList(), batchLimit),
                        engineAvailable = false,
                        engineNote = ocr.reason,
                        usedCacheCount = cachedCount,
                        ocrAttemptCount = ocrCount,
                        assistRequestCount = 0,
                        elapsedMillis = System.currentTimeMillis() - startedAt,
                        stale = batchGeneration() != startedGeneration
                    )
                }
            }
            inputs += IntentCandidateInput(
                image = image,
                savedAtMillis = image.dateAdded,
                ocrLines = lines,
                ocrConfidence = confidence
            )
            if (ocr is OcrResult.Success || ocr == OcrResult.Empty) checkpointLatest()
            publishChecked(index + 1)
            if (remembered == null && ocrCount == publishAfterOcrAttempts && index + 1 < images.size) {
                ensureActive()
                if (batchGeneration() != startedGeneration) return@withContext staleAnalysis()
                classifiedPrefix = classify(fromIndex = 0)
                if (classifiedPrefix.any { it.verdict.recommendation.isCleanable }) {
                    val partial = result(classifiedPrefix)
                    publishResult(partial, classifiedPrefix, onPartialResult)
                }
            }
        }

        ensureActive()
        if (batchGeneration() != startedGeneration) return@withContext staleAnalysis()
        onProgress?.invoke(
            if (onCompleteResult == null) IntentBatchProgress.Organizing
            else IntentBatchProgress.OrganizingChecked(previouslyChecked.size + inputs.size)
        )
        val classified = classifiedPrefix + classify(fromIndex = classifiedPrefix.size)
        var analysis = result(classified)
        if (assistEnabled) {
            publishResult(analysis, classified, onPartialResult)
            val reviewed = analysis.checkedCandidates.toMutableList()
            val pending = linkedMapOf<String, Pair<Int, IntentTextSanitizer.SanitizedSnippet>>()
            var completed = 0
            var failed = 0
            reviewed.forEachIndexed { index, candidate ->
                ensureActive()
                if (batchGeneration() != startedGeneration) return@withContext staleAnalysis()
                val identity = IntentBatchBuilder.cleanupIdentity(candidate.image)
                if (candidate.verdict.recommendation != IntentRecommendation.UNCERTAIN ||
                    identity in retainedIdentityKeys
                ) return@forEachIndexed
                val fingerprint = IntentOcrCache.fingerprint(candidate.image)
                val cached = cache.read(identity, fingerprint, recognizer.engineId, assistedTag, nowMillis)
                if (cached?.assistantUsed == true) {
                    reviewed[index] = candidate.copy(verdict = cached)
                    completed++
                    return@forEachIndexed
                }
                val fromInput = classified.getOrNull(index - previouslyChecked.size)?.input?.ocrLines.orEmpty()
                val lines = fromInput.ifEmpty {
                    val remembered = withContext(Dispatchers.IO) {
                        ocrCache?.read(recognizer.engineId, fingerprint)
                    }
                    (remembered as? OcrResult.Success)?.lines.orEmpty()
                }
                val snippet = IntentTextSanitizer.sanitizeForAssistant(lines)
                if (snippet.sendable) {
                    if (!retryInterruptedReview &&
                        cache.read(identity, fingerprint, recognizer.engineId, pendingTag, nowMillis) != null
                    ) {
                        // The provider might already have accepted the interrupted request.
                        completed++
                        failed++
                    } else {
                        pending[identity] = index to snippet
                    }
                }
            }
            val total = completed + pending.size

            suspend fun publishReview() {
                if (batchGeneration() != startedGeneration) return
                val snapshot = result(emptyList(), reviewed.toList())
                publishResult(snapshot, emptyList(), onPartialResult)
                onProgress?.invoke(IntentBatchProgress.ReviewingText(completed, total, pending.keys.toSet(), failed))
            }

            fun storeReviewState(candidate: IntentCandidate, verdict: IntentVerdict, tag: String): Boolean {
                val identity = IntentBatchBuilder.cleanupIdentity(candidate.image)
                val fingerprint = IntentOcrCache.fingerprint(candidate.image)
                val prepared = cache.prepareWriteBatch(
                    listOf(IntentVerdictCache.Write(identity, verdict, fingerprint)), recognizer.engineId, tag
                )
                return synchronized(cache) {
                    analysisContext.ensureActive()
                    if (batchGeneration() != startedGeneration) return@synchronized false
                    if (!cache.applyPreparedWrite(prepared)) {
                        cache.write(identity, verdict, fingerprint, recognizer.engineId, tag)
                    }
                    true
                }
            }

            publishReview()
            while (pending.isNotEmpty()) {
                val (identity, work) = pending.entries.first()
                val (index, snippet) = work
                val candidate = reviewed[index]
                if (!storeReviewState(candidate, candidate.verdict, pendingTag)) return@withContext staleAnalysis()
                assistCount++
                val suggestion = checkNotNull(textAssist).classify(snippet)
                ensureActive()
                if (batchGeneration() != startedGeneration || suggestion.stale) return@withContext staleAnalysis()
                if (suggestion.completed) {
                    val verdict = IntentBatchBuilder.applyAssist(candidate.verdict, suggestion)
                    if (!storeReviewState(candidate, verdict, assistedTag)) return@withContext staleAnalysis()
                    reviewed[index] = candidate.copy(verdict = verdict)
                } else {
                    failed++
                }
                pending.remove(identity)
                completed++
                publishReview()
            }
            analysis = result(emptyList(), reviewed)
        }

        // 代际已变（用户换批/关开关/离开页面）：本次结果整体作废，
        // 既不写缓存也不交给界面。
        ensureActive()
        if (batchGeneration() != startedGeneration) return@withContext staleAnalysis()

        // Write the whole uninterrupted segment in scan order, including any early prefix.
        publishResult(analysis, if (assistEnabled) emptyList() else classified, onCompleteResult)
        if (batchGeneration() != startedGeneration) return@withContext staleAnalysis()

        if (timings != null) onTimings?.invoke(timings.finish())
        analysis
    }

    /** 撤回权限 / 文件已删除时让该张的缓存立刻失效。 */
    fun invalidate(images: Collection<ImageFile>) {
        images.forEach { cache.invalidate(IntentBatchBuilder.cleanupIdentity(it)) }
    }

    private suspend fun recognizeOne(image: ImageFile, timings: Timings?): OcrResult {
        val decodeStart = timings?.let { System.nanoTime() }
        val decoded: Bitmap? = try {
            TesseractTextRecognizer.decodeForOcr(context, image.uri)
        } catch (e: SecurityException) {
            null
        }
        if (timings != null && decodeStart != null) timings.decodeNanos += System.nanoTime() - decodeStart
        val bitmap = decoded ?: return OcrResult.Failed("decode")
        return try {
            currentCoroutineContext().ensureActive()
            timings?.decodedSizes?.add(bitmap.width to bitmap.height)
            if (timings != null && recognizer is TesseractTextRecognizer) {
                recognizer.recognize(bitmap) { timings.nativeRecognitionNanos += it }
            } else {
                recognizer.recognize(bitmap)
            }
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private class Timings {
        var initializationNanos = 0L
        var decodeNanos = 0L
        var nativeRecognitionNanos = 0L
        var cacheWriteNanos = 0L
        val decodedSizes = mutableListOf<Pair<Int, Int>>()

        fun finish() = IntentBatchTimings(
            initializationNanos, decodeNanos, nativeRecognitionNanos, cacheWriteNanos, decodedSizes.toList()
        )
    }
}

/** 已展示的全部候选（含被保护的），用于界面统计和操作。 */
fun IntentBatch.allCandidates(): List<IntentCandidate> =
    recommended + lowerPriority + uncertain + excluded
