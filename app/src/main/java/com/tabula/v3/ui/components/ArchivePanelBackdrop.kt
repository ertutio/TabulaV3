package com.tabula.v3.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.SideEffect
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import com.tabula.v3.ui.components.liquidglass.rememberLiquidGlassBackdropSampling
import com.tabula.v3.ui.components.liquidglass.rememberLiquidGlassBackdropState
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import com.tabula.v3.BuildConfig
import com.tabula.v3.ui.components.liquidglass.LiquidGlassBackdropSpec
import com.tabula.v3.ui.components.liquidglass.PhotoDisplayRect
import com.tabula.v3.ui.components.liquidglass.drawPhotoBackdrop

// Only the upper part of the sheet needs an effect. The list and its text are
// siblings above it, so scrolling never invalidates the sampled pixels.
@Composable
internal fun ArchivePanelBackdrop(
    photo: ArchiveDeckPhoto,
    decoded: Bitmap,
    base: Color,
    modifier: Modifier
) {
    // A nonzero first layer lets the renderer record the source. Do not spend
    // the reveal while waiting for geometry, decoding or effect preparation.
    var painted by remember(decoded) { mutableStateOf(false) }
    val opacity = remember(decoded) { androidx.compose.animation.core.Animatable(.01f) }
    androidx.compose.runtime.LaunchedEffect(decoded, painted) {
        if (painted) opacity.animateTo(
            1f, androidx.compose.animation.core.tween(100, easing = androidx.compose.animation.core.LinearOutSlowInEasing)
        )
    }
    val view = LocalView.current
    val density = LocalDensity.current
    val state = rememberLiquidGlassBackdropState()
    val spec = remember { LiquidGlassBackdropSpec.Default.copy(
        blurRadiusDp = 16.dp, refractionHeightDp = 16.dp, refractionAmountDp = 9.dp
    ) }
    val sampling = rememberLiquidGlassBackdropSampling(state, spec) ?: return
    val pad = sampling.paddingPx(density.density)
    var screen by remember(view) { mutableStateOf<IntRect?>(null) }
    val card = photo.screenBounds.inWindow(intArrayOf(0, 0))
    val band = screen
    val overlap = band?.intersect(card)
    val valid = overlap != null && overlap.width > 0 && overlap.height > 0 &&
        !decoded.isRecycled && !photo.bitmap.isRecycled &&
        decoded.width == photo.bitmap.width && decoded.height == photo.bitmap.height
    // The sampling source is a local canvas including overscan. Outside the
    // card it contains the panel base, never a stretched edge or another card.
    val draw = remember(decoded, card, band, base, valid, pad) {
        if (!valid) null else {
            val scale = ContentScale.Crop.computeScaleFactor(
                androidx.compose.ui.geometry.Size(decoded.width.toFloat(), decoded.height.toFloat()),
                androidx.compose.ui.geometry.Size(card.width.toFloat(), card.height.toFloat())
            ).scaleX
            val w = decoded.width * scale
            val h = decoded.height * scale
            val rect = PhotoDisplayRect((card.width - w) / 2, (card.height - h) / 2, w, h)
            val paint: DrawScope.() -> Unit = {
                drawRect(base)
                translate((card.left - band.left + pad).toFloat(), (card.top - band.top + pad).toFloat()) {
                    clipRect(0f, 0f, card.width.toFloat(), card.height.toFloat()) {
                        drawPhotoBackdrop(decoded, base, photoRectPx = rect)
                        painted = true
                    }
                }
            }
            paint
        }
    }
    SideEffect {
        state.attachContent(draw)
        state.boundsKnown = draw != null
        if (band != null) {
            state.sourceBounds = IntRect(0, 0, band.width + 2 * pad, band.height + 2 * pad)
            sampling.onGlassPositioned(IntRect(pad, pad, band.width + pad, band.height + pad))
        }
    }
    if (BuildConfig.DEBUG && ArchiveSheetListProbe.enabled && band != null && valid) {
        // Read a clear area of the actual title background, away from glyphs.
        val center = band.center
        val half = with(density) { 42.dp.roundToPx() }
        val y = band.top + with(density) { 40.dp.roundToPx() }
        val patch = IntRect(center.x - half, y, center.x + half, y + half / 4)
        DisposableEffect(card, patch, draw) {
            val probe = {
                ArchiveSheetListProbe.Backdrop(card, patch, state.content === draw &&
                    state.lastPlan.useSampledBackdrop && state.primaryHasDrawnCurrentPlan &&
                    state.primaryLastLayerDrawRevision == state.revision)
            }
            ArchiveSheetListProbe.backdrop = probe
            onDispose {
                if (ArchiveSheetListProbe.backdrop === probe) ArchiveSheetListProbe.backdrop = null
            }
        }
    }
    Box(modifier) {
        // Bound the offscreen layer to the upper part of the window. Both
        // heights use the same shader size while the sheet moves, and the
        // gradient becomes fully opaque before the sampling region ends.
        val reach = (LocalConfiguration.current.screenHeightDp * .44f).dp
        Box(Modifier.fillMaxWidth().heightIn(max = reach).fillMaxHeight()
            .onGloballyPositioned {
                screen = fullyVisibleBoundsOnScreen(it, view)?.inWindow(intArrayOf(0, 0))
            }
        ) {
            Layout(
                content = { sampling.BackdropLayer(RoundedCornerShape(20.dp), density) },
                modifier = Modifier.matchParentSize().graphicsLayer {
                    clip = true
                    alpha = if (draw != null && state.content === draw) opacity.value else 0f
                }
            ) { children, constraints ->
                val width = constraints.maxWidth
                val height = constraints.maxHeight
                val layer = children.single().measure(Constraints.fixed(width + 2 * pad, height + 2 * pad))
                layout(width, height) { layer.place(-pad, -pad) }
            }
            // Feather the sides as well as the bottom so the crop of a
            // narrower card does not read as a rectangle inside the sheet.
            Box(
                Modifier.matchParentSize()
                    .background(Brush.horizontalGradient(
                        0f to base.copy(.72f), .22f to base.copy(.12f), .36f to base.copy(0f),
                        .64f to base.copy(0f), .78f to base.copy(.12f), 1f to base.copy(.72f)
                    ))
                    .background(Brush.verticalGradient(
                        0f to base.copy(.45f), .12f to base.copy(.62f),
                        .26f to base.copy(.76f), .58f to base.copy(.88f),
                        .88f to base.copy(.98f), 1f to base
                    ))
            )
        }
    }
}
