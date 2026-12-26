package com.tabula.v3

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns as M
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.preferences.TagSelectionMode
import com.tabula.v3.data.preferences.TopBarDisplayMode
import com.tabula.v3.di.CoilSetup
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Run one method per process after CorpusDeviceTest#verify on the dedicated AVD.
 * Supply the four corpus arguments, pre-grant READ_MEDIA_IMAGES, then specify:
 * -e enduranceGroups 8 -e enduranceBatch 40 -e enduranceStyle SHUFFLE -e glass true
 * -e enduranceIdleMs 20000. Only enduranceGroups is required in addition to the corpus.
 *
 * Both card paths measure groups of batch - 1 physical, decoded card changes. The
 * completion screen is separate. Replay alternates direction on one unchanged batch.
 * Pages keeps the same photo. Real recommendation cooldown and caches are not reset.
 * Capture logcat tag DeckEndurance from launch (CSV rows, uptime clock, KiB).
 */
@RunWith(AndroidJUnit4::class)
class DeckEnduranceDeviceTest : ViewerGlassDeviceFixture() {
    @Test fun continuous() = exercise("continuous")
    @Test fun replay() = exercise("replay")
    @Test fun pages() = exercise("pages")
    // Android 15 can reject a second identical signal for the same process.
    // Run this method in separate processes with -e enduranceGroups 1.
    @Test fun trim() = exercise("trim")

    // The base fixture's lateinit activity would retain a destroyed instance until
    // JUnit teardown. Only the dedicated pressure case owns a releasable reference.
    private var trimActivity: Activity? = null
    private val currentActivity get() = trimActivity ?: activity

    private val args = InstrumentationRegistry.getArguments()
    private lateinit var slots: Map<String, Int>
    private lateinit var key: String
    private val visited = mutableSetOf<Int>()
    private var attempts = 0
    private var effective = 0
    private var restore: (() -> Unit)? = null

    // The inherited @After closes the real activity before restoring its preferences.
    @get:Rule
    val scope: ExternalResource = object : ExternalResource() {
        override fun after() {
            trimActivity?.let { remaining ->
                ins.runOnMainSync { remaining.finish() }
                ins.waitForIdleSync()
            }
            restore?.invoke()
        }
    }

