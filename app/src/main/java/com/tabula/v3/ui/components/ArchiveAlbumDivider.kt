package com.tabula.v3.ui.components

import android.graphics.Bitmap
import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import com.tabula.v3.BuildConfig
import com.tabula.v3.ui.components.liquidglass.LiquidGlassBackdropSpec
import com.tabula.v3.ui.components.liquidglass.PhotoDisplayRect
import com.tabula.v3.ui.components.liquidglass.liquidGlassBackdropPosition
import com.tabula.v3.ui.components.liquidglass.rememberLiquidGlassBackdropSampling
import com.tabula.v3.ui.components.liquidglass.drawPhotoBackdrop
import com.tabula.v3.ui.components.liquidglass.rememberLiquidGlassBackdropState

@Composable
internal fun ArchiveAlbumRowWithDivider(
    color: Color,
    photo: ArchiveDeckPhoto?,
    decoded: Bitmap?,
    isScrolling: () -> Boolean,
    row: @Composable () -> Unit
) {
    if (photo == null || decoded == null || Build.VERSION.SDK_INT < 35) {
        Column {
            row()
            HorizontalDivider(color = color, thickness = 0.5.dp, modifier = Modifier.padding(start = 80.dp))
        }
        return
    }

    val state = rememberLiquidGlassBackdropState()
    val view = LocalView.current
    var glassBounds by remember { mutableStateOf<IntRect?>(null) }
    var modalOrigin by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    val target = glassBounds?.let { glass ->
        modalOrigin?.let { (x, y) -> photo.screenBounds.inWindow(intArrayOf(x, y)) to glass }
    }
    val currentTarget by androidx.compose.runtime.rememberUpdatedState(target)
    val stableTarget by produceState<Pair<IntRect, IntRect>?>(null, target, photo) {
        value = null
        withFrameNanos { }
        withFrameNanos { }
        value = target
    }
    val source = stableTarget?.takeIf { it == target }?.first
    val probe = remember(state, view) {
        { currentTarget?.let { (source, glass) ->
            val (x, y) = windowOriginOnScreen(view)
            fun IntRect.onScreen() = IntRect(left + x, top + y, right + x, bottom + y)
            ArchiveSheetListProbe.Backdrop(
                source.onScreen(), glass.onScreen(), !isScrolling() && state.lastPlan.useSampledBackdrop &&
                    state.primaryHasDrawnCurrentPlan && state.primaryLastLayerDrawRevision == state.revision
            )
        } }
    }
    if (BuildConfig.DEBUG && ArchiveSheetListProbe.enabled) {
        DisposableEffect(probe) {
            ArchiveSheetListProbe.backdrop = probe
            onDispose {
                if (ArchiveSheetListProbe.backdrop === probe) ArchiveSheetListProbe.backdrop = null
            }
        }
    }
    val draw = remember(decoded, photo.bitmap) {
        decoded.takeIf { !it.isRecycled && it.width == photo.bitmap.width && it.height == photo.bitmap.height }?.let { image ->
            val background: DrawScope.() -> Unit = {
                val scale = ContentScale.Crop.computeScaleFactor(
                    androidx.compose.ui.geometry.Size(image.width.toFloat(), image.height.toFloat()), size
                ).scaleX
                val width = image.width * scale
                val height = image.height * scale
                drawPhotoBackdrop(
                    image, Color(0xFF1A1A1A),
                    photoRectPx = PhotoDisplayRect((size.width - width) / 2, (size.height - height) / 2, width, height)
                )
            }
            background
        }
    }
    SideEffect {
        state.attachContent(draw.takeIf { source != null })
        state.sourceBounds = source ?: IntRect.Zero
        state.boundsKnown = source != null
    }

    val spec = remember {
        LiquidGlassBackdropSpec.Default.copy(blurRadiusDp = 4.dp, refractionHeightDp = 3.dp, refractionAmountDp = 2.dp)
    }
    val density = LocalDensity.current
    val shape = remember { RoundedCornerShape(4.dp) }
    val sampling = rememberLiquidGlassBackdropSampling(state, spec)
    val pad = sampling?.paddingPx(density.density) ?: 0
    // Draw inside the row's existing bottom padding, within the lazy item's bounds.
    // Clip the overscan to the visible glass patch.
    Layout(content = {
        Column {
            row()
            HorizontalDivider(color = color, thickness = 0.5.dp, modifier = Modifier.padding(start = 80.dp))
        }
        Layout(
            content = { if (sampling != null) sampling.BackdropLayer(shape, density) else Box(Modifier) },
            modifier = Modifier.width(96.dp).height(8.dp).clip(shape)
                .drawWithContent {
                    if (draw != null && target == stableTarget && state.content === draw && !isScrolling()) {
                        drawContent()
                    }
                }
                .liquidGlassBackdropPosition(sampling)
                .onGloballyPositioned {
                    val bounds = it.boundsInWindow()
                    val (x, y) = windowOriginOnScreen(view)
                    modalOrigin = x to y
                    glassBounds = IntRect(
                        bounds.left.toInt(), bounds.top.toInt(), bounds.right.toInt(), bounds.bottom.toInt()
                    )
                }
        ) { children, constraints ->
            val width = constraints.maxWidth
            val height = constraints.maxHeight
            val layer = children.single().measure(Constraints.fixed(width + 2 * pad, height + 2 * pad))
            layout(width, height) { layer.place(-pad, -pad) }
        }
    }) { children, constraints ->
        val divider = children[0].measure(constraints)
        val glass = children[1].measure(Constraints(maxWidth = divider.width))
        layout(divider.width, divider.height) {
            divider.place(0, 0)
            val line = 0.5.dp.roundToPx().coerceAtLeast(1)
            glass.place((divider.width - glass.width) / 2, divider.height - line - glass.height)
        }
    }
}
