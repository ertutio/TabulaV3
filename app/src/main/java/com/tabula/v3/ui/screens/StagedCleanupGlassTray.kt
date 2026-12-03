package com.tabula.v3.ui.screens

import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.tabula.v3.BuildConfig
import com.tabula.v3.ui.components.liquidglass.LiquidGlassBackdropHost
import com.tabula.v3.ui.components.liquidglass.LiquidGlassBackdropSpec
import com.tabula.v3.ui.components.liquidglass.LiquidGlassBackdropState
import com.tabula.v3.ui.components.liquidglass.liquidGlassBackdropPosition
import com.tabula.v3.ui.components.liquidglass.rememberLiquidGlassBackdropSampling
import com.tabula.v3.ui.components.liquidglass.rememberLiquidGlassBackdropState
import kotlinx.coroutines.delay

internal const val STAGED_CLEANUP_THUMBNAIL_CROSSFADE_MS = 100
private val trayEdgeHeight = 12.dp
private val trayEdgeSpec = LiquidGlassBackdropSpec(
    refractionHeightDp = 4.dp,
    refractionAmountDp = 2.dp,
    dispersion = 0.05f,
    blurRadiusDp = 5.dp
)

internal class StagedCleanupGlassThumbnails {
    val entries = mutableStateMapOf<String, StagedCleanupGlassThumbnail>()
}

internal class StagedCleanupGlassThumbnail {
    var windowRect by mutableStateOf<Rect?>(null)
    var decodedImage by mutableStateOf<ImageBitmap?>(null)
    var settledImage by mutableStateOf<ImageBitmap?>(null)

    fun setDrawable(drawable: Drawable) {
        decodedImage = (drawable as? BitmapDrawable)?.bitmap?.asImageBitmap()
    }
}

@Composable
internal fun rememberStagedCleanupGlass(enabled: Boolean): StagedCleanupGlassThumbnails? =
    if (enabled && Build.VERSION.SDK_INT >= 35) remember { StagedCleanupGlassThumbnails() } else null

@Composable
internal fun rememberStagedCleanupGlassThumbnail(
    glass: StagedCleanupGlassThumbnails?,
    identity: String,
    uri: Uri
): StagedCleanupGlassThumbnail? {
    if (glass == null) return null
    val entry = remember(glass, identity, uri) { StagedCleanupGlassThumbnail() }
    DisposableEffect(glass, identity, entry) {
        glass.entries[identity] = entry
        onDispose {
            if (glass.entries[identity] === entry) glass.entries.remove(identity)
        }
    }
    val image = entry.decodedImage
    LaunchedEffect(image) {
        entry.settledImage = null
        if (image != null) {
            delay(STAGED_CLEANUP_THUMBNAIL_CROSSFADE_MS.toLong())
            entry.settledImage = image
        }
    }
    return entry
}

internal fun Modifier.stagedCleanupGlassThumbnailPosition(entry: StagedCleanupGlassThumbnail?) =
    if (entry == null) this else onGloballyPositioned { entry.windowRect = it.unclippedWindowRect() }

private fun LayoutCoordinates.unclippedWindowRect(): Rect =
    Rect(positionInWindow(), Size(size.width.toFloat(), size.height.toFloat()))

private data class GlassThumbnailSlice(
    val windowRect: Rect,
    val image: ImageBitmap,
    val selected: Boolean
)

/**
 * Only the tray's existing, text-free leading padding can overlap the list. Transferring
 * its height to the list and to the list's end padding keeps both controls and scroll
 * endpoints in place. A solid strip owns hit testing over the transferred space.
 */