    private fun exercise(path: String) {
        assumeTrue("Explicit endurance opt-in required", args.containsKey("enduranceGroups"))
        check(args.getString("corpusAllow") == "emulator-synthetic")
        check(args.getString("corpusPackage") == ctx.packageName && ins.context.packageName == "${ctx.packageName}.test")
        check(Build.VERSION.SDK_INT >= 33)
        check(ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
        val run = requireNotNull(args.getString("corpusRun"))
        val count = requireNotNull(args.getString("corpusCount")).toInt()
        if (path == "trim") {
            check(Build.VERSION.SDK_INT == 35 && ctx.packageName == "com.tabula.v3.glass45.rc1" && count == 5200)
        }
        val fixture = CorpusFixture(ctx, run)
        val groups = requireNotNull(args.getString("enduranceGroups")).toInt()
        val batch = args.getString("enduranceBatch", "40").toInt()
        val idleMs = args.getString("enduranceIdleMs", "20000").toLong()
        val style = SwipeStyle.valueOf(args.getString("enduranceStyle", "SHUFFLE"))
        val glass = args.getString("glass", "true").toBooleanStrict()
        require(groups > 0 && batch in 5..50 && idleMs >= 0)
        if (path == "trim") require(groups == 1)
        slots = fixture.photos(count).mapIndexed { slot, uri -> uri.toString() to slot }.toMap()
        check(slots.size == count)
        val original = isolatedRows()
        key = "${ctx.packageName},${Process.myPid()},$run,$count,$path,$style,$glass,$batch"
        log("kind,package,pid,run,count,path,style,glass,batch,group,phase,uptimeMs,elapsedMs," +
            "attempts,effective,unique,slot,pssKiB,dalvikPssKiB,nativePssKiB,graphicsKiB," +
            "javaUsedKiB,nativeAllocatedKiB,coilUsedKiB,coilLimitKiB,coilDiskKiB")
        // Every measured process starts with its requested batch size. A tail
        // from the previous test would correctly override it on first entry.
        if (ctx.packageName == "com.tabula.v3.glass45.rc1") {
            val file = java.io.File(ctx.noBackupFilesDir, "deck-tail.bin")
            check(!file.exists() || file.delete())
        }
        prepare(batch, style, glass)
        launchMain(path)
        val first = front()
        visited.add(first.slot)
        visible("1/$batch")
        SystemClock.sleep(2_000)
        sample(0, "warm", first.slot)
        val last = if (path == "pages" || path == "trim") {
            for (group in 1..groups) {
                if (path == "trim") trimCycle(group, first) else pageCycle(group, first)
            }
            first
        } else {
            cardCycles(first, groups, batch, style, replay = path == "replay")
        }
        SystemClock.sleep(idleMs)
        check(front().slot == last.slot)
        sample(groups, "idle", last.slot, idleMs)
        if (path == "trim") observeCollection(groups, last.slot, finishTrim())
        check(original == isolatedRows() && fixture.photos(count).map { it.toString() } == slots.keys.toList()) {
            "Synthetic image identities or generations changed"
        }
        log("DONE,$key,$groups,verified,${now()},0,$attempts,$effective,${visited.size},${last.slot}")
    }

    private fun launchMain(path: String) {
        val main = ins.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        if (path == "trim") trimActivity = main else activity = main
    }

    // Only compare IDs and generations outside the fixture query. Refuse a mixed library
    // before MainActivity can load it, even if a foreign image is pending or in trash.
    private fun isolatedRows(): Map<String, Long> {
        val query = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val columns = arrayOf(M.VOLUME_NAME, M._ID, M.GENERATION_MODIFIED)
        return requireNotNull(ctx.contentResolver.query(
            images, columns, query, null
        )).use { cursor ->
            check(cursor.count == slots.size) { "Dedicated corpus-only AVD required" }
            val result = mutableMapOf<String, Long>()
            while (cursor.moveToNext()) {
                val volume = MediaStore.Images.Media.getContentUri(cursor.getString(0))
                val item = ContentUris.withAppendedId(volume, cursor.getLong(1)).toString()
                check(item in slots && result.put(item, cursor.getLong(2)) == null) { "Foreign or repeated media identity" }
            }
            result
        }
    }

    private fun prepare(batch: Int, style: SwipeStyle, glass: Boolean) {
        val onboarding = prefs.hasCompletedOnboarding
        val disclaimer = prefs.hasAcknowledgedDisclaimer
        val previousMode = prefs.recommendMode
        val previousBatch = prefs.batchSize
        val previousStyle = prefs.swipeStyle
        val previousGlass = prefs.liquidGlassLabEnabled
        val previousTag = prefs.tagSelectionMode
        val previousTop = prefs.topBarDisplayMode
        val reviewed = prefs.totalReviewedCount
        restore = {
            ins.runOnMainSync {
                CardLiveBadgeProbe.active = null
                CardLiveBadgeProbe.enabled = false
            }
            prefs.hasCompletedOnboarding = onboarding
            prefs.hasAcknowledgedDisclaimer = disclaimer
            prefs.recommendMode = previousMode
            prefs.batchSize = previousBatch
            prefs.swipeStyle = previousStyle
            prefs.liquidGlassLabEnabled = previousGlass
            prefs.tagSelectionMode = previousTag
            prefs.topBarDisplayMode = previousTop
            prefs.totalReviewedCount = reviewed
        }
        prefs.hasCompletedOnboarding = true
        prefs.hasAcknowledgedDisclaimer = true
        prefs.recommendMode = RecommendMode.RANDOM_WALK
        prefs.batchSize = batch
        prefs.swipeStyle = style
        prefs.liquidGlassLabEnabled = glass
        prefs.tagSelectionMode = TagSelectionMode.LIST_POPUP
        prefs.topBarDisplayMode = TopBarDisplayMode.INDEX
        ins.runOnMainSync { CardLiveBadgeProbe.enabled = true }
    }

    private data class Front(val slot: Int, val rect: Rect, val identity: String)

    // Only the lightweight main-thread probe is polled inside a series of gestures.
    // Do not retain image/backdrop objects across steps or measure frame time here.
    private fun front(after: Int? = null): Front {
        var ready: Front? = null
        val offset = IntArray(2)
        val window = IntArray(2)
        await("settled decoded card after slot=$after attempts=$attempts", if (after == null) 45_000L else 8_000L) {
            ins.runOnMainSync {
                val activity = currentActivity
                if (!activity.hasWindowFocus()) return@runOnMainSync
                val photo = CardLiveBadgeProbe.active?.invoke() ?: return@runOnMainSync
                val area = photo.imageWindow ?: return@runOnMainSync
                if (!photo.settled || !photo.photoDecoded || area.width <= 0 || area.height <= 0) return@runOnMainSync
                val slot = slots.getValue(photo.photoUri)
                if (slot == after) return@runOnMainSync
                activity.window.decorView.getLocationOnScreen(offset)
                activity.window.decorView.getLocationInWindow(window)
                val rect = Rect(area.left, area.top, area.right, area.bottom)
                rect.offset(offset[0] - window[0], offset[1] - window[1])
                val id = photo.photoUri.substringAfterLast('/')
                ready = Front(slot, rect, "${MediaStore.VOLUME_EXTERNAL_PRIMARY}|$id")
            }
            ready != null
        }
        return requireNotNull(ready)
    }

    private fun cardCycles(
        first: Front, groups: Int, batch: Int, style: SwipeStyle, replay: Boolean
    ): Front {
        var card = first
        val forward = if (style == SwipeStyle.DRAW) 1 else -1
        var previous = emptyList<Int>()
        for (group in 1..groups) {
            if (group > 1 && !replay) {
                val boundary = now()
                horizontal(card, forward)
                tapSettledButton("再来一组")
                visible("1/$batch")
                card = front()
                visited.add(card.slot)
                event(group, "next_batch", card.slot, boundary)
            }
            val reverse = replay && group % 2 == 0
            val direction = if (reverse) -forward else forward
            val sequence = mutableListOf(card.slot)
            val started = now()
            event(group, "begin", card.slot, started)
            repeat(batch - 1) { step ->
                attempts++
                horizontal(card, direction)
                card = front(after = card.slot)
                check(card.slot !in sequence) { "Repeated slot ${card.slot} within group $group" }
                if (replay && group > 1) {
                    check(card.slot == previous[batch - step - 2]) { "Wrong replay slot group=$group step=$step" }
                }
                effective++
                sequence.add(card.slot)
                visited.add(card.slot)
            }
            val elapsed = now() - started
            event(group, "end", card.slot, started)
            visible(if (reverse) "1/$batch" else "$batch/$batch")
            log("SLOTS,$key,$group,${sequence.joinToString("|")}")
            previous = sequence
            SystemClock.sleep(2_000)
            check(front().slot == card.slot)
            sample(group, "deck", card.slot, elapsed)
        }
        check(effective == groups * (batch - 1) && attempts == effective)
        return card
    }

    private fun horizontal(card: Front, direction: Int) {
        val r = card.rect
        val half = direction * minOf(r.width() / 4, displayBounds().width() / 4)
        swipe(r.centerX() - half, r.centerY(), r.centerX() + half, r.centerY())
    }

    // Settings semantics can appear during the 280 ms slide-in. Observe the actual
    // hit area, then inject one touch. The completion button needs no animation cue.
    private fun tapSettledButton(label: String) {
        var stableSince = now()
        var target: Rect? = null
        await("settled enabled $label", diagnostics = { "button=$target" }) {
            val node = nodes().firstOrNull {
                it.isVisibleToUser && (it.text?.toString() == label || it.contentDescription?.toString() == label)
            }
            val button = generateSequence(node) { it.parent }.firstOrNull { it.isClickable }
            val rect = button?.takeIf {
                it.isVisibleToUser && it.isEnabled &&
                    it.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_CLICK }
            }?.let(::bounds)?.takeIf { !it.isEmpty && displayBounds().contains(it) }
            if (rect != target) {
                target = rect
                stableSince = now()
            }
            rect != null && now() - stableSince >= 300
        }
        val r = requireNotNull(target)
        tap(r.centerX(), r.centerY())
    }

