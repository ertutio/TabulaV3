package com.tabula.v3.ui.cleanup

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tabula.v3.data.cleanup.StagedCleanupRules
import com.tabula.v3.data.cleanup.StagedCleanupSelection
import com.tabula.v3.data.cleanup.StagedCleanupSource
import com.tabula.v3.data.cleanup.StagedSourceKey
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.repository.RecycleBinManager

/** Source drafts and photo selections have different identities and lifetimes. */
internal class StagedCleanupState(private val preferences: AppPreferences) {
    var selection by mutableStateOf<StagedCleanupSelection?>(null)
        private set
    var selectedKeys by mutableStateOf<Set<String>>(emptySet())
    var sourceDraft by mutableStateOf<Set<String>?>(null)
    var sources by mutableStateOf<List<StagedCleanupSource>>(emptyList())
        private set
    var saving by mutableStateOf(false)
    var retainedKeys by mutableStateOf(preferences.stagedCleanupRetainedIdentityKeys)
        private set
    var skippedKeys by mutableStateOf(preferences.stagedCleanupSkippedIdentityKeys)
        private set

    fun open(library: List<ImageFile>, recycled: List<ImageFile>) {
        selectedKeys = emptySet()
        sourceDraft = null
        if (!preferences.hasStagedCleanupSourceChoice) {
            sources = StagedCleanupRules.availableSources(library)
            sourceDraft = StagedCleanupRules.defaultSelectedSourceKeys(sources)
            selection = null
        } else {
            refresh(library, recycled)
        }
    }

    fun editSources(library: List<ImageFile>) {
        sources = StagedCleanupRules.availableSources(library)
        sourceDraft = preferences.stagedCleanupSourceKeys
    }

    /** Returning from the relay, a permission refresh or undo must not select a different photo. */
    fun refresh(library: List<ImageFile>, recycled: List<ImageFile>) {
        retainedKeys = preferences.stagedCleanupRetainedIdentityKeys
        if (sourceDraft != null) sources = StagedCleanupRules.availableSources(library)
        if (!preferences.hasStagedCleanupSourceChoice) return
        val selectedSources = preferences.stagedCleanupSourceKeys.mapNotNull { raw ->
            val separator = raw.indexOf('|')
            if (separator < 0) return@mapNotNull null
            StagedSourceKey(raw.substring(0, separator), raw.substring(separator + 1))
        }
        val next = StagedCleanupRules.select(
            allImages = library,
            sources = selectedSources,
            retainedIdentityKeys = retainedKeys,
            skippedIdentityKeys = skippedKeys,
            recycledIdentityKeys = recycled.mapTo(hashSetOf(), ::cleanupIdentityKey),
            nowMillis = System.currentTimeMillis()
        )
        if (selectedKeys.isNotEmpty()) {
            // An edited/replaced file can reuse a MediaStore ID. Ask the user to pick it again.
            val checked = selectedImages().associateBy(::cleanupIdentityKey)
            selectedKeys = next.allCandidateImages.mapNotNullTo(hashSetOf()) { photo ->
                val key = cleanupIdentityKey(photo)
                key.takeIf { checked[key] == photo }
            }
        }
        selection = next
    }

    fun skip() {
        preferences.skipStagedCleanupImages(selection?.allCandidateImages.orEmpty().map(::cleanupIdentityKey))
        skippedKeys = preferences.stagedCleanupSkippedIdentityKeys
        selectedKeys = emptySet()
    }

    fun retain(keys: Collection<String>) {
        preferences.retainStagedCleanupImages(keys)
        retainedKeys = preferences.stagedCleanupRetainedIdentityKeys
        selectedKeys = selectedKeys - keys.toSet()
    }

    fun release(image: ImageFile) {
        preferences.releaseStagedCleanupRetention(listOf(cleanupIdentityKey(image)))
        retainedKeys = preferences.stagedCleanupRetainedIdentityKeys
    }

    fun selectedImages(): List<ImageFile> = selection?.allCandidateImages.orEmpty()
        .filter { cleanupIdentityKey(it) in selectedKeys }

    /** Count only new receipts. A concurrent insertion or retry can add fewer than requested. */
    suspend fun moveToBin(
        requested: List<ImageFile>,
        bin: RecycleBinManager,
        isCurrent: (() -> Boolean)? = null
    ): RecycleBinManager.BatchAddition {
        val result = bin.addBatchToRecycleBin(requested, isCurrent)
        val count = result.added.size
        if (count > 0) {
            preferences.totalReviewedCount += count
            preferences.totalDeletedCount += count
        }
        return result
    }
}
