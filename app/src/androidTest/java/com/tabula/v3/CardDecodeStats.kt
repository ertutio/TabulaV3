package com.tabula.v3

import android.content.Context
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import coil.EventListener
import coil.decode.DataSource
import coil.decode.DecodeResult
import coil.decode.Decoder
import coil.memory.MemoryCache
import coil.request.CachePolicy
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.Options
import coil.request.SuccessResult
import coil.size.Dimension
import coil.size.Size
import com.tabula.v3.di.CoilSetup
import java.io.File

/**
 * For the guarded DeckFramesDeviceTest only. No request, result, drawable or bitmap is
 * retained. Key IDs are run-local equality classes (including Coil's key extras), never
 * source paths. A missing callback/time stays OPEN/-1 even after cancellation.
 */
internal class CardDecodeStats(context: Context, private val slots: Map<String, Int>) {
    // Same Coil 2.7 test seam as ViewerHdJourneyDeviceTest. Keep the real loader/caches.
    private val loader = CoilSetup.getImageLoader(context)
    private val field = loader.javaClass.getDeclaredField("eventListenerFactory").apply { isAccessible = true }
    private val saved = field.get(loader) as EventListener.Factory
    private val lock = Any()
    private val keys = HashMap<MemoryCache.Key, Int>()
    private val requests = ArrayList<Trace>()
    private var frozen = false
    private var attached = false
    private val hook = EventListener.Factory { request ->
        val now = System.nanoTime()
        synchronized(lock) {
            if (frozen) saved.create(request)
            else Trace(requests.size, now, request).also { requests.add(it) }
        }
    }

    fun attach() {
        check(saved === EventListener.Factory.NONE && field.get(loader) === saved)
        field.set(loader, hook)
        attached = true
        check(field.get(loader) === hook)
    }

    private fun keyId(key: MemoryCache.Key?): Int =
        if (key == null) -1 else keys.getOrPut(key) { keys.size }

    private fun kind(key: String?): String = when {
        key == null -> "default"
        key.startsWith("card_") -> "card"
        key.startsWith("viewer_hd_") -> "viewer_hd"
        else -> "other"
    }

    private fun classify(request: ImageRequest): String {
        // ImageCard uses AsyncImage's target. PreloadingManager has a completion
        // listener and no target. Don't infer a role solely from bitmap hardware.
        if (kind(request.memoryCacheKey?.key) != "card" ||
            request.memoryCachePolicy != CachePolicy.ENABLED) return "unknown"
        return when {
            request.target != null && request.listener == null -> "display"
            request.target == null && request.listener != null -> "preload"
            else -> "unknown"
        }
    }

    private fun px(dimension: Dimension): Int = (dimension as? Dimension.Pixels)?.px ?: -1

    private class Attempt(val start: Long, val width: Int, val height: Int, val config: String) {
        var end = -1L
        var outcome = "OPEN"
        var outWidth = -1
        var outHeight = -1
    }

    // Coil dispatches decoder callbacks on workers and terminal callbacks on main.
    // Capture timestamps before locking. Never format CSV or perform I/O in callbacks.
    private inline fun update(block: (Long) -> Unit) {
        val now = System.nanoTime()
        synchronized(lock) { if (!frozen) block(now) }
    }

