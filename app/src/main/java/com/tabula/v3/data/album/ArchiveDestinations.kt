package com.tabula.v3.data.album

import com.tabula.v3.data.model.Album
import com.tabula.v3.data.model.AlbumCopyTarget
import com.tabula.v3.data.repository.LocalImageRepository.SystemBucket

// Display-name IDs remain stable for ordering, history and covers. Only the
// physical copy uses a (volume, relative path) selected from this snapshot.
internal fun archiveDestinations(albums: List<Album>, buckets: List<SystemBucket>): List<Album> {
    val byName = buckets.groupBy { it.name }
    return albums.filterNot { it.isHidden }.flatMap { album ->
        val locations = byName[album.name].orEmpty()
            .distinctBy { it.volumeName to it.relativePath?.trimEnd('/') }
        when {
            locations.size > 1 -> locations.map { bucket ->
                val target = AlbumCopyTarget(bucket.volumeName, bucket.relativePath?.trimEnd('/'))
                album.copy(
                    imageCount = bucket.imageCount,
                    coverImageId = bucket.coverImageId,
                    coverVolumeName = bucket.volumeName,
                    systemAlbumPath = target.relativePath,
                    copyTarget = target
                )
            }
            else -> listOf(album)
        }
    }
}

internal fun AlbumCopyTarget.isConcrete(): Boolean {
    val volume = volumeName ?: return false
    val path = relativePath?.trimEnd('/') ?: return false
    return !ambiguous && volume.isNotBlank() && !volume.equals("external", true) &&
        !volume.equals("internal", true) && '/' !in volume && '\\' !in volume &&
        '\\' !in path && path.split('/').none { it.isBlank() || it == "." || it == ".." }
}