    private fun pageCycle(group: Int, first: Front) {
        fun same(): Rect {
            val current = front()
            check(current.slot == first.slot && current.identity == first.identity) {
                "Changed photos in page cycle $group: expected slot=${first.slot}, actual slot=${current.slot}"
            }
            return current.rect
        }

        val started = now()
        same().let { tap(it.centerX(), it.centerY()) }
        visible("viewer_overlay:${first.identity}")
        waitForControlAction("分享当前照片")
        SystemClock.sleep(900)
        sample(group, "viewer", first.slot)
        ins.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        waitForViewerToClose()
        val card = same()
        swipe(card.centerX(), card.centerY(), card.centerX(), displayBounds().height() * 85 / 100)
        visible("选择相册")
        SystemClock.sleep(900)
        sample(group, "sheet", first.slot)
        ins.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        visible("选择图集")
        same()
        click("图库")
        visible("暂存清理")
        SystemClock.sleep(1_100)
        sample(group, "gallery", first.slot)
        click("卡片")
        visible("选择图集")
        same()
        click("设置")
        visible("主题模式")
        sample(group, "settings", first.slot)
        tapSettledButton("返回")
        // Settings keeps Deck composed behind it, so a decoded card alone is insufficient.
        await("settings dismissed and deck visible in cycle $group") {
            val visibleNodes = nodes().filter { it.isVisibleToUser }
            visibleNodes.none { it.text?.toString() == "主题模式" || it.contentDescription?.toString() == "返回" } &&
                visibleNodes.any { it.contentDescription?.toString() == "选择图集" }
        }
        same()

        shell("input keyevent KEYCODE_HOME")
        awaitStage(Stage.STOPPED)
        SystemClock.sleep(1_000)
        sample(group, "background", first.slot)
        val resume = now()
        shell("am start --activity-single-top -n ${ctx.packageName}/com.tabula.v3.MainActivity")
        awaitStage(Stage.RESUMED)
        same()
        event(group, "resume", first.slot, resume)
        SystemClock.sleep(2_000)
        visible("选择图集")
        same()
        sample(group, "deck", first.slot, now() - started)
    }

