package com.tabula.v3

import android.Manifest
import android.content.ContentUris
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns as M
import android.provider.Settings
import android.util.Log
import android.view.FrameMetrics
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewTreeObserver
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.di.CoilSetup
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import com.tabula.v3.ui.screens.DeckScreen
import com.tabula.v3.ui.theme.TabulaTheme
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Dedicated API 35+ corpus AVD. One process per case. Pass the four corpus arguments and
 * -e frameCase a1 -e frameStyle SHUFFLE|DRAW -e framePeriodMs 850|420 -e frameInputs 20.
 * Optional -e frameDecode true adds requests.csv and decodes.csv, including warm-up and
 * teardown. Join by request_id and compare to summary.csv start_ns/end_ns. Use a separate
 * diagnostic run because listener callbacks add overhead.
 * Only the recommendation is fixed. No Compose test clock or image loader substitution.
 * All timestamps use the System.nanoTime clock. Observations are of the current card at
 * draw dispatch, NOT proof of pixels reaching the display. Unknown metrics stay -1.
 */
@RunWith(AndroidJUnit4::class)
class DeckFramesDeviceTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val automation by lazy { ins.uiAutomation }
    private lateinit var slots: Map<String, Int>
    private val kept = mutableListOf<Pair<Long, Int>>()
    private val draws = ArrayList<Front>(4096)
    private val frames = ArrayList<Frame>(4096)
    private val inputs = mutableListOf<Swipe>()

    private data class Frame(
        val intended: Long, val vsync: Long, val total: Long, val gpu: Long,
        val deadline: Long, val dropped: Int, val callback: Long
    ) {
        val slow get() = if (total < 0 || deadline <= 0) -1 else if (total > deadline) 1 else 0
    }

    private data class Swipe(val planned: Long, val down: Long, val up: Long, val failures: Int)

    private data class Front(val time: Long, val slot: Int, val decoded: Boolean, val settled: Boolean) {
        val ready get() = slot >= 0 && decoded && settled
    }

    private fun front(): Front {
        val probe = CardLiveBadgeProbe.active?.invoke()
        return Front(System.nanoTime(), if (probe == null) -1 else slots[probe.photoUri] ?: -2,
            probe?.photoDecoded == true, probe?.settled == true)
    }

    // Reject mixed libraries, including any pending or trashed image, before repository access.
    private fun generations(): Map<String, Long> {
        val query = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        return requireNotNull(ctx.contentResolver.query(
            collection, arrayOf(M.VOLUME_NAME, M._ID, M.GENERATION_MODIFIED), query, null
        )).use { cursor ->
            check(cursor.count == slots.size)
            val result = mutableMapOf<String, Long>()
            while (cursor.moveToNext()) {
                val base = MediaStore.Images.Media.getContentUri(cursor.getString(0))
                val item = ContentUris.withAppendedId(base, cursor.getLong(1)).toString()
                check(item in slots && result.put(item, cursor.getLong(2)) == null)
            }
            result
        }
    }

    @Test fun swipe() {
        assumeTrue("Frame measurement requires explicit opt-in", args.containsKey("frameCase"))
        check(Build.VERSION.SDK_INT >= 35)
        check(args.getString("corpusAllow") == "emulator-synthetic")
        check(args.getString("corpusPackage") == ctx.packageName && ins.context.packageName == "${ctx.packageName}.test")
        check(ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
        val run = requireNotNull(args.getString("corpusRun"))
        val count = requireNotNull(args.getString("corpusCount")).toInt()
        val case = requireNotNull(args.getString("frameCase"))
        val style = SwipeStyle.valueOf(requireNotNull(args.getString("frameStyle")))
        val period = requireNotNull(args.getString("framePeriodMs")).toLong()
        val n = args.getString("frameInputs", "20").toInt()
        require(case.matches(Regex("[a-zA-Z0-9_-]{1,64}")) && period in 250..2000 && n in 1..40)
        val fixture = CorpusFixture(ctx, run)
        val photos = fixture.photos(count)
        slots = photos.mapIndexed { i, uri -> uri.toString() to i }.toMap()
        check(slots.size == count)
        val before = generations()
        val library = runBlocking { LocalImageRepository(ctx).loadAllData() }
        val all = library.imagesExcludingTabula
        val byUri = all.associateBy { it.uri }
        check(all.size == count && byUri.keys == photos.toSet())

        // Two warm-up swipes. DRAW can request up to index 11 during warm-up.
        val order = (20..31).toList() + listOf(0, 1, 2, 8, 100, 101, 3, 4, 5, 9, 10, 18) + (32..57)
        val batch = order.map { byUri.getValue(photos[it]) }
        val out = File(requireNotNull(ctx.getExternalFilesDir(null)), "deck-frames/$case")
        check(out.mkdirs()) { "Use a new frameCase for each run" }
        val cache = CoilSetup.getCacheStats(ctx)
        val decode = if (args.getString("frameDecode") == "true") CardDecodeStats(ctx, slots) else null
        var batchOk = false
        var unexpected = false
        try {
            decode?.attach()
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                lateinit var window: Window
                scenario.onActivity { host ->
                    check(!CardLiveBadgeProbe.enabled && CardLiveBadgeProbe.active == null)
                    CardLiveBadgeProbe.enabled = true
                    window = host.window
                    val bars = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT)
                    host.enableEdgeToEdge(bars, bars)
                    host.setContent {
                        TabulaTheme(darkTheme = false, liquidGlassEnabled = true) {
                            DeckScreen(
                                allImages = all, batchSize = batch.size, isLoading = false,
                                systemBuckets = library.systemBuckets,
                                showHdrBadges = true, showMotionBadges = true, swipeStyle = style,
                                getRecommendedBatch = { _, _ -> batch },
                                onBatchChanged = { if (it.isNotEmpty()) batchOk = it == batch },
                                onKeep = { kept.add(System.nanoTime() to slots.getValue(it.uri.toString())) },
                                onRemove = { _, _ -> unexpected = true },
                                onNavigateToSettings = { unexpected = true },
                                onNavigateToTrash = { unexpected = true }
                            )
                        }
                    }
                }
                val view = window.decorView
                fun awaitReady(index: Int) {
                    val timeout = SystemClock.uptimeMillis() + 15_000
                    while (true) {
                        var ready = false
                        ins.runOnMainSync {
                            val state = front()
                            ready = view.hasWindowFocus() && batchOk && kept.size == index &&
                                state.ready && state.slot == order[index]
                        }
                        if (ready) return
                        check(SystemClock.uptimeMillis() < timeout) { "Warm-up failed at index=$index" }
                        SystemClock.sleep(80)
                    }
                }
                awaitReady(0)
                check(view.isHardwareAccelerated)
                val width = view.width
                val height = view.height
                val hz = view.display.refreshRate
                val x = width * .5f
                val dx = width * if (style == SwipeStyle.SHUFFLE) -.38f else .38f
                val y = height * .5f
                repeat(2) { i ->
                    check(inject(x, y, dx, System.nanoTime()).failures == 0)
                    awaitReady(i + 1)
                }
                SystemClock.sleep(1200)
                val warm = CoilSetup.getCacheStats(ctx)
                val listener = Window.OnFrameMetricsAvailableListener { _, f, dropped ->
                    frames.add(Frame(
                        f.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP), f.getMetric(FrameMetrics.VSYNC_TIMESTAMP),
                        f.getMetric(FrameMetrics.TOTAL_DURATION), f.getMetric(FrameMetrics.GPU_DURATION),
                        f.getMetric(FrameMetrics.DEADLINE), dropped, System.nanoTime()
                    ))
                }
                val observer = ViewTreeObserver.OnDrawListener { draws.add(front()) }
                val thread = HandlerThread("DeckFrames").apply { start() }
                lateinit var last: Front
                try {
                    ins.runOnMainSync {
                        window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
                        view.viewTreeObserver.addOnDrawListener(observer)
                    }
                    val start = System.nanoTime()
                    repeat(n) { i -> inputs.add(inject(x, y, dx, start + i * period * 1_000_000)) }
                    // Let the last animation and pending metrics drain. Use vsync, not
                    // callback time, to select the measured frames.
                    waitFor(inputs.last().up + 1_350_000_000L)
                } finally {
                    try {
                        ins.runOnMainSync {
                            last = front()
                            if (!view.hasWindowFocus()) unexpected = true
                            view.viewTreeObserver.removeOnDrawListener(observer)
                            window.removeOnFrameMetricsAvailableListener(listener)
                        }
                    } finally {
                        thread.quitSafely()
                        thread.join(5000)
                        check(!thread.isAlive)
                    }
                }
                val start = inputs.first().down
                val end = inputs.last().up + 1_000_000_000L
                val measured = frames.filter { it.intended in start until end }
                val changes = kept.drop(2)
                val expected = order.drop(2)
                val actual = draws.filter { it.slot >= 0 }.map { it.slot }.distinct()
                val orderOk = batchOk && kept.map { it.second } == order.take(kept.size) &&
                    actual.all { it in expected.take(changes.size + 1) } && draws.none { it.slot == -2 }
                val finalOk = last.ready && last.slot == expected.getOrNull(changes.size)
                val complete = inputs.all { it.failures == 0 } && changes.size == n && orderOk && finalOk
                val after = CoilSetup.getCacheStats(ctx)
                val unchanged = before == generations() && photos == fixture.photos(count)
                val scale = Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, -1f)
                fun csv(file: String, header: String, lines: List<String>) {
                    File(out, "$file.csv").bufferedWriter().use { writer ->
                        writer.appendLine(header)
                        lines.forEach { writer.appendLine(it) }
                    }
                }
                csv("batch", "index,slot,media_id,width,height,bytes", batch.mapIndexed { i, p ->
                    "$i,${order[i]},${p.id},${p.width},${p.height},${p.size}"
                })
                csv("frames", "measured,intended_vsync_ns,vsync_ns,total_ns,gpu_ns,deadline_ns,slow,dropped,callback_ns",
                    frames.map { f ->
                        "${f.intended in start until end},${f.intended},${f.vsync},${f.total},${f.gpu}," +
                            "${f.deadline},${f.slow},${f.dropped},${f.callback}"
                    })
                csv("draws", "draw_ns,slot,decoded,settled,ready", draws.map {
                    "${it.time},${it.slot},${it.decoded},${it.settled},${it.ready}"
                })
                // An interval can have zero or multiple commits. Do not pair gestures
                // to the nth commit when the input rate exceeds the animation rate.
                csv("inputs", "ordinal,planned_ns,down_ns,up_ns,failed_events,commits,slot_at_last_draw",
                    inputs.mapIndexed { i, s ->
                        val until = inputs.getOrNull(i + 1)?.down ?: last.time
                        val commits = changes.count { it.first in s.down until until }
                        val slot = draws.lastOrNull { it.time < until }?.slot ?: -1
                        "$i,${s.planned},${s.down},${s.up},${s.failures},$commits,$slot"
                    })
                csv("changes", "ordinal,commit_ns,from_slot,expected_to_slot,first_draw_ns,decoded_draw_ns,ready_draw_ns",
                    changes.mapIndexed { i, (time, from) ->
                        val to = expected.getOrNull(i + 1) ?: -1
                        val until = changes.getOrNull(i + 1)?.first ?: last.time
                        val observations = draws.filter { it.time in time until until && it.slot == to }
                        "$i,$time,$from,$to,${observations.firstOrNull()?.time ?: -1}," +
                            "${observations.firstOrNull { it.decoded }?.time ?: -1}," +
                            "${observations.firstOrNull { it.ready }?.time ?: -1}"
                    })
                val summary = "$case,${ctx.packageName},${Process.myPid()},$run,$count,${Build.VERSION.SDK_INT}," +
                    "${Build.HARDWARE},$width,$height,${ctx.resources.displayMetrics.densityDpi},$hz,$scale," +
                    "$style,true,$period,180,$start,$end,$n,${changes.size},${measured.size}," +
                    "${measured.count { it.slow == 1 }},${measured.count { it.slow == -1 }},${measured.sumOf { it.dropped }}," +
                    "${draws.count { it.slot >= 0 && !it.decoded }},${draws.count { it.slot < 0 }}," +
                    "${last.time},${last.slot},$finalOk,$orderOk,$complete,$unexpected,$unchanged," +
                    "${cache.memoryCacheSize},${warm.memoryCacheSize},${after.memoryCacheSize},${warm.memoryCacheMaxSize}," +
                    "${cache.diskCacheSize},${after.diskCacheSize}"
                csv("summary", "case,package,pid,run,count,api,hardware,width,height,dpi,hz,animator_scale," +
                    "style,glass,period_ms,gesture_ms,start_ns,end_ns,inputs,changes,frames,slow,unknown_slow,dropped," +
                    "undecoded_draws,unknown_draws,final_ns,final_slot,final_ok,order_ok,complete,unexpected,unchanged," +
                    "coil_before,coil_warm,coil_after,coil_limit,disk_before,disk_after", listOf(summary))
                Log.i("DeckFrames", summary)
                // Fast inputs may be intentionally ignored during animation. Such runs
                // retain complete=false and cannot stand in for matched-work timings.
                check(unchanged && !unexpected && orderOk && finalOk && changes.size in 1..n)
                check(inputs.all { it.failures == 0 } && measured.any { it.total > 0 } && draws.isNotEmpty())
            }
        } finally {
            try {
                ins.runOnMainSync {
                    CardLiveBadgeProbe.enabled = false
                    CardLiveBadgeProbe.active = null
                }
            } finally {
                decode?.detachAndWrite(out)
            }
        }
        decode?.verify()
    }

    private fun waitFor(target: Long) {
        val left = target - System.nanoTime()
        if (left > 0) SystemClock.sleep((left + 999_999) / 1_000_000)
    }

    private fun inject(x: Float, y: Float, dx: Float, planned: Long): Swipe {
        waitFor(planned)
        val down = System.nanoTime()
        val stamp = SystemClock.uptimeMillis()
        var up = down
        var failures = 0
        for (i in 0..15) {
            waitFor(down + i * 12_000_000L)
            val action = when (i) {
                0 -> MotionEvent.ACTION_DOWN
                15 -> MotionEvent.ACTION_UP
                else -> MotionEvent.ACTION_MOVE
            }
            val e = MotionEvent.obtain(stamp, SystemClock.uptimeMillis(), action, x + dx * i / 15f, y, 0)
            try {
                e.source = InputDevice.SOURCE_TOUCHSCREEN
                if (action == MotionEvent.ACTION_UP) up = System.nanoTime()
                if (!automation.injectInputEvent(e, false)) failures++
            } finally {
                e.recycle()
            }
        }
        return Swipe(planned, down, up, failures)
    }
}
