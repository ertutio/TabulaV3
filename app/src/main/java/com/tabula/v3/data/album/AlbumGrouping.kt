package com.tabula.v3.data.album

import com.tabula.v3.data.model.Album
import com.tabula.v3.data.preferences.AppPreferences

/** Both screens use the same visible albums, in gallery order, including after pin/restore. */
internal fun consolidateAlbums(
    albums: List<Album>,
    showHidden: Boolean,
    pinnedNames: Set<String>
): Pair<List<Album>, List<Album>> {
    val visible = if (showHidden) albums else albums.filterNot { it.isHidden }
    val system = visible.filterNot {
        it.systemAlbumPath?.startsWith("Pictures/Tabula/", ignoreCase = true) == true
    }
    if (system.size <= AppPreferences.OTHER_ALBUMS_TRIGGER_THRESHOLD) return visible to emptyList()
    var threshold = AppPreferences.OTHER_ALBUMS_SMALL_THRESHOLD
    val limit = (system.size * AppPreferences.OTHER_ALBUMS_MAX_RATIO).toInt()
    var small = system.filter { it.imageCount <= threshold && it.name !in pinnedNames }
    while (small.size > limit && threshold > 1) {
        threshold--
        small = small.filter { it.imageCount <= threshold }
    }
    val smallIds = small.mapTo(hashSetOf()) { it.id }
    return visible.filterNot { it.id in smallIds } to small
}
