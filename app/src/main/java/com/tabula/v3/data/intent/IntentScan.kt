package com.tabula.v3.data.intent

import com.tabula.v3.BuildConfig
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.model.ImageFile

/**
 * 「按整理目的凑一批」一次凑多少张。
 *
 * 与卡片的批次大小无关：这个数只用来决定「最多给多少张高置信候选」，
 * 高置信不够时不凑满（见 IntentBatch.shortOfLimit）。
 */
internal const val MAX_INTENT_BATCH = 10

internal const val INTENT_SCAN_OCR_BUDGET = 24
internal const val INTENT_FIRST_PUBLICATION_OCR_ATTEMPTS = 8

internal data class IntentSelectionSnapshot(
    val contentDigest: String,
    val dateAdded: Long
) {
    constructor(image: ImageFile) : this(IntentCommitGuard.contentDigest(image), image.dateAdded)

    fun matches(image: ImageFile): Boolean =
        contentDigest == IntentCommitGuard.contentDigest(image) && dateAdded == image.dateAdded
}

internal data class PausedIntentScan(
    val sourceKeys: Set<String>,
    val checked: List<IntentCandidate>,
    val selections: Map<String, IntentSelectionSnapshot>
)

internal data class IntentScan(
    val images: List<ImageFile>,
    val nowMillis: Long,
    val timeZone: java.util.TimeZone,
    val retainedKeys: Set<String>,
    val usedTextAssist: Boolean,
    val cacheReader: ((String, String, String, String, Long) -> IntentVerdict?)?,
    val checked: List<IntentCandidate> = emptyList(),
    val pendingSelections: Map<String, IntentSelectionSnapshot> = emptyMap(),
    val deferredImageKeys: Set<String> = emptySet(),
    val scanWithoutPrefilter: Boolean = false,
    val ocrAttempts: Int = 0,
    val cacheHits: Int = 0,
    val elapsedMillis: Long = 0,
    val firstSegmentOcrRemaining: Int? = null,
    val benchmarkCandidateDigest: String? = intentBenchmarkCandidateDigest(images)
) {
    val processedCount: Int get() = checked.size + deferredImageKeys.size
}

internal fun applyRecoveredIntentReviews(
    checks: List<IntentCandidate>,
    reviews: Map<String, IntentVerdict>
): List<IntentCandidate> = if (reviews.isEmpty()) checks else checks.map { candidate ->
    val review = reviews[intentIdentityOf(candidate)]
    if (review != null && candidate.verdict.recommendation == IntentRecommendation.UNCERTAIN) {
        candidate.copy(verdict = review)
    } else candidate
}

internal fun IntentAssistService.reviewCachePrefix() = when (this) {
    IntentAssistService.DEEPSEEK -> "assist"
    IntentAssistService.OPENCODE_GO -> "assist-opencode-go"
}

internal fun intentBenchmarkCandidateDigest(images: List<ImageFile>): String? {
    if (!BuildConfig.DEBUG || IntentScanDebug.verdictCapacity == null) return null
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    images.forEach { image ->
        val fingerprint = IntentVerdictCache.mediaFingerprint(
            image.volumeName, image.id, image.size, image.dateModified
        )
        digest.update("$fingerprint|${image.dateAdded}\n".toByteArray(Charsets.UTF_8))
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal fun IntentScan.selectionImages(selectedKeys: Set<String>): Map<String, ImageFile> = buildMap {
    if (pendingSelections.isNotEmpty()) {
        val imagesByKey = images.associateBy(::cleanupIdentityKey)
        pendingSelections.forEach { (key, snapshot) ->
            imagesByKey[key]?.takeIf(snapshot::matches)?.let { put(key, it) }
        }
    }
    checked.forEach { candidate ->
        val key = intentIdentityOf(candidate)
        if (key in selectedKeys && candidate.verdict.isSelectable) put(key, candidate.image)
    }
}

internal fun intentIdentityOf(candidate: IntentCandidate): String =
    cleanupIdentityKey(candidate.image)

/** A selection has a single owner. Recheck pending photos only once their result is published. */
internal data class PublishedSelections(
    val keys: Set<String>,
    val pending: Map<String, IntentSelectionSnapshot>,
    val removed: Int
)

internal fun IntentScan.resolveSelections(
    visible: List<IntentCandidate>,
    selected: Set<String>
): PublishedSelections {
    val checkedByKey = visible.associateBy(::intentIdentityOf)
    val pending = pendingSelections.filterKeys { key ->
        key !in checkedByKey && images.any { cleanupIdentityKey(it) == key }
    }
    val selectable = visible.filter { it.verdict.isSelectable }.mapTo(mutableSetOf(), ::intentIdentityOf)
    val restored = pendingSelections.filter { (key, snapshot) ->
        key in selectable && snapshot.matches(checkedByKey.getValue(key).image)
    }.keys
    val keys = selected.intersect(selectable) + restored
    return PublishedSelections(keys, pending, (selected + pendingSelections.keys - keys - pending.keys).size)
}

/** Test controls are read only behind the same BuildConfig.DEBUG guards as the device benchmarks. */
internal object IntentScanDebug {
    @Volatile var verdictCapacity: Int? = null
    @Volatile var earlyPublication: Boolean? = null
    @Volatile var manualSegments = false
    @Volatile var decisionTime: Long? = null
}
