package com.tabula.v3.ui.cleanup

import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.intent.IntentBatchBuilder
import com.tabula.v3.data.intent.IntentCandidate
import com.tabula.v3.data.intent.IntentScan
import com.tabula.v3.data.intent.IntentSelectionSnapshot
import com.tabula.v3.data.intent.IntentVerdict
import com.tabula.v3.data.intent.MAX_INTENT_BATCH
import com.tabula.v3.data.intent.applyRecoveredIntentReviews
import com.tabula.v3.data.intent.intentBenchmarkCandidateDigest
import com.tabula.v3.data.intent.intentIdentityOf
import com.tabula.v3.data.intent.resumeLocalIntentChecks
import com.tabula.v3.data.model.ImageFile

private fun removedSelectionNotice(removed: Set<String>, images: List<ImageFile>): String {
    val message = "${removed.size} 张已选照片已失效，已取消勾选"
    val single = removed.singleOrNull() ?: return message
    val name = images.firstOrNull { cleanupIdentityKey(it) == single }?.displayName
    return if (name.isNullOrBlank() || name.length > 48) message else "$message：$name"
}

/**
 * Revoke disappeared or replaced selections before either the local or the assisted resume path.
 * A later permission grant must not make a formerly inaccessible photo selected again.
 */
internal fun IntentScanSession.dropInvalidSelectionsOnRefresh() {
    val scan = intentScan ?: return
    if (intentBatchSelectedKeys.isEmpty() && scan.pendingSelections.isEmpty()) return
    val fresh = currentImages().associateBy(::cleanupIdentityKey)
    val removed = selectionSnapshots().filterNot { (identity, snapshot) ->
        fresh[identity]?.let(snapshot::matches) == true
    }.keys
    if (removed.isEmpty()) return
    // Persisting the lost selection can remove the only row that proves a replacement.
    changedIntentMediaKeys += removed.filter { it in fresh }
    intentSelectionNotice = removedSelectionNotice(removed, scan.images)
    intentBatchSelectedKeys -= removed
    intentScan = scan.copy(pendingSelections = scan.pendingSelections - removed)
    localIntentChecks.keys.removeAll(removed)
    persistIntentReview()
}

internal fun IntentScanSession.restoreLocalIntentBatch(
    checked: List<IntentCandidate>,
    fresh: List<ImageFile>,
    selections: Map<String, IntentSelectionSnapshot>,
    now: Long,
    reviews: Map<String, IntentVerdict> = emptyMap(),
    priorLocalScan: IntentScan? = null
) {
    val visibleChecks = applyRecoveredIntentReviews(checked, reviews)
    val checkedKeys = checked.mapTo(mutableSetOf(), ::intentIdentityOf)
    intentBatchSelectedKeys = visibleChecks.filter { candidate ->
        candidate.verdict.isSelectable &&
            selections[intentIdentityOf(candidate)]?.matches(candidate.image) == true
    }.mapTo(mutableSetOf(), ::intentIdentityOf)
    val priorDeferred = priorLocalScan?.images.orEmpty().mapNotNull { image ->
        val key = cleanupIdentityKey(image)
        if (key in priorLocalScan?.deferredImageKeys.orEmpty()) key to image else null
    }.toMap()
    val deferred = fresh.filter { image ->
        val key = cleanupIdentityKey(image)
        key !in checkedKeys && key !in selections && key !in retainedKeys() &&
            priorDeferred[key]?.let {
                it.dateAdded == image.dateAdded && IntentSelectionSnapshot(it).matches(image)
            } == true
    }
    val deferredKeys = deferred.mapTo(mutableSetOf(), ::cleanupIdentityKey)
    val resumedImages = checked.map { it.image } + deferred + fresh.filterNot {
        val key = cleanupIdentityKey(it)
        key in checkedKeys || key in deferredKeys
    }
    // Resuming immediately after an early publication must spend the remaining part of the
    // segment, not a second full budget. A different checkpoint starts its own accounting.
    val sameCheckpoint = priorLocalScan?.takeIf {
        !it.usedTextAssist && it.images.size == fresh.size && it.checked.size == checked.size &&
            it.checked.indices.all { index ->
                val previous = it.checked[index].image
                val current = checked[index].image
                cleanupIdentityKey(previous) == cleanupIdentityKey(current) &&
                    IntentSelectionSnapshot(previous).matches(current)
            }
    }
    localIntentChecks.clear()
    checked.associateByTo(localIntentChecks, ::intentIdentityOf)
    intentScan = IntentScan(
        images = resumedImages,
        nowMillis = now,
        timeZone = java.util.TimeZone.getDefault(),
        retainedKeys = retainedKeys(),
        usedTextAssist = false,
        cacheReader = runtime.verdictCache.snapshotReader(),
        checked = visibleChecks,
        deferredImageKeys = deferredKeys,
        scanWithoutPrefilter = priorLocalScan?.scanWithoutPrefilter == true,
        ocrAttempts = sameCheckpoint?.ocrAttempts ?: 0,
        cacheHits = sameCheckpoint?.cacheHits ?: 0,
        elapsedMillis = sameCheckpoint?.elapsedMillis ?: 0L,
        firstSegmentOcrRemaining = sameCheckpoint?.firstSegmentOcrRemaining,
        pendingSelections = selections.filterKeys { it !in checkedKeys }
    )
    intentBatch = IntentBatchBuilder.assembleCandidates(visibleChecks, MAX_INTENT_BATCH)
    intentBatchStatus = "已恢复 ${checked.size} 张检查结果"
}