@Composable
internal fun ColumnScope.StagedCleanupGlassListAndTray(
    glass: StagedCleanupGlassThumbnails?,
    listState: LazyListState,
    contentKey: Any,
    selectedKeys: Set<String>,
    backgroundColor: Color,
    trayColor: Color,
    list: @Composable ColumnScope.(Dp) -> Unit,
    tray: @Composable ColumnScope.(Dp, Modifier) -> Unit
) {
    val probing = BuildConfig.DEBUG && StagedCleanupGlassProbe.enabled
    if (glass == null) {
        list(0.dp)
        if (probing) {
            val density = LocalDensity.current
            val edgeHeight = with(density) { trayEdgeHeight.roundToPx() }
            val inset = with(density) { 16.dp.roundToPx() }
            var band by remember { mutableStateOf<Rect?>(null) }
            val backdrop = rememberLiquidGlassBackdropState()
            ObserveStagedCleanupGlass(band, backdrop, false, listState, 0)
            tray(0.dp, Modifier.onGloballyPositioned {
                val bounds = it.unclippedWindowRect()
                band = Rect(bounds.left + inset, bounds.top, bounds.right - inset, bounds.top + edgeHeight)
            })
        } else {
            tray(0.dp, Modifier)
        }
        return
    }

    val density = LocalDensity.current
    val samplingMargin = with(density) { trayEdgeSpec.blurRadiusDp.toPx() }
    val checkMarkExclusion = with(density) { 30.dp.toPx() }
    var hostRect by remember { mutableStateOf<Rect?>(null) }
    var bandRect by remember { mutableStateOf<Rect?>(null) }
    val backdrop = rememberLiquidGlassBackdropState()
    val moving = listState.isScrollInProgress
    val slices = if (!moving) {
        thumbnailSlices(glass, bandRect, selectedKeys, samplingMargin, checkMarkExclusion)
    } else emptyList()
    val host = hostRect
    val band = bandRect
    val layoutKey = remember(host, band, contentKey, selectedKeys, slices) { Any() }
    var settledKey by remember { mutableStateOf<Any?>(null) }
    LaunchedEffect(layoutKey, moving) {
        settledKey = null
        if (!moving && host != null && band != null && slices.isNotEmpty()) {
            // Layout and its Coil content must survive two frames unchanged.
            withFrameNanos { }
            withFrameNanos { }
            settledKey = layoutKey
        }
    }
    val active = !moving && slices.isNotEmpty() && host != null && settledKey === layoutKey
    val source: DrawScope.() -> Unit = remember(slices, host, backgroundColor) {
        {
            drawRect(backgroundColor)
            if (host != null) {
                slices.forEach { slice -> drawThumbnailCrop(slice, host.topLeft) }
            }
        }
    }
    if (probing) {
        ObserveStagedCleanupGlass(band, backdrop, active, listState, slices.size)
    }

    Box(Modifier.weight(1f).fillMaxWidth().onGloballyPositioned { hostRect = it.unclippedWindowRect() }) {
        if (active) {
            LiquidGlassBackdropHost(backdrop, Modifier.fillMaxSize(), source)
        }
        val transferred = trayEdgeHeight
        Layout(
            modifier = Modifier.fillMaxSize(),
            content = {
                Column { list(transferred) }
                Column { tray(transferred, Modifier) }
                Box(
                    Modifier.fillMaxWidth()
                        .background(trayColor)
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    awaitPointerEvent().changes.forEach { it.consume() }
                                }
                            }
                        }
                        .padding(horizontal = 16.dp)
                ) {
                    Box(Modifier.fillMaxSize().onGloballyPositioned { bandRect = it.unclippedWindowRect() }) {
                        if (active) {
                            StagedCleanupTrayEdge(
                                backdrop,
                                Modifier.fillMaxSize().drawWithContent {
                                    if (!listState.isScrollInProgress) drawContent()
                                }
                            )
                        }
                    }
                }
            }
        ) { children, constraints ->
            val width = constraints.maxWidth
            val height = constraints.maxHeight
            val tray = children[1].measure(Constraints.fixedWidth(width))
            val listBottom = (height - tray.height).coerceAtLeast(0)
            val edgeHeight = trayEdgeHeight.roundToPx().coerceAtMost(tray.height + transferred.roundToPx())
            val edge = children[2].measure(Constraints.fixed(width, edgeHeight))
            val list = children[0].measure(Constraints.fixed(width, listBottom))
            layout(width, height) {
                list.place(0, 0)
                tray.place(0, listBottom)
                edge.place(0, listBottom - transferred.roundToPx())
            }
        }
    }
}

