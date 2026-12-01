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
    private val assistCachePrefix: String = "assist"
) {

    internal var experimentRun: IntentOcrExperiment.Run? = null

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
        onProgress: (suspend (IntentBatchProgress) -> Unit)? = null
    ): Analysis = withContext(Dispatchers.Default) {
        val startedAt = System.currentTimeMillis()
        val assistEnabled = allowTextAssist && textAssist?.isEnabled == true
        val assistTag = if (assistEnabled) "$assistCachePrefix-on" else "$assistCachePrefix-off"

        require(maxOcrAttempts == null || (maxOcrAttempts > 0 && !assistEnabled))
        require(previouslyChecked.size <= images.size)
        val experiment = experimentRun
        require(experiment == null || (!assistEnabled && cacheReader != null))
        val readCache = cacheReader ?: cache::read
        val inputs = mutableListOf<IntentCandidateInput>()
        val cacheableFingerprints = mutableMapOf<Int, String>()
        var cachedCount = 0
        var ocrCount = 0
        var assistCount = 0
        val timings = onTimings?.let { Timings() }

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
        val engineAvailable = experiment?.initialize() ?: recognizer.isAvailable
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
        suspend fun publishChecked(checked: Int) {
            if (onProgress == null || batchGeneration() != startedGeneration) return
            val now = SystemClock.elapsedRealtime()
            if (checked <= 1 || checked == images.size || now - lastProgressAt >= 200L) {
                onProgress(IntentBatchProgress.Checking(checked, images.size))
                lastProgressAt = now
            }
        }

        fun fingerprintOf(image: ImageFile) = IntentVerdictCache.mediaFingerprint(
            image.volumeName, image.id, image.size, image.dateModified
        )
        fun readVerdict(identity: String, fingerprint: String) =
            readCache(identity, fingerprint, recognizer.engineId, assistTag, nowMillis)

        var prefetchedIndex = -1
        var prefetched: IntentOcrExperiment.Sample? = null

        publishChecked(previouslyChecked.size)
        for (index in previouslyChecked.size until images.size) {
            val image = images[index]
            ensureActive()
            if (batchGeneration() != startedGeneration) return@withContext staleAnalysis()
            val identity = IntentBatchBuilder.cleanupIdentity(image)
            val fingerprint = fingerprintOf(image)
            val cached = readVerdict(identity, fingerprint)
            if (cached != null) {
                cachedCount++
                inputs += IntentCandidateInput(
                    image = image,
                    savedAtMillis = image.dateAdded,
                    ocrLines = emptyList(),
                    ocrConfidence = cached.ocrConfidence,
                    precomputedVerdict = cached
                )
                publishChecked(index + 1)
                continue
            }
            if (maxOcrAttempts != null && ocrCount == maxOcrAttempts) break
            val ocr = runCatching {
                if (experiment == null) {
                    recognizeOne(image, recognizer, observe = timings?.let { it::record })
                } else {
                    val sample = if (prefetchedIndex == index) {
                        checkNotNull(prefetched).also {
                            prefetchedIndex = -1
                            prefetched = null
                        }
                    } else {
                        val secondIndex = if (experiment.session.parallelism == 2 &&
                            (maxOcrAttempts == null || ocrCount + 1 < maxOcrAttempts)
                        ) {
                            ((index + 1) until images.size).firstOrNull { next ->
                                val candidate = images[next]
                                readVerdict(IntentBatchBuilder.cleanupIdentity(candidate), fingerprintOf(candidate)) == null
                            }
                        } else null
                        if (secondIndex == null) {
                            recognizeExperiment(experiment, 1, image)
                        } else {
                            val (first, second) = orderedOcrPair(
                                first = { recognizeExperiment(experiment, 1, image) },
                                second = { recognizeExperiment(experiment, 2, images[secondIndex]) }
                            )
                            prefetchedIndex = secondIndex
                            prefetched = second
                            first
                        }
                    }
                    ensureActive()
                    experiment.ensureOpen()
                    if (batchGeneration() != startedGeneration) return@withContext staleAnalysis()
                    timings?.record(sample)
                    experiment.session.onSample(sample)
                    sample.result
                }
            }.getOrElse { error ->
                if (error is CancellationException) throw error
                OcrResult.Failed(error.javaClass.simpleName)
            }
            ocrCount++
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
            publishChecked(index + 1)
        }

        ensureActive()
        if (batchGeneration() != startedGeneration) return@withContext staleAnalysis()
        onProgress?.invoke(IntentBatchProgress.Organizing)
        val classified = IntentBatchBuilder.classifyAll(
            candidates = inputs,
            nowMillis = nowMillis,
            timeZone = timeZone,
            retainedIdentityKeys = retainedIdentityKeys
        )
        val countingAssist = if (assistEnabled) {
            CountingAssist(textAssist!!) { assistCount++ }
        } else {
            null
        }
        val refined = IntentBatchBuilder.refineWithAssist(classified, countingAssist)
        val checkedCandidates = previouslyChecked + refined.map { it.toCandidate() }
        val batch = IntentBatchBuilder.assembleCandidates(checkedCandidates, batchLimit)
        val elapsed = System.currentTimeMillis() - startedAt

        // 代际已变（用户换批/关开关/离开页面）：本次结果整体作废，
        // 既不写缓存也不交给界面。
        ensureActive()
        if (batchGeneration() != startedGeneration) return@withContext staleAnalysis()

        val cacheWriteStart = timings?.takeIf { cacheableFingerprints.isNotEmpty() }
            ?.let { System.nanoTime() }
        // Refinement preserves input order. Assembly truncates some rows for display.
        val writes = refined.mapIndexedNotNull { index, item ->
            cacheableFingerprints[index]?.let { fingerprint ->
                IntentVerdictCache.Write(IntentBatchBuilder.cleanupIdentity(item.input.image), item.verdict, fingerprint)
            }
        }
        if (writes.isNotEmpty()) {
            // MainActivity advances the generation under this same lock.
            synchronized(cache) {
                ensureActive()
                if (batchGeneration() != startedGeneration) return@withContext staleAnalysis()
                if (experiment == null) {
                    cache.writeBatch(writes, recognizer.engineId, assistTag) { ensureActive() }
                } else {
                    experiment.whileOpen {
                        cache.writeBatch(writes, recognizer.engineId, assistTag) { ensureActive() }
                    }
                }
            }
            if (timings != null && cacheWriteStart != null) {
                timings.cacheWriteNanos = System.nanoTime() - cacheWriteStart
            }
        }

        if (timings != null) onTimings?.invoke(timings.finish())
        Analysis(
            batch = batch,
            engineAvailable = true,
            engineNote = null,
            usedCacheCount = cachedCount,
            ocrAttemptCount = ocrCount,
            assistRequestCount = assistCount,
            elapsedMillis = elapsed,
            checkedCandidates = checkedCandidates
        )
    }

    /** 撤回权限 / 文件已删除时让该张的缓存立刻失效。 */
    fun invalidate(images: Collection<ImageFile>) {
        images.forEach { cache.invalidate(IntentBatchBuilder.cleanupIdentity(it)) }
    }

    private suspend fun recognizeExperiment(
        run: IntentOcrExperiment.Run, worker: Int, image: ImageFile
    ): IntentOcrExperiment.Sample = run.recognize(worker) { engine ->
        var sample: IntentOcrExperiment.Sample? = null
        recognizeOne(image, engine, worker, beforeRecognition = run::ensureOpen) { sample = it }
        checkNotNull(sample)
    }

    private suspend fun recognizeOne(
        image: ImageFile,
        engine: TextRecognizer,
        worker: Int = 0,
        beforeRecognition: (() -> Unit)? = null,
        observe: ((IntentOcrExperiment.Sample) -> Unit)?
    ): OcrResult {
        val decodeStart = if (observe == null) 0L else System.nanoTime()
        val bitmap: Bitmap? = try {
            TesseractTextRecognizer.decodeForOcr(context, image.uri)
        } catch (e: SecurityException) {
            null
        }
        val decodeNanos = if (observe == null) 0L else System.nanoTime() - decodeStart
        var start = 0L
        var end = 0L
        val nativeTiming: ((Long, Long) -> Unit)? = observe?.let {
            { from, to -> start = from; end = to }
        }
        return try {
            currentCoroutineContext().ensureActive()
            beforeRecognition?.invoke()
            val result = when {
                bitmap == null -> OcrResult.Failed("decode")
                engine is TesseractTextRecognizer && worker > 0 ->
                    engine.recognizeOnCurrentThread(bitmap, nativeTiming)
                engine is TesseractTextRecognizer && nativeTiming != null ->
                    engine.recognize(bitmap, nativeTiming)
                else -> engine.recognize(bitmap)
            }
            observe?.invoke(IntentOcrExperiment.Sample(
                image, worker, bitmap?.width ?: 0, bitmap?.height ?: 0, decodeNanos, start, end, result
            ))
            result
        } finally {
            if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
        }
    }

    private class Timings {
        var initializationNanos = 0L
        var decodeNanos = 0L
        var nativeRecognitionNanos = 0L
        var cacheWriteNanos = 0L
        val decodedSizes = mutableListOf<Pair<Int, Int>>()

        fun record(sample: IntentOcrExperiment.Sample) {
            decodeNanos += sample.decodeNanos
            nativeRecognitionNanos += sample.nativeEndNanos - sample.nativeStartNanos
            if (sample.decodedWidth > 0) decodedSizes += sample.decodedWidth to sample.decodedHeight
        }

        fun finish() = IntentBatchTimings(
            initializationNanos, decodeNanos, nativeRecognitionNanos, cacheWriteNanos, decodedSizes.toList()
        )
    }

    /** 记录文字辅助的实际调用次数（「到底发了几次请求」）。 */
    private class CountingAssist(
        private val delegate: TextAssist,
        private val onCall: () -> Unit
    ) : TextAssist {
        override val isEnabled: Boolean get() = delegate.isEnabled
        override suspend fun classify(
            snippet: IntentTextSanitizer.SanitizedSnippet
        ): AssistSuggestion {
            onCall()
            return delegate.classify(snippet)
        }
    }
}

/** 已展示的全部候选（含被保护的），用于界面统计和操作。 */
fun IntentBatch.allCandidates(): List<IntentCandidate> =
    recommended + lowerPriority + uncertain + excluded
