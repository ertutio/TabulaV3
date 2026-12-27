package com.tabula.v3

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns as M
import android.util.Log
import android.view.InputDevice
import android.view.FrameMetrics
import android.view.MotionEvent
import android.view.Window
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil.EventListener
import coil.decode.DecodeResult
import coil.decode.Decoder
import coil.memory.MemoryCache
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.Options
import coil.request.SuccessResult
import coil.size.Dimension
import coil.size.Size
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.di.CoilSetup
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import kotlin.math.abs

/**
 * One empty API 35 AVD, one method per instrumentation invocation. Pre-grant READ_MEDIA_IMAGES.
 * -e hdAllow emulator-synthetic -e hdPackage <applicationId> -e hdWidth 4096|8192 -e hdGlass true|false
 * Logcat tags ViewerHD and ViewerHDFrame. Request and window observations are not presentation timestamps.
 * Add -e hdTapDiagnostic true for the separate input-delivery diagnostic (ViewerHDTap).
 * Add -e hdInterrupt true with hdGlass=true for the two-photo close-during-decode regression.
 */
@RunWith(AndroidJUnit4::class)
class ViewerHdJourneyDeviceTest : ViewerGlassDeviceFixture() {
    private val name = "hd-${UUID.randomUUID()}.png"
    private val path = "DCIM/TabulaHD/"
    private val resolver = ctx.contentResolver
    private val traces = CopyOnWriteArrayList<HdRequest>()
    private var inserted: Uri? = null
    private val interruptFixtures = linkedMapOf<Uri, String>()
    @Volatile private var interruptAttempt: InterruptAttempt? = null
    private var restore: (() -> Unit)? = null
    private var detach: (() -> Unit)? = null

    // The inherited @After closes MainActivity first, including on a failed assertion.
    @get:Rule
    val scope: ExternalResource = object : ExternalResource() {
        override fun after() {
            try {
                detach?.invoke()
            } finally {
                try {
                    restore?.invoke()
                } finally {
                    val fixtures = interruptFixtures + listOfNotNull(inserted?.let { it to name })
                    val errors = fixtures.mapNotNull { (uri, label) ->
                        runCatching { removeChart(uri, label) }.exceptionOrNull()
                    }
                    if (errors.isNotEmpty()) {
                        throw AssertionError("Synthetic HD fixture cleanup failed").apply {
                            errors.forEach(::addSuppressed)
                        }
                    }
                }
            }
        }
    }

    private fun removeChart(uri: Uri, label: String) {
        val row = requireNotNull(resolver.query(uri,
            arrayOf(M.OWNER_PACKAGE_NAME, M.DISPLAY_NAME, M.RELATIVE_PATH, M.IS_TRASHED),
            null, null, null))
        row.use {
            check(it.count == 1 && it.moveToFirst() && it.getString(0) == ctx.packageName &&
                it.getString(1) == label && it.getString(2) == path && it.getInt(3) == 0)
        }
        check(resolver.delete(uri, null, null) == 1)
        log("cleaned id=${uri.lastPathSegment}")
    }

