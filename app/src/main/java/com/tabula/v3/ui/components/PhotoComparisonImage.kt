package com.tabula.v3.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImagePainter
import coil.compose.rememberAsyncImagePainter
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.di.CoilSetup
import com.tabula.v3.ui.util.viewerHdRequest

@Stable
class PhotoComparisonState internal constructor() {
    internal var viewport by mutableStateOf(PhotoComparisonViewport())
}

@Composable
fun rememberPhotoComparisonState(): PhotoComparisonState = remember { PhotoComparisonState() }

/** Pass the same [state] when [image] changes to keep the zoom and the position in the photo. */
@Composable
fun PhotoComparisonImage(
    image: ImageFile,
    state: PhotoComparisonState,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val loader = remember(context) { CoilSetup.getImageLoader(context) }
    BoxWithConstraints(
        modifier = modifier.background(Color.Black).clipToBounds(),
        contentAlignment = Alignment.Center
    ) {
        val viewportSize = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        if (viewportSize.isEmpty()) return@BoxWithConstraints
        val decodeSize = (maxOf(constraints.maxWidth, constraints.maxHeight) * 3)
            .coerceAtMost(3072)
        key(image.uri, image.dateModified, image.size) {
            val request = remember(context, image, decodeSize) {
                viewerHdRequest(context, image, coil.size.Size(decodeSize, decodeSize))
                    .newBuilder().crossfade(false).build()
            }
            val painter = rememberAsyncImagePainter(request, loader, contentScale = ContentScale.Fit)
            when (val result = painter.state) {
                is AsyncImagePainter.State.Success -> {
                    // Coil has already applied the EXIF transform, including mirrored orientations.
                    val decoded = result.painter.intrinsicSize
                    val photoSize = if (decoded != Size.Unspecified && !decoded.isEmpty()) decoded
                    else Size(image.aspectRatio, 1f)
                    Canvas(
                        modifier = Modifier
                            .fillMaxSize()
                            .semantics { contentDescription = image.displayName }
                            .pointerInput(photoSize, viewportSize, state) {
                                detectTransformGestures { centroid, pan, zoom, _ ->
                                    state.viewport = state.viewport.transform(
                                        viewportSize, photoSize, centroid, pan, zoom
                                    )
                                }
                            }
                            .pointerInput(photoSize, viewportSize, state) {
                                detectTapGestures(onDoubleTap = { tap ->
                                    val current = state.viewport
                                    state.viewport = if (current.zoom > 1.2f) PhotoComparisonViewport()
                                    else current.transform(
                                        viewportSize, photoSize, tap, Offset.Zero, 2.5f / current.zoom
                                    )
                                })
                            }
                    ) {
                        val frame = state.viewport.frame(viewportSize, photoSize)
                        translate(frame.left, frame.top) {
                            with(result.painter) { draw(frame.size) }
                        }
                    }
                }
                is AsyncImagePainter.State.Error -> Text("无法打开照片", color = Color.White)
                else -> CircularProgressIndicator(Modifier.size(28.dp), color = Color.White)
            }
        }
    }
}

internal data class PhotoComparisonViewport(
    val focus: Offset = Offset(0.5f, 0.5f),
    val zoom: Float = 1f
) {
    fun frame(viewportSize: Size, photoSize: Size): Rect =
        frameAt(viewportSize, scaledPhotoSize(viewportSize, photoSize, zoom), focus)

    fun transform(
        viewportSize: Size,
        photoSize: Size,
        centroid: Offset,
        pan: Offset,
        zoomFactor: Float
    ): PhotoComparisonViewport {
        val nextZoom = (zoom * zoomFactor).coerceIn(1f, 5f)
        if (nextZoom == 1f) return PhotoComparisonViewport()
        val current = frame(viewportSize, photoSize)
        val nextSize = scaledPhotoSize(viewportSize, photoSize, nextZoom)
        val nextLeft = centroid.x + pan.x + (current.left - centroid.x) * (nextZoom / zoom)
        val nextTop = centroid.y + pan.y + (current.top - centroid.y) * (nextZoom / zoom)
        val requestedFocus = Offset(
            (viewportSize.width / 2f - nextLeft) / nextSize.width,
            (viewportSize.height / 2f - nextTop) / nextSize.height
        )
        val next = frameAt(viewportSize, nextSize, requestedFocus)
        return PhotoComparisonViewport(
            focus = Offset(
                if (next.width == current.width && next.left == current.left) focus.x
                else if (next.width <= viewportSize.width) focus.x
                else (viewportSize.width / 2f - next.left) / next.width,
                if (next.height == current.height && next.top == current.top) focus.y
                else if (next.height <= viewportSize.height) focus.y
                else (viewportSize.height / 2f - next.top) / next.height
            ),
            zoom = nextZoom
        )
    }

    private fun scaledPhotoSize(viewport: Size, photo: Size, zoom: Float): Size {
        val scale = minOf(viewport.width / photo.width, viewport.height / photo.height) * zoom
        return Size(photo.width * scale, photo.height * scale)
    }

    private fun frameAt(viewport: Size, photo: Size, focus: Offset): Rect {
        fun origin(viewportLength: Float, photoLength: Float, focalPoint: Float): Float =
            if (photoLength <= viewportLength) (viewportLength - photoLength) / 2f
            else (viewportLength / 2f - focalPoint * photoLength).coerceIn(viewportLength - photoLength, 0f)

        return Rect(
            offset = Offset(
                origin(viewport.width, photo.width, focus.x),
                origin(viewport.height, photo.height, focus.y)
            ),
            size = photo
        )
    }
}