internal fun IntentScanSession.restoreCurrentLocalChecks(
    preserveRecoveredReviews: Boolean = false,
    keepLocalScan: Boolean = preserveRecoveredReviews
): Boolean {
    val fresh = currentImages()
    val now = System.currentTimeMillis()
    val currentImages = fresh.associateBy(::cleanupIdentityKey)
    val previousImages = intentScan?.images.orEmpty().associateBy(::cleanupIdentityKey)
    val changedKeys = previousImages.mapNotNull { (key, former) ->
        val current = currentImages[key] ?: return@mapNotNull null
        key.takeUnless { former.dateAdded == current.dateAdded && IntentSelectionSnapshot(former).matches(current) }
    }
    changedIntentMediaKeys = changedIntentMediaKeys + changedKeys
    review.recovered = if (preserveRecoveredReviews) {
        review.recovered.filter { (key, review) ->
            key in currentImages && key !in changedIntentMediaKeys && key !in retainedKeys() &&
                (review.expiry != com.tabula.v3.data.intent.ExpiryState.STILL_VALID ||
                    review.deadlineMillis?.let { it > now } != false) &&
                review.recheckAtMillis?.let { it > now } != false
        }
    } else emptyMap()
    val checked = resumeLocalIntentChecks(localIntentChecks.values, fresh, now)
    if (checked.isEmpty() && localIntentChecks.isEmpty()) return false
    val selections = selectionSnapshots()
    restoreLocalIntentBatch(
        checked, fresh, selections, now, review.recovered,
        priorLocalScan = intentScan?.takeIf { keepLocalScan }
    )
    return true
}

internal fun IntentScanSession.reconcilePublishedIntentScan() {
    val scan = intentScan ?: return
    val fresh = currentImages()
    val freshByKey = fresh.associateBy(::cleanupIdentityKey)
    val checked = scan.checked.mapNotNull { candidate ->
        val image = freshByKey[intentIdentityOf(candidate)] ?: return@mapNotNull null
        if (!IntentSelectionSnapshot(candidate.image).matches(image)) return@mapNotNull null
        candidate.copy(image = image)
    }
    val checkedKeys = checked.mapTo(mutableSetOf(), ::intentIdentityOf)
    val changedSavedTime = scan.images.mapNotNullTo(mutableSetOf()) { original ->
        val key = cleanupIdentityKey(original)
        key.takeIf { freshByKey[key]?.let { it.dateAdded != original.dateAdded } == true }
    }
    changedIntentMediaKeys += changedSavedTime
    val readCache = scan.cacheReader ?: runtime.verdictCache.snapshotReader()
    // The cache fingerprint covers content bytes. Saved-time changes also require a fresh verdict.
    val cacheReader = if (changedSavedTime.isEmpty()) readCache else { key, fingerprint, engine, assist, now ->
        if (key in changedSavedTime) null else readCache(key, fingerprint, engine, assist, now)
    }
    // The analyzer resumes after the checked prefix. Unchecked photos follow fresh source order.
    val resumedImages = checked.map { it.image } + fresh.filterNot { cleanupIdentityKey(it) in checkedKeys }
    intentScan = scan.copy(
        images = resumedImages,
        benchmarkCandidateDigest = intentBenchmarkCandidateDigest(resumedImages),
        retainedKeys = retainedKeys(),
        cacheReader = cacheReader,
        checked = checked,
        deferredImageKeys = emptySet(),
        pendingSelections = scan.pendingSelections.filterKeys { it in freshByKey }
    )
    intentBatch = IntentBatchBuilder.assembleCandidates(checked, MAX_INTENT_BATCH)
    val removed = intentBatchSelectedKeys - checkedKeys
    if (removed.isNotEmpty()) {
        intentSelectionNotice = removedSelectionNotice(removed, scan.images)
        intentBatchSelectedKeys -= removed
    }
}
