package com.tabula.v3.ui.components

import com.tabula.v3.data.model.Album

internal fun filterArchiveAlbums(albums: List<Album>, query: String): List<Album> {
    val namePart = query.trim()
    if (namePart.isEmpty()) return albums
    return albums.filter {
        it.name.contains(namePart, ignoreCase = true) ||
            it.label?.contains(namePart, ignoreCase = true) == true
    }
}
