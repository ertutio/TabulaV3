package com.tabula.v3.ui.components

import android.graphics.Bitmap
import android.os.IBinder
import android.view.View
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.unit.IntRect

/** Read-only observation of the archive list, enabled by the device test on the main thread. */
internal object ArchiveSheetListProbe {
    var enabled = false
    var stream = ""
    var openedPhotoKey: String? = null
    var incoming: String? = null
    var active: Sheet? = null
    var backdrop: (() -> Backdrop?)? = null

    data class Backdrop(val source: IntRect, val patch: IntRect, val sampled: Boolean)

    data class BitmapPreparation(
        val attempts: Int, val hardwareCopies: Int, val config: Bitmap.Config?, val ready: Boolean
    )
    data class VisibleItem(val index: Int, val key: String, val offset: Int)

    data class Snapshot(
        val windowToken: IBinder,
        val firstIndex: Int,
        val firstOffset: Int,
        val visibleItems: List<VisibleItem>
    )

    class Sheet(
        private val view: View,
        private val state: LazyListState,
        val bitmapPreparation: () -> BitmapPreparation
    ) {
        fun rowCounts(): Pair<Int, Int> {
            val layout = state.layoutInfo
            val rows = layout.visibleItemsInfo.filter {
                it.key is String && it.key != "create_new" && it.key != "recent_albums" &&
                    it.offset < layout.viewportEndOffset && it.offset + it.size > layout.viewportStartOffset
            }
            val full = rows.count { it.offset >= layout.viewportStartOffset && it.offset + it.size <= layout.viewportEndOffset }
            return full to (rows.size - full)
        }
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