    @Test fun deckHdJourney() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit opt-in required", args.containsKey("hdAllow"))
        check(args.getString("hdAllow") == "emulator-synthetic")
        check(Build.VERSION.SDK_INT == 35 && Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(ctx.packageName in setOf("com.tabula.v3.glass44.rc2", "com.tabula.v3.glass45.rc1"))
        check(ctx.packageName == args.getString("hdPackage") && ins.context.packageName == "${ctx.packageName}.test")
        check(ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        check(ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
        val width = requireNotNull(args.getString("hdWidth")).toInt()
        require(width == 4096 || width == 8192)
        val glass = requireNotNull(args.getString("hdGlass")).toBooleanStrict()
        val tapDiagnostic = args.getString("hdTapDiagnostic")?.toBooleanStrict() ?: false
        val interrupt = args.getString("hdInterrupt")?.toBooleanStrict() ?: false
        if (interrupt) {
            check(!tapDiagnostic && glass && ctx.packageName == "com.tabula.v3.glass45.rc1")
        }
        if (tapDiagnostic || interrupt) {
            val qemu = ParcelFileDescriptor.AutoCloseInputStream(ins.uiAutomation.executeShellCommand("getprop ro.kernel.qemu"))
                .bufferedReader().use { it.readText().trim() }
            check(qemu == "1")
        }
        val all = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val matchAll = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        requireNotNull(resolver.query(all, arrayOf(M._ID), matchAll, null)).use {
            check(it.count == 0) { "Dedicated empty AVD required" }
        }
        if (interrupt) {
            interruptJourney(width)
            return
        }

        val uri = requireNotNull(resolver.insert(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(M.DISPLAY_NAME, name)
                put(M.MIME_TYPE, "image/png")
                put(M.RELATIVE_PATH, path)
                put(M.IS_PENDING, 1)
            }
        ))
        inserted = uri
        val id = "${MediaStore.VOLUME_EXTERNAL_PRIMARY}|${uri.lastPathSegment}"
        log("start package=${ctx.packageName} width=$width glass=$glass id=$id name=$name")
        DataOutputStream(requireNotNull(resolver.openOutputStream(uri))).use { writeChart(it, width) }
        check(resolver.update(uri, ContentValues().apply { put(M.IS_PENDING, 0) }, null, null) == 1)
        await("chart dimensions") {
            resolver.query(uri, arrayOf(M.WIDTH, M.HEIGHT), null, null, null)?.use {
                it.moveToFirst() && it.getInt(0) == width && it.getInt(1) == width * 3 / 4
            } == true
        }
        prepare(glass, id)
        activity = ins.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val screen = displayBounds()
        check(screen.height() > screen.width() && screen.width() >= 720)
        log("display=${screen.width()}x${screen.height()}")
        if (tapDiagnostic) {
            TouchProbe(activity.window).use { probe -> diagnoseDoubleTap(uri, id, glass, probe) }
        } else {
            WindowFrames(activity.window).use { frames -> visitViewer(uri, id, glass, width, frames) }
        }
        check(traces.any { it.decoded > 0 }) { "No completed decoder observation" }
        check(traces.all { it.finish > 0 && it.source != "ERROR" }) { "Unfinished or failed HD request" }
        log("complete requests=${traces.size} decoderStarts=${traces.sumOf { it.starts }} " +
            "decoded=${traces.sumOf { it.decoded }}")
    }

    private fun diagnoseDoubleTap(uri: Uri, id: String, glass: Boolean, probe: TouchProbe) {
        val screen = displayBounds()
        val timeout = android.view.ViewConfiguration.getDoubleTapTimeout()
        tapLog("thresholdMs=$timeout center=${screen.centerX()},${screen.centerY()} rounds=8 id=$id glass=$glass")
        repeat(8) { round ->
            val card = deck(uri)
            probe.gesture("$round.open", card.centerX(), card.centerY())
            settle(id, "tapDiagnosticOpen$round") { it.scale == 1f }
            waitForControlAction("分享当前照片")
            var prior: android.graphics.Rect? = null
            await("stable viewer bounds before diagnostic round $round") {
                val current = control("viewer_overlay:$id")?.let(::bounds)
                val stable = current != null && current == prior &&
                    current.contains(screen.centerX(), screen.centerY())
                prior = current
                stable
            }
            tapLog("round=$round before=viewer id=$id bounds=$prior")
            probe.gesture("$round.double", screen.centerX(), screen.centerY(), taps = 2)
            checkDiagnosticScale(round, "double", id, 3f)

            SystemClock.sleep(timeout.toLong() + 50)
            probe.gesture("$round.reset", screen.centerX(), screen.centerY())
            checkDiagnosticScale(round, "reset", id, 1f)

            val close = if (glass) bounds(waitForControlAction("关闭")) else null
            probe.gesture("$round.exit", close?.centerX() ?: screen.left + screen.width() / 100,
                close?.centerY() ?: screen.centerY())
            waitForViewerToClose()
            deck(uri)
            tapLog("round=$round action=exit outcome=deck id=$id")
        }
    }

    private data class InterruptChart(val uri: Uri, val label: String, val tint: Int) {
        val id = "${MediaStore.VOLUME_EXTERNAL_PRIMARY}|${uri.lastPathSegment}"
    }

    private inner class InterruptAttempt(val id: String, val baseWidth: Int) {
        val decodeStarted = CountDownLatch(1)
        val startNs = System.nanoTime()
        @Volatile var decoding: HdRequest? = null
            private set

        fun covers(request: HdRequest) =
            request.id == id && request.startNs >= startNs && request.requested > baseWidth

        fun onDecode(request: HdRequest) {
            if (!covers(request)) return
            synchronized(this) {
                if (decoding != null) return
                decoding = request
                decodeStarted.countDown()
            }
        }
    }

    private fun interruptJourney(width: Int) {
        val charts = listOf(insertInterruptChart(1, width), insertInterruptChart(-1, width))
        prepare(true, *charts.map { it.id }.toTypedArray())
        val restoreViewer = requireNotNull(restore)
        val swipeStyle = prefs.swipeStyle
        restore = {
            try {
                restoreViewer()
            } finally {
                prefs.swipeStyle = swipeStyle
            }
        }
        prefs.swipeStyle = SwipeStyle.DRAW
        activity = ins.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val screen = displayBounds()
        check(screen.height() > screen.width() && screen.width() >= 720)
        var first: InterruptChart? = null
        await("an owned decoded card is at the front", 45_000) {
            var uri: String? = null
            ins.runOnMainSync {
                uri = CardLiveBadgeProbe.active?.invoke()?.takeIf { it.settled && it.photoDecoded }?.photoUri
            }
            first = charts.singleOrNull { it.uri.toString() == uri }
            first != null
        }
        val a = requireNotNull(first)
        val b = charts.single { it != a }
        var trueInterrupts = 0
        repeat(3) { round ->
            deck(a.uri, a.label)
            awaitTerminal("round $round baseline")
            SystemClock.sleep(1500)
            memory("interrupt$round.baseline")

            // Evict only the viewer memory keys measured for this synthetic source.
            val cache = CoilSetup.getImageLoader(ctx).memoryCache
            traces.filter { it.id == a.id }.mapNotNull { it.cacheKey }.distinct().forEach { cache?.remove(it) }
            val base = openInterruptChart(a)
            val exit = dispatchInterruptExit(a.id, base, round, screen)
            waitForViewerToClose()
            val current = deck(a.uri, a.label)
            awaitTerminal("round $round exit")
            val candidate = exit.attempt.decoding
            val zoomRequests = traces.filter(exit.attempt::covers)
            val closeStartNs = exit.release.callNs
            val closeEndNs = exit.release.returnNs
            val classification = when {
                candidate == null -> "noZoomDecoderAtExit"
                candidate.decodeStartNs >= closeStartNs -> "decoderStartedAfterExit"
                candidate.terminalNs <= closeStartNs -> "requestEndedBeforeExit"
                candidate.decodeEndNs in 1L..closeStartNs -> "decodeEndedBeforeExit"
                candidate.source != "CANCEL" -> "activeAtExitDispatchButCompleted"
                candidate.decodeEndNs in 1L..closeEndNs -> "decodeEndedDuringExitDispatch"
                else -> "closedWithActiveDecodeAndCancelled"
            }
            if (classification == "closedWithActiveDecodeAndCancelled") trueInterrupts++
            log("interruptRound=$round classification=$classification image=${a.id} closeStartNs=$closeStartNs " +
                "closeEndNs=$closeEndNs zoomRequests=${zoomRequests.size} " +
                "decodeStartNs=${candidate?.decodeStartNs} decodeEndNs=${candidate?.decodeEndNs} " +
                "terminalNs=${candidate?.terminalNs} candidate=$candidate")
            check(zoomRequests.isNotEmpty()) { "The zoom gesture generated no larger HD request" }

            val dx = current.width() / 3
            swipe(current.centerX() - dx, current.centerY(), current.centerX() + dx, current.centerY())
            checkRecoveredChart(b, "interrupt$round.other")
            closeViewer()
            val next = deck(b.uri, b.label)
            val returnDx = next.width() / 3
            swipe(next.centerX() + returnDx, next.centerY(), next.centerX() - returnDx, next.centerY())
            checkRecoveredChart(a, "interrupt$round.return")
            closeViewer()
            deck(a.uri, a.label)
            awaitTerminal("round $round returned deck")
            SystemClock.sleep(1500)
            memory("interrupt$round.closed")
        }
        check(trueInterrupts > 0) {
            "All three exits missed the active decode or let it complete. See ViewerHD interruptRound classifications."
        }
        log("interruptComplete actualCancelledDecodes=$trueInterrupts rounds=3")
    }

    private data class InterruptExit(val attempt: InterruptAttempt, val release: TouchTrace)

    private fun dispatchInterruptExit(id: String, base: Int, round: Int, screen: Rect): InterruptExit {
        // The sampled and solid variants swap semantic nodes, but use the same
        // fitted-photo bounds and the same modifier for the 48 dp close control.
        val close = waitForStableCloseBounds(id, screen)
        log("interruptRound=$round image=$id closeBounds=$close closeTap=${close.centerX()},${close.centerY()}")
        val attempt = InterruptAttempt(id, base)
        val release = TouchProbe(activity.window).use { probe ->
            interruptAttempt = attempt
            try {
                zoomIn()
                var observedDecode = false
                val touch = probe.gesture("interrupt$round.exit", close.centerX(), close.centerY(), pressMs = 0) {
                    observedDecode = attempt.decodeStarted.await(2, TimeUnit.SECONDS)
                }
                val decoder = attempt.decoding
                log("interruptRound=$round zoomDecodeObserved=$observedDecode " +
                    "windowReleaseNs=${touch.callNs}..${touch.returnNs} handled=${touch.result} " +
                    "decodeStartNs=${decoder?.decodeStartNs} decodeEndNs=${decoder?.decodeEndNs} " +
                    "terminalNs=${decoder?.terminalNs}")
                check(touch.event.action == MotionEvent.ACTION_UP && touch.result == true) {
                    "Viewer window did not handle close tap in round $round"
                }
                touch
            } finally {
                interruptAttempt = null
            }
        }
        return InterruptExit(attempt, release)
    }

    private fun waitForStableCloseBounds(id: String, screen: Rect): Rect {
        var previous: Rect? = null
        await("stable close bounds for $id", diagnostics = { "lastBounds=$previous screen=$screen" }) {
            val overlay = control("viewer_overlay:$id")?.let(::bounds)
            val current = control("关闭")?.takeIf { it.isEnabled }?.let { node ->
                generateSequence(node) { it.parent }.firstOrNull { it.isClickable && it.isEnabled }?.let(::bounds)
            }
            val stable = current != null && current == previous && !current.isEmpty &&
                screen.contains(current) && overlay?.contains(current) == true &&
                !current.contains(screen.centerX(), screen.centerY())
            previous = current
            stable
        }
        return requireNotNull(previous)
    }

    private fun insertInterruptChart(tint: Int, width: Int): InterruptChart {
        val label = if (tint > 0) name.replace("hd-", "hd-red-") else name.replace("hd-", "hd-blue-")
        val uri = requireNotNull(resolver.insert(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(M.DISPLAY_NAME, label)
                put(M.MIME_TYPE, "image/png")
                put(M.RELATIVE_PATH, path)
                put(M.IS_PENDING, 1)
            }
        ))
        interruptFixtures[uri] = label
        DataOutputStream(requireNotNull(resolver.openOutputStream(uri))).use { writeChart(it, width, tint) }
        check(resolver.update(uri, ContentValues().apply { put(M.IS_PENDING, 0) }, null, null) == 1)
        await("chart dimensions for $label") {
            resolver.query(uri, arrayOf(M.WIDTH, M.HEIGHT), null, null, null)?.use {
                it.moveToFirst() && it.getInt(0) == width && it.getInt(1) == width * 3 / 4
            } == true
        }
        return InterruptChart(uri, label, tint)
    }

