package com.tabula.v3.data.intent.fast

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.Log
import com.tabula.v3.data.model.ImageFile
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.round

/**
 * Optional prompt for prioritizing OCR. True means defer to a later OCR pass.
 * Unknown media, unavailable inference, and any invalid result go through normal OCR.
 */
internal class PaddleTextPresenceDetector private constructor(private val context: Context) {
    private data class Engine(
        val environment: OrtEnvironment,
        val session: OrtSession,
        val inputName: String
    )

    private val mutex = Mutex()
    private var engine: Engine? = null
    private var initFailed = false
    private var pixels = IntArray(0)
    private var input: FloatBuffer? = null

    suspend fun shouldDefer(image: ImageFile, modelFile: suspend () -> File?): Boolean {
        val coroutine = currentCoroutineContext()
        coroutine.ensureActive()
        return mutex.withLock {
            coroutine.ensureActive()
            try {
                val ready = getEngine(modelFile) ?: return@withLock false
                coroutine.ensureActive()
                val decoded = decode(image) ?: return@withLock false
                val defer = try {
                    coroutine.ensureActive()
                    val width = resizedSide(decoded.width, maxOf(decoded.width, decoded.height))
                    val height = resizedSide(decoded.height, maxOf(decoded.width, decoded.height))
                    val buffer = prepareInput(decoded, width, height)
                    coroutine.ensureActive()
                    detectPeak(ready, buffer, width, height)?.let { it < DEFER_BELOW_PEAK } == true
                } finally {
                    decoded.recycle()
                }
                coroutine.ensureActive()
                defer
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                coroutine.ensureActive()
                false
            } catch (failure: LinkageError) {
                coroutine.ensureActive()
                false
            } catch (failure: OutOfMemoryError) {
                coroutine.ensureActive()
                false
            }
        }
    }

    private suspend fun getEngine(modelFile: suspend () -> File?): Engine? {
        engine?.let { return it }
        if (initFailed) return null

        return try {
            val model = modelFile() ?: return null
            val environment = OrtEnvironment.getEnvironment()
            environment.setTelemetry(false)
            val session = OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(1)
                options.setInterOpNumThreads(1)
                environment.createSession(model.absolutePath, options)
            }
            val inputName = session.inputNames.singleOrNull()
            if (inputName == null || session.outputNames.size != 1) {
                session.close()
                throw IllegalStateException("Unexpected text detection model inputs or outputs")
            }
            Engine(environment, session, inputName).also { engine = it }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            recordInitFailure(failure)
        } catch (failure: LinkageError) {
            recordInitFailure(failure)
        }
    }

    private fun recordInitFailure(failure: Throwable): Engine? {
        initFailed = true
        Log.w(TAG, "Text prefilter initialization failed: ${failure.javaClass.simpleName}")
        return null
    }

    private fun decode(image: ImageFile): Bitmap? {
        val source = ImageDecoder.createSource(context.contentResolver, image.uri)
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val width = info.size.width
            val height = info.size.height
            if (info.mimeType !in SUPPORTED_MIME_TYPES || info.isAnimated ||
                info.colorSpace?.isSrgb != true || width <= 0 || height <= 0 ||
                width.toLong() * height > MAX_DECODE_PIXELS
            ) {
                throw UnsupportedImage()
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        if (!bitmap.hasAlpha() && bitmap.colorSpace?.isSrgb == true) return bitmap
        bitmap.recycle()
        return null
    }

    private fun prepareInput(bitmap: Bitmap, width: Int, height: Int): FloatBuffer {
        val area = width * height
        if (pixels.size < area) pixels = IntArray(area)
        val scaled = Bitmap.createScaledBitmap(bitmap, width, height, true)
        try {
            scaled.getPixels(pixels, 0, width, 0, 0, width, height)
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }

        val count = area * 3
        val buffer = input?.takeIf { it.capacity() >= count } ?: ByteBuffer
            .allocateDirect(count * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .also { input = it }
        buffer.clear()
        buffer.limit(count)
        for (i in 0 until area) {
            val argb = pixels[i]
            buffer.put(i, NORMALIZED_BLUE[argb and 0xff])
            buffer.put(area + i, NORMALIZED_GREEN[(argb ushr 8) and 0xff])
            buffer.put(2 * area + i, NORMALIZED_RED[(argb ushr 16) and 0xff])
        }
        return buffer
    }

    private fun detectPeak(engine: Engine, buffer: FloatBuffer, width: Int, height: Int): Float? {
        val shape = longArrayOf(1, 3, height.toLong(), width.toLong())
        return OnnxTensor.createTensor(engine.environment, buffer, shape).use { inputTensor ->
            engine.session.run(mapOf(engine.inputName to inputTensor)).use { result ->
                val output = result[0] as? OnnxTensor ?: return null
                val info = output.info
                val outputShape = longArrayOf(1, 1, height.toLong(), width.toLong())
                if (info.type != OnnxJavaType.FLOAT || !info.shape.contentEquals(outputShape)) {
                    return null
                }
                val values = output.floatBuffer ?: return null
                if (values.remaining() != width * height) return null
                var peak = 0f
                while (values.hasRemaining()) {
                    val value = values.get()
                    if (!value.isFinite() || value < -PROBABILITY_SLACK ||
                        value > 1f + PROBABILITY_SLACK
                    ) return null
                    peak = maxOf(peak, value)
                }
                peak.coerceAtMost(1f)
            }
        }
    }

    private class UnsupportedImage : RuntimeException()

    companion object {
        private const val TAG = "PaddleTextPresence"
        private const val MODEL_MAX_SIDE = 960
        private const val MAX_DECODE_PIXELS = 10_000_000L
        private const val PROBABILITY_SLACK = 1e-5f
        private const val DEFER_BELOW_PEAK = 0.075f
        private val SUPPORTED_MIME_TYPES = setOf("image/jpeg", "image/png")
        private val NORMALIZED_BLUE = normalize(0.485f, 0.229f)
        private val NORMALIZED_GREEN = normalize(0.456f, 0.224f)
        private val NORMALIZED_RED = normalize(0.406f, 0.225f)

        @Volatile
        private var instance: PaddleTextPresenceDetector? = null

        fun get(context: Context): PaddleTextPresenceDetector =
            instance ?: synchronized(this) {
                instance ?: PaddleTextPresenceDetector(context.applicationContext)
                    .also { instance = it }
            }

        private fun resizedSide(side: Int, longSide: Int): Int {
            val scale = minOf(1.0, MODEL_MAX_SIDE.toDouble() / longSide)
            val pixels = (side * scale).toInt()
            return maxOf(32, round(pixels / 32.0).toInt() * 32)
        }

        private fun normalize(mean: Float, std: Float): FloatArray =
            FloatArray(256) { (it / 255f - mean) / std }
    }
}
