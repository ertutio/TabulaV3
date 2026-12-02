package com.tabula.v3.ui.screens

import androidx.compose.foundation.lazy.LazyListState
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.model.ImageFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Enabled only by the staged-cleanup emulator diagnostic in a Debug build. */
internal object StagedCleanupViewportProbe {
    var enabled = false
    var active: Page? = null

    data class Slot(val index: Int, val key: String, val identities: List<String>)
    data class VisibleItem(val index: Int, val key: String, val offset: Int, val size: Int)
    data class Snapshot(
        val input: List<Slot>,
        val firstVisibleIndex: Int,
        val firstVisibleOffset: Int,
        val measuredItemCount: Int,
        val visibleItems: List<VisibleItem>
    )

    class Page(private val state: LazyListState, private val scope: CoroutineScope) {
        private var input: List<Slot> = emptyList()

        fun registerInput(input: List<Slot>) {
            this.input = input
        }

        fun snapshot(): Snapshot {
            val layout = state.layoutInfo
            return Snapshot(
                input,
                state.firstVisibleItemIndex,
                state.firstVisibleItemScrollOffset,
                layout.totalItemsCount,
                layout.visibleItemsInfo
                    .filter { it.offset < layout.viewportEndOffset && it.offset + it.size > layout.viewportStartOffset }
                    .map { VisibleItem(it.index, it.key.toString(), it.offset, it.size) }
            )
        }

        fun scrollTo(identity: String, target: Slot): Job? {
            if (input.getOrNull(target.index) != target || identity !in target.identities) return null
            return scope.launch { state.scrollToItem(target.index) }
        }
    }

    fun MutableList<Slot>.register(key: String, images: List<ImageFile> = emptyList()) {
        add(Slot(size, key, images.map(::cleanupIdentityKey)))
    }
}
