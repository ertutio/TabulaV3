package com.tabula.v3.ui.components

import com.tabula.v3.data.model.Album
import com.tabula.v3.data.model.ImageFile

/** One click, owned by the UI thread. The visible index is only an animation coordinate. */
class FixedTagRequest(val image: ImageFile, val album: Album, val index: Int) {
    internal companion object {
        @Volatile var forceFallbackForTest = false
    }

    private var pending = true

    internal fun finish() { pending = false }

    internal fun complete(dispatch: (ImageFile, Album) -> Unit) {
        if (!pending) return
        finish()
        dispatch(image, album)
    }
}

internal fun dispatchClassification(
    request: FixedTagRequest?,
    image: ImageFile,
    album: Album,
    dispatch: ((ImageFile, Album) -> Unit)?
) {
    if (dispatch == null) return
    if (request == null) dispatch(image, album) else request.complete(dispatch)
}
