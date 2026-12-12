package com.tabula.v3.data.cleanup

import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.mediaIdentityKey
import kotlinx.coroutines.CancellationException

/** Re-read only the requested MediaStore rows before a time or share review is committed. */
internal suspend fun cleanupSelectionIsCurrent(
    requested: List<ImageFile>,
    visibleRows: suspend (List<ImageFile>) -> Map<String, ImageFile>
): Boolean {
    if (requested.isEmpty() || requested.any { it.volumeName.isNullOrBlank() }) return false
    val current = try {
        visibleRows(requested)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return false
    }
    return requested.size == current.size && requested.all { current[it.mediaIdentityKey()] == it }
}
