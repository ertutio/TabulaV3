package com.tabula.v3.ui.components

import android.graphics.Bitmap
import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.unit.IntRect
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.di.cardMemoryCacheKey
import kotlin.math.roundToInt

data class ArchiveDeckPhoto(val bitmap: Bitmap, val screenBounds: Rect)

/** Only the attached, settled front card can publish a photo for the modal. */
class ArchiveDeckPhotoState {
    private var owner: Any? = null
    private var source by mutableStateOf<Pair<String, ArchiveDeckPhoto>?>(null)

    fun update(owner: Any, key: String, bitmap: Bitmap?, bounds: Rect?, settled: Boolean) {
        this.owner = owner
        source = if (settled && bitmap != null && bounds != null) key to ArchiveDeckPhoto(bitmap, bounds) else null
    }

    fun clear(owner: Any) {
        if (this.owner !== owner) return
        source = null
        this.owner = null
    }

    fun photoFor(image: ImageFile?): ArchiveDeckPhoto? =
        image?.let { source?.takeIf { (key, _) -> key == cardMemoryCacheKey(image) }?.second }
}

internal fun fullyVisibleBoundsOnScreen(coordinates: LayoutCoordinates, view: View): Rect? {
    val bounds = coordinates.boundsInWindow()
    if (kotlin.math.abs(bounds.width - coordinates.size.width) > 1f ||
        kotlin.math.abs(bounds.height - coordinates.size.height) > 1f
    ) return null
    val (x, y) = windowOriginOnScreen(view)
    return Rect(bounds.left + x, bounds.top + y, bounds.right + x, bounds.bottom + y)
}

internal fun windowOriginOnScreen(view: View): IntArray {
    val screen = IntArray(2).also(view::getLocationOnScreen)
    val window = IntArray(2).also(view::getLocationInWindow)
    return intArrayOf(screen[0] - window[0], screen[1] - window[1])
}

internal fun Rect.inWindow(origin: IntArray): IntRect = IntRect(
    (left - origin[0]).roundToInt(),
    (top - origin[1]).roundToInt(),
    (right - origin[0]).roundToInt(),
    (bottom - origin[1]).roundToInt()
)