    private fun openInterruptChart(chart: InterruptChart): Int {
        val card = deck(chart.uri, chart.label)
        val before = traces.size
        tap(card.centerX(), card.centerY())
        settle(chart.id, "interrupt.open") { it.scale == 1f }
        waitForControlAction("分享当前照片")
        val requests = traces.drop(before).filter { it.id == chart.id }
        check(requests.any { it.outputWidth >= displayBounds().width() }) { "Initial screen-sized request missing" }
        return requests.maxOf { it.requested }.also { check(it > 0) { "Initial HD target was not observed" } }
    }

    private fun checkRecoveredChart(chart: InterruptChart, phase: String) {
        val base = openInterruptChart(chart)
        val before = traces.size
        zoomIn()
        val state = settle(chart.id, phase) { abs(it.scale - 3f) < 0.01f }
        val zoomRequests = traces.drop(before).filter { it.id == chart.id && it.requested > base }
        check(zoomRequests.any { it.outputWidth >= it.requested }) { "Recovered viewer did not resolve zoom HD at $phase" }
        checkChart(phase, state.scale, chart.tint)
    }

    private fun awaitTerminal(phase: String) {
        await("all observed HD requests terminate after $phase", diagnostics = {
            traces.filter { it.finish == 0L }.joinToString()
        }) {
            traces.all { it.finish > 0 }
        }
        check(traces.none { it.source == "ERROR" }) { "HD request failed after $phase" }
    }

