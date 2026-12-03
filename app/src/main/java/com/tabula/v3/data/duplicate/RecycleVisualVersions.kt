package com.tabula.v3.data.duplicate

import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.PerceptualHash
import com.tabula.v3.data.repository.mediaIdentityKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs

internal object RecycleVisualVersions {
    private const val SCAN_LIMIT = 48
    private const val RESULT_LIMIT = 3

    data class SearchResult(
        val matches: List<ImageFile>,
        val checked: Int,
        val unreadable: Int
    )

    suspend fun find(
        source: ImageFile,
        library: List<ImageFile>,
        excludedKeys: Set<String>,
        readHash: suspend (ImageFile) -> Long?
    ): SearchResult? {
        val sourceHash = readHash(source) ?: return null
        val sourceKey = source.mediaIdentityKey()
        val sourceDate = source.comparisonDate()
        val candidates = withContext(Dispatchers.Default) {
            val coroutine = currentCoroutineContext()
            library.asSequence()
                .filter {
                    coroutine.ensureActive()
                    it.size > 0L && available(it.mediaIdentityKey(), sourceKey, excludedKeys)
                }
                .distinctBy { it.mediaIdentityKey() }
                .sortedWith(
                    compareBy<ImageFile> {
                        val date = it.comparisonDate()
                        if (sourceDate > 0L && date > 0L) abs(date - sourceDate) else Long.MAX_VALUE
                    }.thenByDescending { it.comparisonDate() }
                        .thenBy { it.mediaIdentityKey() }
                )
                .take(SCAN_LIMIT)
                .toList()
        }
        val ranked = candidates.mapNotNull { image ->
            currentCoroutineContext().ensureActive()
            readHash(image)?.let {
                DuplicateRules.VisualCandidate(
                    source, image, PerceptualHash.hammingDistance(sourceHash, it)
                )
            }
        }
        return SearchResult(
            matches = DuplicateRules.rankVisualCandidates(ranked).take(RESULT_LIMIT).map { it.other },
            checked = ranked.size,
            unreadable = candidates.size - ranked.size
        )
    }

    suspend fun recheck(
        candidate: ImageFile,
        source: ImageFile,
        library: List<ImageFile>,
        excludedKeys: Set<String>,
        readHash: suspend (ImageFile) -> Long?
    ): ImageFile? {
        val key = candidate.mediaIdentityKey()
        if (!available(key, source.mediaIdentityKey(), excludedKeys)) return null
        val current = library.firstOrNull { it.mediaIdentityKey() == key } ?: return null
        val sourceHash = readHash(source) ?: return null
        val currentHash = readHash(current) ?: return null
        val comparison = DuplicateRules.VisualCandidate(
            source, current, PerceptualHash.hammingDistance(sourceHash, currentHash)
        )
        return current.takeIf { comparison.isLikelySameShot }
    }

    private fun available(key: String, sourceKey: String, excludedKeys: Set<String>): Boolean =
        key != sourceKey && key !in excludedKeys

    private fun ImageFile.comparisonDate(): Long = dateAdded.takeIf { it > 0L } ?: dateModified
}