    private inner class Trace(val id: Int, val created: Long, request: ImageRequest) : EventListener {
        val slot = when (val data = request.data) {
            is Uri, is String -> slots[data.toString()] ?: -1
            else -> -1
        }
        val role = classify(request)
        val memoryKind = kind(request.memoryCacheKey?.key)
        val diskKind = kind(request.diskCacheKey)
        val key = keyId(request.memoryCacheKey)
        val hardware = request.allowHardware
        val precision = request.precision.name
        val scale = request.scale.name
        var start = -1L
        var resolved = -1L
        var width = -1
        var height = -1
        val attempts = mutableListOf<Attempt>()
        var finish = -1L
        var status = "OPEN"
        var source = "UNKNOWN"
        var memoryHit = -1
        var resultKey = -1
        var outWidth = -1
        var outHeight = -1
        var config = "UNKNOWN"

        override fun onStart(request: ImageRequest) = update { start = it }

        override fun resolveSizeEnd(request: ImageRequest, size: Size) = update {
            resolved = it
            width = px(size.width)
            height = px(size.height)
        }

        override fun decodeStart(request: ImageRequest, decoder: Decoder, options: Options) = update {
            attempts.add(Attempt(it, px(options.size.width), px(options.size.height), options.config.name))
        }

        override fun decodeEnd(request: ImageRequest, decoder: Decoder, options: Options, result: DecodeResult?) =
            update { time ->
                val attempt = attempts.last()
                attempt.end = time
                attempt.outcome = if (result == null) "NO_RESULT" else "DECODED"
                attempt.outWidth = result?.drawable?.intrinsicWidth ?: -1
                attempt.outHeight = result?.drawable?.intrinsicHeight ?: -1
            }

        override fun onSuccess(request: ImageRequest, result: SuccessResult) = update {
            finish = it
            status = "SUCCESS"
            source = result.dataSource.name
            // DISK can mean reading the original MediaStore item. It is not proof of a cache hit.
            memoryHit = if (result.dataSource == DataSource.MEMORY_CACHE) 1 else 0
            resultKey = keyId(result.memoryCacheKey)
            val drawable = result.drawable
            val bitmap = (drawable as? BitmapDrawable)?.bitmap
            outWidth = bitmap?.width ?: drawable.intrinsicWidth
            outHeight = bitmap?.height ?: drawable.intrinsicHeight
            config = bitmap?.config?.name ?: "UNKNOWN"
        }

        override fun onCancel(request: ImageRequest) = update {
            finish = it
            status = "CANCEL"
        }

        override fun onError(request: ImageRequest, result: ErrorResult) = update {
            finish = it
            status = "ERROR"
        }
    }

    fun detachAndWrite(out: File) {
        if (!attached) return
        check(field.get(loader) === hook)
        field.set(loader, saved)
        check(field.get(loader) === saved)
        // A late worker can still hold its Trace. Freeze a common cutoff before writing.
        val cutoff = synchronized(lock) {
            frozen = true
            keys.clear()
            System.nanoTime()
        }
        File(out, "requests.csv").bufferedWriter().use { writer ->
            writer.appendLine("request_id,slot,role,memory_kind,disk_kind,key_id,allow_hardware,precision,scale," +
                "created_ns,start_ns,resolved_ns,width,height,decode_starts,decoded,end_ns,status,source," +
                "memory_hit,result_key_id,out_width,out_height,out_config,cutoff_ns")
            for (r in requests) {
                writer.appendLine(listOf(r.id, r.slot, r.role, r.memoryKind, r.diskKind, r.key, r.hardware,
                    r.precision, r.scale, r.created, r.start, r.resolved, r.width, r.height, r.attempts.size,
                    r.attempts.count { it.outcome == "DECODED" }, r.finish, r.status, r.source,
                    r.memoryHit, r.resultKey, r.outWidth, r.outHeight, r.config, cutoff).joinToString(","))
            }
        }
        File(out, "decodes.csv").bufferedWriter().use { writer ->
            writer.appendLine("request_id,slot,role,key_id,attempt,start_ns,end_ns,width,height,config," +
                "outcome,out_width,out_height")
            for (r in requests) r.attempts.forEachIndexed { index, a ->
                writer.appendLine(listOf(r.id, r.slot, r.role, r.key, index, a.start, a.end, a.width, a.height,
                    a.config, a.outcome, a.outWidth, a.outHeight).joinToString(","))
            }
        }
    }

    fun verify() {
        check(requests.any { it.slot >= 0 && it.memoryKind == "card" }) {
            "No corpus card requests observed on the real Coil loader"
        }
    }
}