    private fun checkDiagnosticScale(round: Int, action: String, id: String, expected: Float) {
        var last: Audit? = null
        var deckHits = 0
        await("diagnostic $action reaches scale $expected", diagnostics = { "round=$round last=$last" }) {
            val descriptions = nodes().mapNotNull { it.contentDescription?.toString() }
            val overlayVisible = "viewer_overlay:$id" in descriptions
            last = descriptions.firstOrNull { it.startsWith("AUDIT ") }?.let(::Audit)
            deckHits = if (!overlayVisible && name in descriptions) deckHits + 1 else 0
            check(deckHits < 2) { "round=$round action=$action outcome=unexpected-deck id=$id last=$last" }
            last?.let { it["photo"] == id && it["pager"] == "true" && abs(it.scale - expected) < 0.01f } == true
        }
        tapLog("round=$round action=$action outcome=viewer scale=${requireNotNull(last).scale} id=$id")
    }

    private data class TouchEvent(
        val action: Int, val downMs: Long, val eventMs: Long,
        val x: Float, val y: Float, val rawX: Float, val rawY: Float,
        val pointers: Int, val source: Int
    ) {
        constructor(event: MotionEvent) : this(
            event.actionMasked, event.downTime, event.eventTime, event.x, event.y,
            event.rawX, event.rawY, event.pointerCount, event.source
        )

        override fun toString(): String =
            "action=${MotionEvent.actionToString(action)} downMs=$downMs eventMs=$eventMs " +
                "xy=$x,$y raw=$rawX,$rawY pointers=$pointers source=$source"
    }

    private data class TouchTrace(val event: TouchEvent, val callNs: Long, val returnNs: Long, val result: Boolean?) {
        val callMs get() = callNs / 1_000_000
        val returnMs get() = returnNs / 1_000_000
    }

    private inner class TouchProbe(private val window: Window) : AutoCloseable {
        private lateinit var original: Window.Callback
        private lateinit var observer: Window.Callback
        private val received = mutableListOf<TouchTrace>()

        init {
            ins.runOnMainSync {
                val delegate = requireNotNull(window.callback)
                original = delegate
                observer = object : Window.Callback by delegate {
                    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                        val call = System.nanoTime()
                        val snapshot = TouchEvent(event)
                        var handled: Boolean? = null
                        try {
                            return delegate.dispatchTouchEvent(event).also { handled = it }
                        } finally {
                            received.add(TouchTrace(snapshot, call, System.nanoTime(), handled))
                        }
                    }
                }
                window.callback = observer
            }
        }

