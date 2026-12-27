package com.tabula.v3

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.FrameMetrics
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Window
import android.view.WindowInsets
import androidx.test.platform.app.InstrumentationRegistry
import coil.EventListener
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.tabula.v3.di.CoilSetup
import com.tabula.v3.ui.components.ViewerRamTestHook
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import org.junit.Test

class ViewerIdleDeviceTest : ViewerGlassDeviceFixture() {
    @Test fun regularIdleBeforeAndAfterPressCancel() = exercise(lowRam = false)
    @Test fun lowRamKeepsControlsWithoutBackdropRequest() = exercise(lowRam = true)

    private data class Controls(val close: Rect, val share: Rect)
    private data class FrameCount(val frames: Int, val droppedReports: Int, val elapsedMs: Long)

    private fun exercise(lowRam: Boolean) {
        requireDedicatedCandidate()
        val ceiling = InstrumentationRegistry.getArguments().getString("viewerIdleMaxFrames")?.toInt()
        require(ceiling == null || ceiling >= 0)
        val oldOverride = ViewerRamTestHook.forceLowRam
        val loader = CoilSetup.getImageLoader(ctx)
        val slot = loader.javaClass.getDeclaredField("eventListenerFactory").apply { isAccessible = true }
        val originalFactory = slot.get(loader) as EventListener.Factory
        val hdSuccess = AtomicInteger()
        val backdropRequests = AtomicInteger()
        val backdropSoftware = AtomicInteger()
        val relevant = setOf("viewer_hd_", "viewer_backdrop_")
        val photoMarker = AtomicReference<String?>()
        val factory = EventListener.Factory { request ->
            val key = request.memoryCacheKey?.key.orEmpty()
            val kind = relevant.firstOrNull { key.startsWith(it) }
            if (kind == null) originalFactory.create(request) else object : EventListener {
                override fun onStart(request: ImageRequest) {
                    if (kind == "viewer_backdrop_") {
                        backdropRequests.incrementAndGet()
                        if (!request.allowHardware) backdropSoftware.incrementAndGet()
                    }
                    photoMarker.set(request.data.toString())
                }

                override fun onSuccess(request: ImageRequest, result: SuccessResult) {
                    if (kind == "viewer_hd_") hdSuccess.incrementAndGet()
                }
            }
        }
        try {
            ViewerRamTestHook.forceLowRam = lowRam
            slot.set(loader, factory)
            check(slot.get(loader) === factory)
            startDeck(true, FixtureTone.HIGH_CONTRAST)
            val photo = openCard()
            await("HD success for the synthetic viewer photo") {
                hdSuccess.get() > 0 && photoMarker.get() == photo.uri.toString()
            }
            val opening = settledAudit(photo, lowRam)
            val initial = controls()
            Log.i(TAG, "READY lowRam=$lowRam photo=${photo.identity} controls=$initial audit=$opening")
            warmPastAuditTicks()

            val before = framesForFiveSeconds()
            val down = SystemClock.uptimeMillis()
            touch(down, MotionEvent.ACTION_DOWN, initial.close.centerX(), initial.close.centerY())
            try {
                for (step in -4..4) {
                    SystemClock.sleep(80)
                    touch(down, MotionEvent.ACTION_MOVE,
                        initial.close.centerX() + step * initial.close.width() / 14, initial.close.centerY())
                }
            } finally {
                touch(down, MotionEvent.ACTION_CANCEL, initial.close.centerX(), initial.close.centerY())
            }
            val rebound = settledAudit(photo, lowRam)
            check(controls() == initial) { "Press cancellation changed controls or their click regions" }
            warmPastAuditTicks()
            val after = framesForFiveSeconds()

            Log.i(TAG, "IDLE lowRam=$lowRam phase=before frames=${before.frames} " +
                "droppedReports=${before.droppedReports} elapsedMs=${before.elapsedMs}")
            Log.i(TAG, "IDLE lowRam=$lowRam phase=afterCancel frames=${after.frames} " +
                "droppedReports=${after.droppedReports} elapsedMs=${after.elapsedMs} audit=$rebound")

            openAndDismissChooser(initial.share)
            check(controls() == initial) { "Returning from the share chooser changed viewer controls" }
            tap(initial.close.centerX(), initial.close.centerY())
            waitForViewerToClose()
            Log.i(TAG, "ACTIONS lowRam=$lowRam shareChooser=true closed=true hd=${hdSuccess.get()} " +
                "backdropRequests=${backdropRequests.get()} backdropSoftware=${backdropSoftware.get()}")
            if (lowRam) {
                check(backdropRequests.get() == 0 && backdropSoftware.get() == 0) {
                    "Low-RAM viewer requested a separate backdrop: ${backdropRequests.get()} inc. " +
                        "${backdropSoftware.get()} software requests"
                }
            } else {
                check(backdropSoftware.get() > 0) { "The Regular viewer did not request the sampling bitmap" }
            }
            if (ceiling != null) {
                check(before.frames + before.droppedReports <= ceiling &&
                    after.frames + after.droppedReports <= ceiling) {
                    "Viewer did not become idle (ceiling=$ceiling, before=$before, after=$after)"
                }
            }
        } finally {
            slot.set(loader, originalFactory)
            ViewerRamTestHook.forceLowRam = oldOverride
        }
    }