    private fun trimCycle(group: Int, first: Front) {
        fun same() = front().also {
            check(it.slot == first.slot && it.identity == first.identity) { "Changed card in trim cycle $group" }
        }
        shell("input keyevent KEYCODE_HOME")
        awaitStage(Stage.STOPPED)
        SystemClock.sleep(1_000)
        sample(group, "trim_before", first.slot)

        // The instrumentation runner still has foreground importance when the
        // activity stops. AMS rejects BACKGROUND here. Confirm actual delivery.
        val levels = CopyOnWriteArrayList<Int>()
        val pressure = CountDownLatch(1)
        val callbacks = object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
            override fun onLowMemory() = Unit
            override fun onTrimMemory(level: Int) {
                levels.add(level)
                if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) pressure.countDown()
            }
        }
        val sent = now()
        ctx.applicationContext.registerComponentCallbacks(callbacks)
        try {
            sendPressure(group, first.slot)
            check(pressure.await(3, TimeUnit.SECONDS)) { "Missing pressure signal, delivered $levels" }
            SystemClock.sleep(1_000)
        } finally {
            ctx.applicationContext.unregisterComponentCallbacks(callbacks)
        }
        awaitStage(Stage.STOPPED)
        event(group, "trim_levels_${levels.joinToString("|").ifEmpty { "none" }}", first.slot, sent)
        sample(group, "trim_after", first.slot, now() - sent)

        val resume = now()
        shell("am start --activity-single-top -n ${ctx.packageName}/com.tabula.v3.MainActivity")
        awaitStage(Stage.RESUMED)
        same()
        event(group, "trim_resume", first.slot, resume)
        SystemClock.sleep(2_000)
        visible("选择图集")
        val card = same().rect
        sample(group, "trim_deck", first.slot)
        tap(card.centerX(), card.centerY())
        visible("viewer_overlay:${first.identity}")
        waitForControlAction("分享当前照片")
        SystemClock.sleep(900)
        sample(group, "trim_viewer", first.slot)
        ins.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        waitForViewerToClose()
        same()
    }

    private fun sendPressure(group: Int, slot: Int) {
        val before = ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }
        event(group, "pressure_before_${before.lastTrimLevel}_importance_${before.importance}", slot, now())
        // No caller-controlled shell input. The package and OS are checked in exercise().
        val streams = ins.uiAutomation.executeShellCommandRw("sh")
        val result = ParcelFileDescriptor.AutoCloseInputStream(streams[0]).bufferedReader().use { reader ->
            ParcelFileDescriptor.AutoCloseOutputStream(streams[1]).bufferedWriter().use { writer ->
                writer.write("am send-trim-memory com.tabula.v3.glass45.rc1 RUNNING_CRITICAL 2>&1\n")
                writer.write("echo return_code=\$?\n")
            }
            reader.readText().trim()
        }
        val receipt = result.replace(Regex("[^a-zA-Z0-9=_-]+"), "_").take(300)
        event(group, "pressure_$receipt", slot, now())
        check(result.lineSequence().last() == "return_code=0") { "Pressure request failed: $result" }
    }

    private fun finishTrim(): WeakReference<Activity> {
        val main = checkNotNull(trimActivity)
        ins.runOnMainSync { main.finish() }
        awaitStage(Stage.DESTROYED)
        ins.waitForIdleSync()
        trimActivity = null
        return WeakReference(main)
    }

    private fun observeCollection(group: Int, slot: Int, ref: WeakReference<Activity>) {
        sample(group, "destroyed", slot)
        val start = now()
        for (attempt in 1..5) {
            SystemClock.sleep(1_000)
            Runtime.getRuntime().gc()
            SystemClock.sleep(250)
            if (ref.get() == null) {
                sample(group, "activity_collected_$attempt", slot, now() - start)
                return
            }
        }
        // A bounded observation cannot establish a leak.
        sample(group, "activity_collection_unobserved", slot, now() - start)
    }

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(ins.uiAutomation.executeShellCommand(command)).use {
            it.readBytes()
        }
    }

    private fun awaitStage(stage: Stage) {
        await("MainActivity $stage") {
            var reached = false
            ins.runOnMainSync {
                reached = ActivityLifecycleMonitorRegistry.getInstance().getLifecycleStageOf(currentActivity) == stage
            }
            reached
        }
    }

    private fun visible(label: String): Rect {
        var result: Rect? = null
        await(label) {
            result = nodes().firstOrNull {
                it.isVisibleToUser && (it.text?.toString() == label || it.contentDescription?.toString() == label)
            }?.let(::bounds)
            result != null
        }
        return requireNotNull(result)
    }

    private fun click(label: String) {
        val r = visible(label)
        tap(r.centerX(), r.centerY())
    }

    private fun event(group: Int, phase: String, slot: Int, start: Long) {
        val time = now()
        log("EVENT,$key,$group,$phase,$time,${time - start},$attempts,$effective,${visited.size},$slot")
    }

    private fun sample(group: Int, phase: String, slot: Int, elapsed: Long = 0) {
        val time = now()
        val mem = Debug.MemoryInfo()
        Debug.getMemoryInfo(mem)
        val graphics = mem.getMemoryStat("summary.graphics")?.toIntOrNull() ?: -1
        val rt = Runtime.getRuntime()
        val used = (rt.totalMemory() - rt.freeMemory()) / 1024
        val cache = CoilSetup.getCacheStats(ctx)
        log("MEM,$key,$group,$phase,$time,$elapsed,$attempts,$effective,${visited.size},$slot," +
            "${mem.totalPss},${mem.dalvikPss},${mem.nativePss},$graphics,$used,${Debug.getNativeHeapAllocatedSize() / 1024}," +
            "${cache.memoryCacheSize / 1024},${cache.memoryCacheMaxSize / 1024},${cache.diskCacheSize / 1024}")
    }

    private fun now() = SystemClock.uptimeMillis()
    private fun log(row: String) { Log.i("DeckEndurance", row) }
}
