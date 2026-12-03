package com.tabula.v3.ui.components

import android.graphics.Bitmap
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.tabula.v3.ui.components.liquidglass.LiquidGlassBackdropSpec
import com.tabula.v3.ui.components.liquidglass.LiquidGlassBackdropState
import com.tabula.v3.ui.components.liquidglass.forCompactControl
import com.tabula.v3.ui.components.liquidglass.liquidGlassBackdropPosition
import com.tabula.v3.ui.components.liquidglass.rememberLiquidGlassBackdropSampling
import com.tabula.v3.ui.components.liquidglass.toIntRect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

internal const val CARD_IMAGE_CROSSFADE_MS = 100
internal const val CARD_LIVE_BADGE = "Live"

internal data class CurrentCardPhotoSource(
    val window: IntRect,
    val drawing: DrawScope.() -> Unit
)

@Composable
internal fun rememberCurrentCardPhotoSource(
    enabled: Boolean,
    settled: Boolean,
    bitmap: Bitmap?,
    imageWindow: IntRect?,
    contentScale: ContentScale
): CurrentCardPhotoSource? {
    var ready by remember(enabled, bitmap) { mutableStateOf<Bitmap?>(null) }
    if (enabled && bitmap != null) {
        LaunchedEffect(bitmap) {
            // Wait out the visible Coil transition. Sampling never draws a second request.
            delay(CARD_IMAGE_CROSSFADE_MS.toLong())
            ready = if (bitmap.config == Bitmap.Config.HARDWARE) {
                // The card already limits the decoded bitmap to its preview size.
                withContext(Dispatchers.IO) {
                    runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                }
            } else bitmap
        }
    }
    val photo = ready ?: return null
    if (!settled || imageWindow == null || imageWindow.width <= 0 || imageWindow.height <= 0) return null
    return remember(photo, imageWindow, contentScale) {
        val painter = BitmapPainter(photo.asImageBitmap())
        val cardSize = IntSize(imageWindow.width, imageWindow.height)
        val scale = contentScale.computeScaleFactor(
            painter.intrinsicSize, Size(cardSize.width.toFloat(), cardSize.height.toFloat())
        )
        val drawnSize = Size(painter.intrinsicSize.width * scale.scaleX, painter.intrinsicSize.height * scale.scaleY)
        val offset = Alignment.Center.align(
            IntSize(drawnSize.width.roundToInt(), drawnSize.height.roundToInt()), cardSize,
            androidx.compose.ui.unit.LayoutDirection.Ltr
        )
        val painted = IntRect(
            imageWindow.left + offset.x, imageWindow.top + offset.y,
            imageWindow.left + offset.x + drawnSize.width.toInt(),
            imageWindow.top + offset.y + drawnSize.height.toInt()
        )
        // Exclude any Fit letterbox so the planner can reject a chip crossing the image edge.
        val overlap = imageWindow.intersect(painted)
        CurrentCardPhotoSource(overlap) {
            translate((painted.left - overlap.left).toFloat(), (painted.top - overlap.top).toFloat()) {
                with(painter) { draw(drawnSize) }
            }
        }
    }
}

@Composable
internal fun CardLiveBadge(
    source: CurrentCardPhotoSource?,
    backdrop: LiquidGlassBackdropState,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val shape = RoundedCornerShape(6.dp)
    val fill = Color.Black.copy(alpha = 0.6f)
    if (source == null || Build.VERSION.SDK_INT < 35) {
        Box(modifier.background(fill, shape)) { content() }
        return
    }
    SideEffect {
        backdrop.sourceBounds = source.window
        backdrop.boundsKnown = true
        backdrop.attachContent(source.drawing)
    }
    DisposableEffect(backdrop) {
        onDispose {
            backdrop.boundsKnown = false
            backdrop.attachContent(null)
        }
    }
    val density = LocalDensity.current
    val spec = remember { LiquidGlassBackdropSpec.Default.forCompactControl() }
    val sampling = rememberLiquidGlassBackdropSampling(backdrop, spec)
    val padding = sampling?.paddingPx(density.density) ?: 0
    Layout(
        modifier = modifier.clip(shape).liquidGlassBackdropPosition(sampling),
        content = {
            if (sampling != null) sampling.BackdropLayer(shape, density)
            Box(Modifier.background(fill, shape)) { content() }
        }
    ) { children, constraints ->
        val label = children.last().measure(constraints)
        val layer = if (sampling != null) {
            children.first().measure(Constraints.fixed(label.width + 2 * padding, label.height + 2 * padding))
        } else null
        layout(label.width, label.height) {
            layer?.place(-padding, -padding)
            label.place(0, 0)
        }
    }
}

internal data class CardLiveBadgeObservation(
    val photoUri: String,
    val settled: Boolean,
    val imageWindow: IntRect?,
    val badgeWindow: IntRect?,
    val photoDecoded: Boolean,
    val eligibleSource: Boolean,
    val backdrop: LiquidGlassBackdropState?
)

/** Read by instrumentation on the main thread while it owns the Deck activity. */
internal object CardLiveBadgeProbe {
    var enabled = false
    var active: (() -> CardLiveBadgeObservation)? = null
}
