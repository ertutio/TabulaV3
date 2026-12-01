package com.tabula.v3.data.intent

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.paddle.ocr.EngineConfig
import com.paddle.ocr.PaddleOCRConfig
import com.paddle.ocr.engine.OCREngine
import com.paddle.ocr.engine.OCREngineResult
import com.paddle.ocr.util.OpenCVUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Experiment-only, fully local PaddleOCR detector and Chinese CTC recognizer. */
internal class PpOcrV5ExperimentRecognizer(context: Context) : TimedTextRecognizer {
    private val appContext = context.applicationContext
    private val lock = Any()

    private var engine: OCREngine? = null
    private var initFailure: String? = null
    private var closed = false

    override val engineId = "pp-ocrv5-mobile-det-rec/onnxruntime-1.21.1/opencv-4.12.0/db-ort-cpu-v1"

    override val isAvailable: Boolean
        get() = synchronized(lock) { ensureEngine() != null }

    override suspend fun recognize(bitmap: Bitmap): OcrResult = recognize(bitmap, null)

    override suspend fun recognize(
        bitmap: Bitmap,
        onNativeRecognition: ((Long) -> Unit)?,
    ): OcrResult = withContext(Dispatchers.Default) {
        synchronized(lock) {
            ensureActive()
            val ready = ensureEngine()
                ?: return@synchronized OcrResult.Unavailable(initFailure ?: "EngineClosed")
            val start = System.nanoTime()
            var elapsed = 0L
            val extracted = try {
                try {
                    ready.run(bitmap)
                } finally {
                    elapsed = System.nanoTime() - start
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@synchronized recognitionFailure(e, elapsed)
            } catch (e: LinkageError) {
                return@synchronized recognitionFailure(e, elapsed)
            } finally {
                onNativeRecognition?.invoke(elapsed)
            }
            ensureActive()
            val result = mapResult(extracted)
            // Keep OCR text out of system logs. The caller receives it through OcrResult.
            Log.d(
                TAG,
                "event=extract calls=1 nanos=$elapsed result=" + result.javaClass.simpleName +
                    " rawLines=" + extracted.lineCount +
                    " detectionMs=" + extracted.detectionTimeMs +
                    " recognitionMs=" + extracted.recognitionTimeMs +
                    " confidence=" + ((result as? OcrResult.Success)?.meanConfidence ?: 0f),
            )
            result
        }
    }

    private fun mapResult(extracted: OCREngineResult): OcrResult {
        val lines = extracted.results.map { it.text.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return OcrResult.Empty

        // A weak or unreadable detected line must not be hidden by averaging stronger lines.
        // Protection matching still gets all decoded text, even on a low-confidence page.
        val confidence = extracted.results.minOf { line ->
            if (line.text.isBlank() || !line.confidence.isFinite()) 0f
            else line.confidence.coerceIn(0f, 1f)
        }
        return OcrResult.Success(lines, confidence)
    }

    private fun ensureEngine(): OCREngine? {
        if (closed || initFailure != null) return null
        engine?.let { return it }

        val start = System.nanoTime()
        return try {
            check(synchronized(OpenCVUtils) { OpenCVUtils.init(appContext) }) { "OpenCVInit" }
            OCREngine(
                context = appContext,
                config = PaddleOCRConfig(),
                engineConfig = EngineConfig(),
                detModelAsset = "$ASSETS/det/inference.onnx",
                recModelAsset = "$ASSETS/rec/inference.onnx",
                recConfigAsset = "$ASSETS/rec/inference.yml",
            ).also {
                engine = it
                Log.i(
                    TAG,
                    "event=initialize calls=1 nanos=" + (System.nanoTime() - start) +
                        " result=ready modelLoadMs=" + it.coldLoadTimeMs + " backend=cpu",
                )
            }
        } catch (e: Exception) {
            initializationFailure(e, start)
        } catch (e: LinkageError) {
            initializationFailure(e, start)
        }
    }

    private fun initializationFailure(error: Throwable, start: Long): OCREngine? {
        val reason = error.javaClass.simpleName
        initFailure = reason
        Log.w(TAG, "event=initialize calls=1 nanos=" + (System.nanoTime() - start) + " result=failed reason=$reason", error)
        return null
    }

    private fun recognitionFailure(error: Throwable, elapsed: Long): OcrResult.Failed {
        val reason = error.javaClass.simpleName
        Log.w(TAG, "event=extract calls=1 nanos=$elapsed result=failed reason=$reason")
        return OcrResult.Failed(reason)
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            val ready = engine
            engine = null
            try {
                ready?.release()
            } catch (e: Exception) {
                Log.w(TAG, "event=close result=failed reason=" + e.javaClass.simpleName)
            } catch (e: LinkageError) {
                Log.w(TAG, "event=close result=failed reason=" + e.javaClass.simpleName)
            }
        }
    }

    private companion object {
        const val ASSETS = "ppocr-experiment/models"
        const val TAG = "PpOcrExperiment"
    }
}
