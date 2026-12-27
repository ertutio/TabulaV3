package com.tabula.v3.ui.components

import com.tabula.v3.data.model.Album
import com.tabula.v3.data.album.isConcrete

internal data class ArchiveAlbumLocation(val detail: String?, val canSelect: Boolean = true)

internal fun archiveAlbumLocation(album: Album, sharedName: Boolean): ArchiveAlbumLocation {
    val target = album.copyTarget
    if (target?.ambiguous == true) {
        return ArchiveAlbumLocation("多个位置有同名相册，无法确定归档位置", canSelect = false)
    }
    if (target != null && !target.isConcrete()) {
        return ArchiveAlbumLocation("无法确认存储位置，原图将保留", canSelect = false)
    }
    val path = archiveAlbumPath(album)
    val showLocation = sharedName || album.label != null
    val parent = path?.substringBeforeLast('/', "")
    val displayPath = when {
        target?.confirmLocation == true && target.volumeName == "external_primary" && path != null ->
            "未找到原位置的照片。点按将在内部存储/$path 保存副本"
        showLocation -> path ?: if (album.isSyncEnabled) "路径未知" else "App 图集"
        parent.equals("Pictures/Tabula", ignoreCase = true) -> null
        parent.isNullOrEmpty() -> path
        else -> "$parent/"
    }
    val volume = target?.volumeName?.takeIf { it.isNotBlank() }
    val displayVolume = when {
        volume == null -> null
        volume == "external_primary" -> if (showLocation) "内部存储" else null
        else -> "存储卷 $volume"
    }
    return ArchiveAlbumLocation(
        listOfNotNull(displayVolume, displayPath).joinToString("\n").ifEmpty { null }
    )
}

// Album.id also indexes older name-based data, so concrete storage destinations can share it.
internal fun archiveAlbumKey(album: Album): String =
    listOf(album.id, album.copyTarget?.volumeName, archiveAlbumPath(album))
        .joinToString("") { part -> part?.let { "${it.length}:$it" } ?: "-" }

private fun archiveAlbumPath(album: Album): String? =
    (album.copyTarget?.relativePath ?: album.systemAlbumPath)
        ?.trimEnd('/')?.takeIf { it.isNotBlank() }
