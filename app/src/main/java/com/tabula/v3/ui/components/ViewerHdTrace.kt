package com.tabula.v3.ui.components

import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.Log
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import coil.EventListener
import coil.compose.AsyncImagePainter
import coil.decode.DecodeResult
import coil.decode.Decoder
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.Options
import coil.request.SuccessResult
import com.tabula.v3.BuildConfig
import kotlin.math.roundToInt

/** Opt-in debug evidence for the ordinary viewer's HD layer. */
internal class ViewerHdTrace(private val photo: String) {
    var result: SuccessResult? = null
        private set
    private var lastDraw: String? = null

    fun composed(target: coil.size.Size, scale: Float, width: Int, height: Int) {
        Log.i(TAG, "compose photo=$photo target=${target.width}x${target.height} scale=$scale input=${width}x$height")
    }

    fun onState(state: AsyncImagePainter.State) {
        result = (state as? AsyncImagePainter.State.Success)?.result
        if (result == null) lastDraw = null
    }

    fun drawModifier(scale: Float, panX: Float, panY: Float): Modifier =
        Modifier.drawWithContent {
            drawContent()
            val current = result ?: return@drawWithContent
            val drawable = current.drawable
            if (drawable.intrinsicWidth <= 0 || drawable.intrinsicHeight <= 0 ||
                size.width <= 0f || size.height <= 0f
            ) return@drawWithContent
            val source = Size(drawable.intrinsicWidth.toFloat(), drawable.intrinsicHeight.toFloat())
            val fit = ContentScale.Fit.computeScaleFactor(source, size)
            val width = source.width * fit.scaleX
            val height = source.height * fit.scaleY
            val frame = "${label(current.request)} photo=$photo bitmap=${pixels(drawable)} " +
                "fitted=${width.roundToInt()}x${height.roundToInt()} scale=$scale " +
                "projected=${(width * scale).roundToInt()}x${(height * scale).roundToInt()} " +
                "pan=$panX,$panY source=${current.dataSource}"
            if (frame != lastDraw) {
                lastDraw = frame
                Log.i(TAG, "draw $frame")
            }
        }

    companion object {
        private const val TAG = "ViewerHdMeasure"

        fun enabled(): Boolean = BuildConfig.DEBUG && Log.isLoggable(TAG, Log.DEBUG)

        private fun label(request: ImageRequest): String =
            "id=${System.identityHashCode(request)} key=${request.memoryCacheKey?.key}"

        private fun pixels(drawable: Drawable): String =
            if (drawable is BitmapDrawable) "${drawable.bitmap.width}x${drawable.bitmap.height}"
            else "${drawable.intrinsicWidth}x${drawable.intrinsicHeight}"

        private fun record(event: String, request: ImageRequest, detail: String = "") {
            Log.i(TAG, "$event ${label(request)} $detail")
        }

        val eventListeners = EventListener.Factory { request ->
            if (enabled() && request.memoryCacheKey?.key?.startsWith("viewer_hd_") == true) {
                object : EventListener {
                    override fun onStart(request: ImageRequest) = record("request_start", request)

                    override fun resolveSizeEnd(request: ImageRequest, size: coil.size.Size) =
                        record("request_size", request, "size=${size.width}x${size.height}")

                    override fun fetchEnd(
                        request: ImageRequest, fetcher: Fetcher, options: Options, result: FetchResult?
                    ) = record(
                        "fetch_end", request,
                        "fetcher=${fetcher.javaClass.simpleName} source=${(result as? SourceResult)?.dataSource}"
                    )

                    override fun decodeStart(request: ImageRequest, decoder: Decoder, options: Options) =
                        record("decode_start", request, "decoder=${decoder.javaClass.simpleName}")

                    override fun decodeEnd(
                        request: ImageRequest, decoder: Decoder, options: Options, result: DecodeResult?
                    ) {
                        if (result != null) {
                            record("decode_complete", request, "bitmap=${pixels(result.drawable)} sampled=${result.isSampled}")
                        }
                    }

                    override fun onCancel(request: ImageRequest) = record("request_cancel", request)

                    override fun onError(request: ImageRequest, result: ErrorResult) =
                        record("request_error", request, "type=${result.throwable.javaClass.simpleName}")

                    override fun onSuccess(request: ImageRequest, result: SuccessResult) = record(
                        "request_success", request,
                        "source=${result.dataSource} bitmap=${pixels(result.drawable)} " +
                            "diskKey=${result.diskCacheKey}"
                    )
                }
            } else {
                EventListener.NONE
            }
        }
    }
}