private fun thumbnailSlices(
    glass: StagedCleanupGlassThumbnails,
    band: Rect?,
    selectedKeys: Set<String>,
    margin: Float,
    checkMarkExclusion: Float
): List<GlassThumbnailSlice> {
    if (band == null || band.width <= 0f || band.height <= 0f) return emptyList()
    val neighborhood = band.inflate(margin)
    val result = mutableListOf<GlassThumbnailSlice>()
    for ((identity, entry) in glass.entries) {
        val rect = entry.windowRect ?: continue
        if (!rect.overlaps(neighborhood)) continue
        val selected = identity in selectedKeys
        // Require the band to pass through the image interior, away from rounded corners,
        // the next item and, for selection, the check mark.
        val safeTop = rect.top + if (selected) checkMarkExclusion else margin
        if (neighborhood.top < safeTop || neighborhood.bottom > rect.bottom - margin) {
            return emptyList()
        }
        val image = entry.settledImage?.takeIf { it === entry.decodedImage } ?: return emptyList()
        result += GlassThumbnailSlice(rect, image, selected)
    }
    return result.sortedBy { it.windowRect.left }
}

private fun DrawScope.drawThumbnailCrop(slice: GlassThumbnailSlice, hostOrigin: Offset) {
    val rect = slice.windowRect.translate(-hostOrigin.x, -hostOrigin.y)
    val image = slice.image
    // Same centered ContentScale.Crop transform as the list's AsyncImage.
    val factor = maxOf(rect.width / image.width, rect.height / image.height)
    val imageOrigin = rect.center - Offset(image.width * factor / 2f, image.height * factor / 2f)
    clipRect(rect.left, rect.top, rect.right, rect.bottom) {
        scale(factor, factor, imageOrigin) {
            drawImage(image, topLeft = imageOrigin)
        }
        if (slice.selected) drawRect(Color(0xFF007AFF).copy(alpha = 0.25f), rect.topLeft, rect.size)
    }
}

@Composable
private fun StagedCleanupTrayEdge(backdrop: LiquidGlassBackdropState, modifier: Modifier) {
    val shape = remember { RoundedCornerShape(4.dp) }
    val density = LocalDensity.current
    val sampling = rememberLiquidGlassBackdropSampling(backdrop, trayEdgeSpec) ?: return
    val padding = sampling.paddingPx(density.density)
    // Use the shipped shader/layer with its padded sampling area. The opaque tray above
    // remains visible if the plan or effect fails and the layer draws nothing.
    Layout(
        modifier = modifier.clip(shape).liquidGlassBackdropPosition(sampling),
        content = { sampling.BackdropLayer(shape, density) }
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val layer = measurables.single().measure(
            Constraints.fixed(width + 2 * padding, height + 2 * padding)
        )
        layout(width, height) { layer.place(-padding, -padding) }
    }
}

@Composable
private fun ObserveStagedCleanupGlass(
    band: Rect?,
    backdrop: LiquidGlassBackdropState,
    requested: Boolean,
    listState: LazyListState,
    thumbnailCount: Int
) {
    val reading = StagedCleanupGlassProbe.Reading(
        band,
        backdrop,
        requested,
        listState.isScrollInProgress,
        thumbnailCount,
        listState.firstVisibleItemIndex,
        listState.firstVisibleItemScrollOffset
    )
    DisposableEffect(reading) {
        StagedCleanupGlassProbe.current = reading
        onDispose {
            if (StagedCleanupGlassProbe.current === reading) StagedCleanupGlassProbe.current = null
        }
    }
}

internal object StagedCleanupGlassProbe {
    @Volatile var enabled = false
    @Volatile var current: Reading? = null

    data class Reading(
        val band: Rect?,
        val backdrop: LiquidGlassBackdropState,
        val requested: Boolean,
        val scrolling: Boolean,
        val thumbnailCount: Int,
        val firstVisibleItemIndex: Int,
        val firstVisibleItemScrollOffset: Int
    )
}