    private fun settledAudit(photo: PhotoFixture, lowRam: Boolean): Audit = waitForAudit {
        val stable = it["photo"] == photo.identity && it["pager"] == "true" && it.scale == 1f
        // The pre-fix Low-RAM variant is allowed to reach measurement and action verification.
        // The request counter is the actual gate test.
        stable && (lowRam || (it["sampled"] == "true" && it["ready"] == "true" &&
            it["effect"] == "Ok" && it["rev"] == it["drawrev"]))
    }

    private fun controls(): Controls {
        val close = bounds(waitForControlAction("关闭"))
        val share = bounds(waitForControlAction("分享当前照片"))
        val density = ctx.resources.displayMetrics.density
        val target = (48 * density).roundToInt()
        val gap = (12 * density).roundToInt()
        val inset = requireNotNull(activity.window.decorView.rootWindowInsets)
            .getInsets(WindowInsets.Type.statusBars()).top
        check(listOf(close, share).all { it.width() >= target && it.height() >= target && it.top >= inset })
        check(close.top == share.top && close.right + gap - 1 <= share.left && !Rect.intersects(close, share)) {
            "Invalid viewer controls close=$close share=$share"
        }
        return Controls(close, share)
    }

    private fun openAndDismissChooser(share: Rect) {
        val send = Intent(Intent.ACTION_SEND).setType("image/*")
        val resolved = Intent.createChooser(send, "分享照片").resolveActivity(ctx.packageManager)?.packageName
        val systemPackages = setOfNotNull(resolved, "android", "com.android.intentresolver")
        tap(share.centerX(), share.centerY())
        var foreground: String? = null
        await("system photo chooser", diagnostics = { "foreground=$foreground" }) {
            foreground = ins.uiAutomation.rootInActiveWindow?.packageName?.toString()
            foreground in systemPackages && foreground != ctx.packageName
        }
        ins.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        await("return to viewer without choosing a share recipient") {
            ins.uiAutomation.rootInActiveWindow?.packageName?.toString() == ctx.packageName
        }
    }

    private fun warmPastAuditTicks() {
        // DEBUG audit runs up to 30 ticks 100 ms apart on a settled sampling transition.
        // Leave those samples and the press springs outside the measurement.
        SystemClock.sleep(3_600)
    }

    private fun framesForFiveSeconds(): FrameCount {
        val handlerThread = HandlerThread("ViewerIdleFrameMetrics").apply { start() }
        val handler = Handler(handlerThread.looper)
        var startNs = Long.MAX_VALUE
        var endNs = Long.MIN_VALUE
        var frames = 0
        var dropped = 0
        val latch = CountDownLatch(1)
        val lock = Any()
        var attached = false
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, missing ->
            val time = metrics.getMetric(FrameMetrics.VSYNC_TIMESTAMP)
            synchronized(lock) {
                if (time in startNs until endNs) {
                    frames++
                    dropped += missing
                }
            }
        }
        try {
            ins.runOnMainSync { activity.window.addOnFrameMetricsAvailableListener(listener, handler) }
            attached = true
            synchronized(lock) {
                startNs = System.nanoTime()
                endNs = startNs + TimeUnit.SECONDS.toNanos(5)
            }
            // No screenshot, accessibility query, touch, or main-thread work in this interval.
            SystemClock.sleep(5_000)
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
            ins.runOnMainSync { activity.window.removeOnFrameMetricsAvailableListener(listener) }
            attached = false
            handler.post { latch.countDown() }
            check(latch.await(5, TimeUnit.SECONDS))
            return synchronized(lock) { FrameCount(frames, dropped, elapsed) }
        } finally {
            if (attached) ins.runOnMainSync { activity.window.removeOnFrameMetricsAvailableListener(listener) }
            handlerThread.quitSafely()
        }
    }

    private fun requireDedicatedCandidate() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("viewerIdleAllow") == "emulator-synthetic")
        check(Build.VERSION.SDK_INT == 35 && Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(ctx.packageName == "com.tabula.v3.glass45.rc1" && ins.context.packageName == "${ctx.packageName}.test")
        check(ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
        val qemu = ParcelFileDescriptor.AutoCloseInputStream(
            ins.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")
        ).bufferedReader().use { it.readText().trim() }
        check(qemu == "1")
        val query = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        requireNotNull(ctx.contentResolver.query(images, arrayOf(MediaStore.MediaColumns._ID), query, null)).use {
            check(it.count == 0) { "An empty image table is required" }
        }
    }

    private companion object {
        const val TAG = "ViewerIdle"
    }
}
