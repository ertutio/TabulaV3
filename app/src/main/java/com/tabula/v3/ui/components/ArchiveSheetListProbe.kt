package com.tabula.v3.ui.components

import android.os.IBinder
import android.view.View
import androidx.compose.foundation.lazy.LazyListState

/** Read-only observation of the archive list, enabled by the device test on the main thread. */
internal object ArchiveSheetListProbe {
    var enabled = false
    var active: Sheet? = null

    data class VisibleItem(val index: Int, val key: String, val offset: Int)

    data class Snapshot(
        val windowToken: IBinder,
        val firstIndex: Int,
        val firstOffset: Int,
        val visibleItems: List<VisibleItem>
    )

    class Sheet(private val view: View, private val state: LazyListState) {
        fun snapshot(): Snapshot? {
            if (!view.isAttachedToWindow || !view.isShown || !view.hasWindowFocus()) return null
            val token = view.windowToken ?: return null
            val layout = state.layoutInfo
            val visible = layout.visibleItemsInfo.filter {
                it.offset < layout.viewportEndOffset && it.offset + it.size > layout.viewportStartOffset
            }.map { VisibleItem(it.index, it.key.toString(), it.offset) }
            return Snapshot(token, state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset, visible)
        }
    }
}