        fun gesture(
            phase: String,
            x: Int,
            y: Int,
            taps: Int = 1,
            pressMs: Long = 32,
            beforeDispatch: () -> Unit = {}
        ): TouchTrace {
            ins.runOnMainSync { received.clear() }
            val injected = mutableListOf<TouchTrace>()
            var observed = emptyList<TouchTrace>()
            fun send(down: Long, action: Int) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x.toFloat(), y.toFloat(), 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                val snapshot = TouchEvent(event)
                val call = System.nanoTime()
                var accepted: Boolean? = null
                try {
                    accepted = ins.uiAutomation.injectInputEvent(event, true)
                } finally {
                    injected.add(TouchTrace(snapshot, call, System.nanoTime(), accepted))
                    event.recycle()
                }
                check(accepted == true) { "Input injection rejected in $phase" }
            }
            try {
                beforeDispatch()
                repeat(taps) { tap ->
                    if (tap > 0) SystemClock.sleep(70)
                    val down = SystemClock.uptimeMillis()
                    send(down, MotionEvent.ACTION_DOWN)
                    if (pressMs > 0) SystemClock.sleep(pressMs)
                    send(down, MotionEvent.ACTION_UP)
                }
            } finally {
                ins.runOnMainSync {
                    check(window.callback === observer)
                    observed = received.toList()
                }
                fun report(stage: String, traces: List<TouchTrace>) {
                    for ((i, trace) in traces.withIndex()) {
                        tapLog("phase=$phase $stage index=$i ${trace.event} callMs=${trace.callMs} " +
                            "returnMs=${trace.returnMs} callNs=${trace.callNs} returnNs=${trace.returnNs} result=${trace.result}")
                    }
                    if (traces.size == 4) {
                        tapLog("phase=$phase $stage gapMs=${traces[2].event.eventMs - traces[1].event.eventMs} " +
                            "callGapMs=${traces[2].callMs - traces[1].callMs}")
                    }
                }
                report("inject", injected)
                report("window", observed)
                tapLog("phase=$phase injected=${injected.size} windowReceived=${observed.size}")
            }
            check(injected.size == observed.size && injected.zip(observed).all { (sent, delivered) ->
                val input = sent.event
                val output = delivered.event
                input.action == output.action && input.downMs == output.downMs && input.eventMs == output.eventMs &&
                    abs(input.rawX - output.rawX) < 2f && abs(input.rawY - output.rawY) < 2f &&
                    input.pointers == output.pointers && input.source == output.source
            }) { "Window did not receive the expected touch sequence in $phase. See ViewerHDTap." }
            return observed.last()
        }

        override fun close() {
            ins.runOnMainSync {
                if (window.callback === observer) window.callback = original
                check(window.callback === original) { "Window callback changed while the diagnostic was attached" }
            }
        }
    }

    private fun tapLog(message: String) {
        Log.i("ViewerHDTap", message)
    }

    private fun visitViewer(uri: Uri, id: String, glass: Boolean, sourceWidth: Int, frames: WindowFrames) {
        val screen = displayBounds()
        repeat(2) { visit ->
            val card = deck(uri)
            memory("deck$visit")
            val first = traces.size
            val opening = frames.begin(if (visit == 0) "coldOpen" else "warmOpen")
            val down = SystemClock.uptimeMillis()
            touch(down, MotionEvent.ACTION_DOWN, card.centerX(), card.centerY())
            SystemClock.sleep(32)
            val up = SystemClock.uptimeMillis()
            touch(down, MotionEvent.ACTION_UP, card.centerX(), card.centerY())
            await("viewer $id") { control("viewer_overlay:$id") != null }
            val detected = SystemClock.uptimeMillis() - up
            val opened = settle(id, opening.name) { it.scale == 1f }
            opening.finish()
            reportPhase(opening, opened, first, sourceWidth, requiredWidth = screen.width())
            val requests = traces.drop(first)
            check(requests.any { it.outputWidth >= screen.width() }) { "No screen-sized HD success" }
            val screenSuccess = requests.filter { it.outputWidth >= screen.width() }.minOf { it.finish }
            log("visit=$visit overlayDetectedMs=$detected firstRequestMs=${requests.minOf { it.start } - up} " +
                "screenHdSuccessMs=${screenSuccess - up}")
            waitForControlAction("分享当前照片")
            repeat(if (visit == 0) 2 else 1) { index ->
                val label = "zoom$visit.$index"
                val before = traces.size
                val zoomWindow = frames.begin(label)
                val zoomX = screen.centerX()
                val zoomY = screen.centerY()
                val firstDown = SystemClock.uptimeMillis()
                touch(firstDown, MotionEvent.ACTION_DOWN, zoomX, zoomY)
                SystemClock.sleep(32)
                val firstUp = SystemClock.uptimeMillis()
                touch(firstDown, MotionEvent.ACTION_UP, zoomX, zoomY)
                SystemClock.sleep(70)
                val secondDown = SystemClock.uptimeMillis()
                touch(secondDown, MotionEvent.ACTION_DOWN, zoomX, zoomY)
                SystemClock.sleep(32)
                touch(secondDown, MotionEvent.ACTION_UP, zoomX, zoomY)
                log("phase=$label doubleTapGapMs=${secondDown - firstUp} firstPressMs=${firstUp - firstDown} " +
                    "timeoutMs=${android.view.ViewConfiguration.getDoubleTapTimeout()}")
                val zoom = settle(id, label) { abs(it.scale - 3f) < 0.01f }
                zoomWindow.finish()
                reportPhase(zoomWindow, zoom, before, sourceWidth)
                checkChart(label, zoom.scale)
                if (visit == 0 && index == 0) {
                    val pan = traces.size
                    val panWindow = frames.begin("pan")
                    panPhoto()
                    val panned = settle(id, "pan") { it.scale > 2.9f && it.panX > zoom.panX + 20f }
                    panWindow.finish()
                    reportPhase(panWindow, panned, pan, sourceWidth)
                }
                val reset = traces.size
                val resetWindow = frames.begin("reset$visit.$index")
                restoreZoom()
                val resetState = settle(id, resetWindow.name) { it.scale == 1f && it.panX == 0f && it.panY == 0f }
                resetWindow.finish()
                reportPhase(resetWindow, resetState, reset, sourceWidth)
            }
            if (visit == 0) {
                val before = traces.size
                val pinch = frames.begin("pinch")
                spreadFingers()
                val pinched = settle(id, pinch.name) { it.scale > 1.3f }
                pinch.finish()
                reportPhase(pinch, pinched, before, sourceWidth)
                val reset = traces.size
                val pinchReset = frames.begin("pinchReset")
                restoreZoom()
                val pinchedReset = settle(id, pinchReset.name) { it.scale == 1f }
                pinchReset.finish()
                reportPhase(pinchReset, pinchedReset, reset, sourceWidth)
            }
            memory("view$visit")
            val exit = frames.begin("exit$visit")
            if (glass) closeViewer() else {
                tap(screen.left + screen.width() / 100, screen.centerY())
                waitForViewerToClose()
            }
            deck(uri)
            exit.finish()
            SystemClock.sleep(1500)
            memory("closed$visit")
        }
    }

    private fun prepare(glass: Boolean, vararg ids: String) {
        val onboarding = prefs.hasCompletedOnboarding
        val disclaimer = prefs.hasAcknowledgedDisclaimer
        val mode = prefs.recommendMode
        val enabled = prefs.liquidGlassLabEnabled
        restore = {
            ins.runOnMainSync {
                CardLiveBadgeProbe.enabled = false
                CardLiveBadgeProbe.active = null
            }
            prefs.hasCompletedOnboarding = onboarding
            prefs.hasAcknowledgedDisclaimer = disclaimer
            prefs.recommendMode = mode
            prefs.liquidGlassLabEnabled = enabled
        }
        prefs.hasCompletedOnboarding = true
        prefs.hasAcknowledgedDisclaimer = true
        prefs.recommendMode = RecommendMode.RANDOM_WALK
        prefs.liquidGlassLabEnabled = glass
        ins.runOnMainSync { CardLiveBadgeProbe.enabled = true }

        // Test-only access to Coil 2.7's listener slot. Keep the actual singleton, scheduler,
        // caches and decoders intact. Fail explicitly if the installed implementation changes.
        val loader = CoilSetup.getImageLoader(ctx)
        val slot = loader.javaClass.getDeclaredField("eventListenerFactory").apply { isAccessible = true }
        val saved = slot.get(loader) as EventListener.Factory
        check(saved === EventListener.Factory.NONE)
        val hook = EventListener.Factory { request ->
            val id = ids.firstOrNull { request.memoryCacheKey?.key?.startsWith("viewer_hd_${it}_") == true }
            if (id == null) saved.create(request)
            else HdRequest(id, request.memoryCacheKey).also(traces::add)
        }
        detach = {
            slot.set(loader, saved)
            check(slot.get(loader) === saved)
        }
        slot.set(loader, hook)
        check(slot.get(loader) === hook)
    }

    private fun deck(uri: Uri, label: String = name): android.graphics.Rect {
        var front = "no card probe"
        await("decoded card $label", 45_000, diagnostics = { "expectedUri=$uri actualFront=$front" }) {
            var ready = false
            ins.runOnMainSync {
                ready = CardLiveBadgeProbe.active?.invoke()?.let {
                    front = "uri=${it.photoUri} settled=${it.settled} decoded=${it.photoDecoded}"
                    it.photoUri == uri.toString() && it.settled && it.photoDecoded
                } ?: run {
                    front = "no card probe"
                    false
                }
            }
            ready && control(label) != null
        }
        return bounds(requireNotNull(control(label)))
    }

    private fun settle(id: String, phase: String, matches: (Audit) -> Boolean): Audit {
        fun valid(a: Audit) = a["photo"] == id && a["pager"] == "true" && matches(a)
        waitForAudit(::valid)
        await("HD quiet after $phase") {
            val last = traces.lastOrNull()
            last != null && traces.all { it.finish > 0 } && SystemClock.uptimeMillis() - last.finish >= 350
        }
        return waitForAudit(::valid)
    }

    private fun reportPhase(
        window: FrameWindow,
        state: Audit,
        from: Int,
        sourceWidth: Int,
        requiredWidth: Int = minOf(sourceWidth, kotlin.math.ceil(displayBounds().width() * 0.95 * state.scale).toInt())
    ) {
        val batch = traces.drop(from)
        val adequate = batch.filter {
            it.outputWidth >= requiredWidth && it.finish in window.startUptimeMs..window.endUptimeMs
        }
            .minByOrNull { it.finish }
        log("phase=${window.name} scale=${state.scale} panX=${state.panX} requests=${batch.size} " +
            "decoderStarts=${batch.sumOf { it.starts }} decoded=${batch.sumOf { it.decoded }} " +
            "memoryHits=${batch.count { it.source == "MEMORY_CACHE" }} cancelled=${batch.count { it.source == "CANCEL" }} " +
            "requiredWidthPx=$requiredWidth firstAdequateSuccessFromPhaseStartMs=${adequate?.finish?.minus(window.startUptimeMs) ?: "none"} " +
            "firstAdequateSource=${adequate?.source ?: "none"}")
        batch.forEach { log("phase=${window.name} $it") }
    }

    private class FrameWindow(val name: String) {
        val startUptimeMs = SystemClock.uptimeMillis()
        val startNs = System.nanoTime()
        var endNs: Long? = null
            private set
        var endUptimeMs = -1L
            private set

        fun finish() {
            check(endNs == null)
            endNs = System.nanoTime()
            endUptimeMs = SystemClock.uptimeMillis()
        }
    }

    private data class WindowFrame(
        val intendedNs: Long, val vsyncNs: Long, val totalNs: Long, val gpuNs: Long,
        val deadlineNs: Long, val reportsDropped: Int
    )

    private inner class WindowFrames(private val window: Window) : AutoCloseable {
        private val windows = mutableListOf<FrameWindow>()
        // Only the sampler thread writes this list. The test reads it after joining.
        private val samples = ArrayList<WindowFrame>()
        private val thread = HandlerThread("ViewerHDFrames").apply { start() }
        private val handler = Handler(thread.looper)
        private val listener = Window.OnFrameMetricsAvailableListener { _, f, dropped ->
            samples.add(WindowFrame(
                f.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP),
                f.getMetric(FrameMetrics.VSYNC_TIMESTAMP),
                f.getMetric(FrameMetrics.TOTAL_DURATION),
                f.getMetric(FrameMetrics.GPU_DURATION),
                f.getMetric(FrameMetrics.DEADLINE),
                dropped
            ))
        }

        init {
            try {
                ins.runOnMainSync { window.addOnFrameMetricsAvailableListener(listener, handler) }
            } catch (failure: Throwable) {
                stopThread()
                throw failure
            }
        }

        fun begin(name: String): FrameWindow = FrameWindow(name).also(windows::add)

        override fun close() {
            try {
                ins.runOnMainSync { window.removeOnFrameMetricsAvailableListener(listener) }
                val drained = CountDownLatch(1)
                check(handler.post { drained.countDown() })
                check(drained.await(5, TimeUnit.SECONDS)) { "Frame reports did not drain" }
            } finally {
                stopThread()
            }
            val stoppedNs = System.nanoTime()
            val assigned = mutableSetOf<WindowFrame>()
            for (phase in windows) {
                val end = phase.endNs ?: stoppedNs
                val frames = samples.filter { it.intendedNs in phase.startNs until end }
                assigned.addAll(frames)
                val duration = frames.map { it.totalNs }.filter { it >= 0 }.sorted()
                val comparable = frames.filter { it.deadlineNs > 0 && it.totalNs >= 0 }
                val p95Ns = duration.getOrNull(kotlin.math.ceil(duration.size * 0.95).toInt() - 1)
                Log.i("ViewerHDFrame", "phase=${phase.name} startNs=${phase.startNs} endNs=$end " +
                    "startUptimeMs=${phase.startUptimeMs} complete=${phase.endNs != null} frames=${frames.size} " +
                    "p95TotalNs=${p95Ns ?: "unavailable"} deadlineComparable=${comparable.size} " +
                    "overDeadline=${comparable.count { it.totalNs > it.deadlineNs }} " +
                    "reportsDroppedBeforeAssignedCallbacks=${frames.sumOf { it.reportsDropped }}")
                frames.forEach { raw(phase.name, it) }
            }
            val outside = samples.filterNot { it in assigned }
            Log.i("ViewerHDFrame", "outsideFrames=${outside.size} " +
                "reportsDroppedBeforeOutsideCallbacks=${outside.sumOf { it.reportsDropped }} " +
                "allReportsDropped=${samples.sumOf { it.reportsDropped }}")
            outside.filter { it.reportsDropped > 0 }.forEach { raw("outside", it) }
        }

        private fun stopThread() {
            thread.quitSafely()
            thread.join(5000)
            check(!thread.isAlive) { "Frame reports thread did not stop" }
        }

        private fun raw(phase: String, f: WindowFrame) {
            Log.i("ViewerHDFrame", "frame phase=$phase intendedNs=${f.intendedNs} vsyncNs=${f.vsyncNs} " +
                "totalNs=${f.totalNs} gpuNs=${f.gpuNs} deadlineNs=${f.deadlineNs} " +
                "reportsDroppedBeforeCallback=${f.reportsDropped}")
        }
    }

    private inner class HdRequest(val id: String, val cacheKey: MemoryCache.Key?) : EventListener {
        val start = SystemClock.uptimeMillis()
        val startNs = System.nanoTime()
        @Volatile var finish = 0L
        @Volatile var starts = 0
        @Volatile var decoded = 0
        var source = ""
        var outputWidth = 0
        @Volatile var requested = 0
            private set
        @Volatile var decodeStartNs = 0L
            private set
        @Volatile var decodeEndNs = 0L
            private set
        @Volatile var terminalNs = 0L
            private set
        private var firstDecode = 0L
        private var lastDecode = 0L
        override fun resolveSizeEnd(request: ImageRequest, size: Size) {
            requested = (size.width as? Dimension.Pixels)?.px ?: -1
        }
        override fun decodeStart(request: ImageRequest, decoder: Decoder, options: Options) {
            if (starts++ == 0) firstDecode = SystemClock.uptimeMillis()
            decodeStartNs = System.nanoTime()
            interruptAttempt?.onDecode(this)
        }
        override fun decodeEnd(request: ImageRequest, decoder: Decoder, options: Options, result: DecodeResult?) {
            decodeEndNs = System.nanoTime()
            if (result != null) {
                decoded++
                lastDecode = SystemClock.uptimeMillis()
            }
        }
        override fun onSuccess(request: ImageRequest, result: SuccessResult) {
            outputWidth = result.drawable.intrinsicWidth
            end(result.dataSource.name)
        }
        override fun onCancel(request: ImageRequest) = end("CANCEL")
        override fun onError(request: ImageRequest, result: ErrorResult) = end("ERROR")
        private fun end(kind: String) {
            source = kind
            terminalNs = System.nanoTime()
            finish = SystemClock.uptimeMillis()
        }
        override fun toString() = "start=$start requested=$requested output=$outputWidth source=$source " +
            "elapsedMs=${finish - start} decoderStarts=$starts decoded=$decoded " +
            "decoderSpanMs=${if (decoded > 0) lastDecode - firstDecode else -1}"
    }

    private fun memory(phase: String) {
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        val cache = CoilSetup.getCacheStats(ctx)
        log("phase=$phase pssKiB=${info.totalPss} nativeKiB=${Debug.getNativeHeapAllocatedSize() / 1024} " +
            "coilBytes=${cache.memoryCacheSize} coilLimitBytes=${cache.memoryCacheMaxSize}")
    }

    private fun spreadFingers() {
        val screen = displayBounds()
        val down = SystemClock.uptimeMillis()
        var radius = screen.width() / 12
        var fingers = 1
        fun send(action: Int) {
            val props = Array(fingers) { i ->
                MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER }
            }
            val points = Array(fingers) { i ->
                MotionEvent.PointerCoords().apply {
                    x = screen.exactCenterX() + if (i == 0) -radius else radius
                    y = screen.exactCenterY()
                    pressure = 1f
                    size = 1f
                }
            }
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, fingers, props, points,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try {
                check(ins.uiAutomation.injectInputEvent(event, true))
            } finally {
                event.recycle()
            }
        }
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        try {
            send(MotionEvent.ACTION_DOWN)
            fingers = 2
            send(MotionEvent.ACTION_POINTER_DOWN or second)
            repeat(12) {
                SystemClock.sleep(32)
                radius += screen.width() / 48
                send(MotionEvent.ACTION_MOVE)
            }
            send(MotionEvent.ACTION_POINTER_UP or second)
            fingers = 1
            send(MotionEvent.ACTION_UP)
        } catch (error: Throwable) {
            send(MotionEvent.ACTION_CANCEL)
            throw error
        }
    }

    // 512 line pairs exceed the 720px Deck thumbnail's Nyquist limit. Check actual display
    // pixels after zoom, independently of successful decoder callbacks or cache entries.
    private fun checkChart(phase: String, scale: Float, tint: Int = 0) {
        check(ins.uiAutomation.rootInActiveWindow?.packageName == ctx.packageName)
        val captureStartNs = System.nanoTime()
        val shot = requireNotNull(ins.uiAutomation.takeScreenshot())
        val captureEndNs = System.nanoTime()
        try {
            val left = shot.width / 4
            val right = shot.width - left
            val expected = 1024 * (right - left) / (0.95f * shot.width * scale)
            var previous = -1
            var transitions = 0
            var colorSamples = 0
            var colorSignal = 0
            for (x in left until right) {
                val pixel = shot.getPixel(x, shot.height / 2)
                val v = Color.green(pixel)
                if (v < 80) {
                    colorSamples++
                    colorSignal += Color.red(pixel) - Color.blue(pixel)
                }
                val band = if (v < 80) 0 else if (v > 175) 1 else continue
                if (previous >= 0 && previous != band) transitions++
                previous = band
            }
            log("phase=$phase visibleEdges=$transitions expected=$expected " +
                "screenshotCallStartNs=$captureStartNs screenshotCallEndNs=$captureEndNs")
            check(abs(transitions - expected) <= expected * 0.1f) { "Missing resolved detail at $phase" }
            if (tint != 0) {
                log("phase=$phase tint=$tint colorSamples=$colorSamples redMinusBlue=$colorSignal")
                check(colorSamples > 0 && tint * colorSignal > colorSamples * 64) {
                    "Incorrect fixture color at $phase"
                }
            }
        } finally {
            shot.recycle()
        }
    }

    // A single grayscale row streamed repeatedly keeps the 50 MP fixture out of the bitmap heap.
    private fun writeChart(out: DataOutputStream, width: Int, tint: Int = 0) {
        fun chunk(type: String, bytes: ByteArray) {
            val tag = type.toByteArray(Charsets.US_ASCII)
            out.writeInt(bytes.size)
            out.write(tag)
            out.write(bytes)
            out.writeInt(CRC32().apply { update(tag); update(bytes) }.value.toInt())
        }
        val height = width * 3 / 4
        out.writeLong(-8552249625308161526L) // PNG signature
        val header = java.nio.ByteBuffer.allocate(13).putInt(width).putInt(height).put(8).array()
        if (tint != 0) header[9] = 2 // RGB, for visual fixture identity.
        chunk("IHDR", header)
        val row = ByteArray(width * (if (tint == 0) 1 else 3) + 1)
        for (x in 0 until width) {
            val bright = x / (width / 1024) % 2 != 0
            if (tint == 0) row[x + 1] = if (bright) -1 else 0
            else {
                val channel = x * 3 + 1
                row[channel] = if (bright) -1 else if (tint > 0) 144.toByte() else 0
                row[channel + 1] = if (bright) -1 else 0
                row[channel + 2] = if (bright) -1 else if (tint < 0) 144.toByte() else 0
            }
        }
        val compressed = ByteArrayOutputStream()
        DeflaterOutputStream(compressed).use { stream -> repeat(height) { stream.write(row) } }
        chunk("IDAT", compressed.toByteArray())
        chunk("IEND", byteArrayOf())
    }

    private fun log(message: String) {
        Log.i("ViewerHD", message)
    }
}
