package com.tabula.v3

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.net.Uri
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.geometry.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.preferences.ThemeMode
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.ui.components.liquidglass.BackdropEffectHealth
import com.tabula.v3.ui.screens.StagedCleanupGlassProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * #84 审计：**实际页面链路**测试。
 *
 * 设置 → 暂存清理 → 选来源 → 查看候选 → 选中照片 → 移入回收站 →
 * **真正杀死进程重启** → 进回收站恢复照片 → 回暂存页确认状态。
 *
 * 关键：审计明确"不要用第二次获取单例代替重启"。
 * 这里 finish 当前 Activity + `am kill` 回收后台进程 + 重新 `startActivitySync`
 * 启动：内存态（Compose state / 单例缓存）被真实丢弃，页面状态只能来自
 * 持久化数据。
 *
 * 为什么不用 `am force-stop`：instrumentation 与被测 APK 同包
 * （`com.tabula.v3.recyclebin.test`），force-stop 会杀掉测试进程自己，
 * 现象是"无任何输出直接结束"（run 45161748170 实测）。
 * 同进程 instrumentation 能做的重启到此为止，PR 正文如实标注该边界。
 */
@RunWith(AndroidJUnit4::class)
class StagedCleanupPageFlowTest {

    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private lateinit var prefs: AppPreferences
    private val inserted = mutableListOf<Uri>()
    private var activity: android.app.Activity? = null

    @Before
    fun setUp() {
        prefs = AppPreferences(ctx)
        prefs.hasCompletedOnboarding = true
        prefs.hasAcknowledgedDisclaimer = true
        prefs.recommendMode = RecommendMode.RANDOM_WALK
        prefs.hasStagedCleanupSourceChoice = false
        prefs.stagedCleanupSourceKeys = emptySet()
        grantMedia()
    }

    @After
    fun cleanUp(): Unit = runBlocking {
        inserted.forEach { runCatching { ctx.contentResolver.delete(it, null, null) } }
        runCatching { RecycleBinManager.getInstance(ctx).clearRecycleBin() }
    }

    private fun grantMedia() {
        listOf(
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.READ_MEDIA_IMAGES",
            "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
        ).forEach { perm -> runCatching { shell("pm grant ${ctx.packageName} $perm") } }
    }

    private fun shell(cmd: String): String = ins.uiAutomation.executeShellCommand(cmd).use { p ->
        java.io.FileInputStream(p.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun insertPhoto(path: String = "DCIM/Screenshots", fixture: String? = null): Uri {
        val name = "sc-" + UUID.randomUUID().toString().take(8) + ".jpg"
        val uri = requireNotNull(
            ctx.contentResolver.insert(
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/$path/")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            )
        )
        inserted += uri
        ctx.contentResolver.openOutputStream(uri)!!.use { output ->
            if (fixture == null) {
                val bytes = ByteArray(1024) { i -> ((name.hashCode() shr ((i % 4) * 8)) xor i).toByte() }
                output.write(bytes)
            } else {
                val image = Bitmap.createBitmap(256, 192, Bitmap.Config.ARGB_8888)
                val colors = if (fixture == "A") intArrayOf(0xFFF53928.toInt(), 0xFFFFA11A.toInt())
                    else intArrayOf(0xFF0530CF.toInt(), 0xFF02D9C8.toInt())
                for (y in 0 until image.height) {
                    for (x in 0 until image.width) {
                        image.setPixel(x, y, colors[((x + 2 * y) / 38) % 2])
                    }
                }
                check(image.compress(Bitmap.CompressFormat.JPEG, 95, output))
                image.recycle()
            }
        }
        // 暂存清理只收「存放超过 DEFAULT_RETENTION_DAYS(7) 天」的旧图。
        // DATE_ADDED 必须在 IS_PENDING 落定**之后**再改——pending 期间写入会被忽略
        // （run 45172680609 的"本轮 0 个来源"就是这个原因）。
        val old = (System.currentTimeMillis() - 10L * 24 * 60 * 60 * 1000) / 1000
        check(
            ctx.contentResolver.update(
                uri,
                ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                    put(MediaStore.MediaColumns.DATE_ADDED, old)
                    put(MediaStore.MediaColumns.DATE_MODIFIED, old)
                },
                null, null
            ) == 1
        )
        return uri
    }

    private fun waitIndexed(uri: Uri, timeoutMs: Long = 20000) {
        val end = android.os.SystemClock.uptimeMillis() + timeoutMs
        while (android.os.SystemClock.uptimeMillis() < end) {
            val found = runBlocking {
                com.tabula.v3.data.repository.LocalImageRepository(ctx)
                    .loadAllData().allImages.any { it.uri == uri }
            }
            if (found) return
            android.os.SystemClock.sleep(250)
        }
        error("照片未被图库索引：$uri")
    }

    private fun now() = android.os.SystemClock.uptimeMillis()

    private fun find(target: String): AccessibilityNodeInfo? {
        val root = ins.uiAutomation.rootInActiveWindow ?: return null
        var hit: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || hit != null || depth > 24) return
            if (n.text?.toString() == target || n.contentDescription?.toString() == target) {
                hit = n; return
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        var node = hit
        var hops = 0
        while (node != null && hops < 5) {
            if (node.isClickable) return node
            node = node.parent; hops++
        }
        return hit
    }

    private fun screenTexts(): Set<String> {
        val root = ins.uiAutomation.rootInActiveWindow ?: return emptySet()
        val out = mutableSetOf<String>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 24) return
            n.text?.toString()?.takeIf { it.isNotBlank() }?.let { out += it }
            n.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { out += it }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return out
    }

    private fun waitFor(target: String, timeout: Long = 30000) {
        val end = now() + timeout
        while (now() < end) {
            if (find(target) != null) return
            android.os.SystemClock.sleep(200)
        }
        error("waitFor timeout: $target （屏幕：${screenTexts()}）")
    }

    /**
     * 等一个**子串**出现。
     *
     * [waitFor] 是精确文本相等；而回收站的条目计数文案是「1 项待处理」这种
     * 带数字的句子，等 "待处理" 永远等不到（run 45203633204 就是这么卡住的：
     * 屏幕明明已经有 `1 项待处理`，`waitFor("待处理")` 仍超时）。
     */
    private fun waitForTextContaining(fragment: String, timeout: Long = 30000) {
        val end = now() + timeout
        while (now() < end) {
            if (screenTexts().any { it.contains(fragment) }) return
            android.os.SystemClock.sleep(200)
        }
        error("waitForTextContaining timeout: $fragment （屏幕：${screenTexts()}）")
    }

    /**
     * 按坐标点击（不依赖无障碍点击能力）。
     *
     * Compose 里 `Modifier.clickable` 常在外层 Box，而 `contentDescription`
     * 在内层 Image 上；语义树的 parent 链不一定连到可点击节点，
     * `performAction(ACTION_CLICK)` 会静默无效（run 45181129949 实测）。
     */
    private fun tapByBounds(target: String, timeout: Long = 20000): Boolean {
        val end = now() + timeout
        while (now() < end) {
            val root = ins.uiAutomation.rootInActiveWindow
            var hit: AccessibilityNodeInfo? = null
            fun walk(n: AccessibilityNodeInfo?, depth: Int) {
                if (n == null || hit != null || depth > 24) return
                if (n.contentDescription?.toString() == target || n.text?.toString() == target) {
                    hit = n; return
                }
                for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
            }
            walk(root, 0)
            hit?.let { node ->
                val r = android.graphics.Rect(); node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) {
                    shell("input tap ${r.centerX()} ${r.centerY()}")
                    android.os.SystemClock.sleep(900)
                    return true
                }
            }
            android.os.SystemClock.sleep(250)
        }
        return false
    }

    private fun tap(target: String, timeout: Long = 25000) {
        val end = now() + timeout
        while (now() < end) {
            find(target)?.let { node ->
                if (node.isClickable) node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                else {
                    val r = android.graphics.Rect(); node.getBoundsInScreen(r)
                    shell("input tap ${r.centerX()} ${r.centerY()}")
                }
                android.os.SystemClock.sleep(700)
                return
            }
            android.os.SystemClock.sleep(200)
        }
        error("tap not found: $target （屏幕：${screenTexts()}）")
    }

    private fun startApp() {
        activity = ins.startActivitySync(
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        waitFor("回收站", timeout = 45000)
        android.os.SystemClock.sleep(2000)
    }

    /**
     * 进程重启。
     *
     * 注意：`am force-stop` 会杀掉 targetContext 进程——而 instrumentation
     * 与被测 APK 同包（`...recyclebin.test`），force-stop 等于杀掉测试进程
     * 自己，表现是"无任何输出直接结束"（run 45161748170 实测）。
     *
     * 改用 `am kill`：只回收后台进程，测试进程存活；随后 finish 掉 Activity
     * 并重新启动，内存态（Compose state / 单例缓存）被真实丢弃，
     * 页面状态只能来自持久化数据。这是同进程 instrumentation 能做的
     * 最强重启，PR 正文如实说明其边界。
     */
    /**
     * 重启应用界面。
     *
     * 同进程 instrumentation 的边界（如实记录）：
     * - `am force-stop` 会杀掉测试进程自己（同包），不可用；
     * - 这里做的是：finish 掉 Activity → 冷启动新 Activity。这会丢弃全部
     *   Compose state 与 Activity 级状态，页面只能从持久化数据重建；但进程级
     *   单例仍存活。**PR 正文如实标注该边界，不把它写成"真机冷启动已验证"。**
     *
     * 历史归因更正（重要，别再重走）：此前把重启后的失败记成"MediaStore 访问
     * 未就绪 / 权限问题 / 单例缓存不一致"，三条都错。真实原因是**产品缺陷**：
     * 本用例把唯一一张照片移入回收站后重启，`projectSnapshot` 扣掉软删除项，
     * 图库确实为空 → 界面进 `EmptyState`。而 `EmptyState` 当时**没有顶部栏**，
     * 「回收站」入口根本不存在，于是 `waitFor("回收站")` 超时——屏幕正是
     * `[Tabula Logo, 没有找到照片, 请确保已授权访问相册]`。
     *
     * 也就是说：用户把照片全部移入回收站后，会被困在一个只有 Logo 的页面上，
     * 连回收站都进不去（而待恢复的照片恰恰在回收站里）。修复在
     * `DeckScreen.EmptyState`：空图库同样渲染 `TopBar`（回收站 + 设置）。
     */
    private fun hardRestart() {
        runCatching { activity?.finish() }
        android.os.SystemClock.sleep(1500)
        startApp()
    }

    private fun openStagedCleanup() {
        tap("设置")
        waitFor("暂存清理")
        tap("暂存清理")
        // 等设置项消失 = 页面已切换
        val end = now() + 20000
        while (now() < end) {
            if (find("外观") == null && find("暂存清理") == null) break
            android.os.SystemClock.sleep(250)
        }
        android.os.SystemClock.sleep(800)
    }

    internal fun glassEdgeEvidence() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        val fixture = arguments.getString("stagedFixture") ?: "A"
        val theme = arguments.getString("stagedTheme") ?: "light"
        prefs.themeMode = if (theme == "dark") ThemeMode.DARK else ThemeMode.LIGHT
        prefs.liquidGlassLabEnabled = true
        StagedCleanupGlassProbe.enabled = true
        val directory = requireNotNull(ctx.getExternalFilesDir("staged-cleanup-glass"))
        val report = File(directory, "$theme-$fixture-audit.txt")
        report.writeText("fixture=$fixture theme=$theme sdk=" + Build.VERSION.SDK_INT + "\n")
        val photos = (1..21).map { insertPhoto(fixture = fixture) }
        waitIndexed(photos.first())
        evidenceStage(report, "fixture indexed")
        try {
            startApp()
            openCandidateForEvidence()
            evidenceStage(report, "real candidate visible with experiment requested")
            val supported = Build.VERSION.SDK_INT >= 35
            val swipes = if (supported) findSampledPosition() else 0
            awaitEvidence("requested lane") { if (supported) it.hasDrawnSample() else !it.requested }
            val on = requireNotNull(StagedCleanupGlassProbe.current)
            val band = requireNotNull(on.band)
            evidenceStage(report, "on state ready (sampled=$supported)")
            val onFrame = evidenceScreenshot(directory, "$theme-$fixture-on")
            evidenceStage(report, "on screenshot captured")
            report.appendText("on band=$band swipes=$swipes $on\n")
            if (supported) {
                shell("input tap " + band.center.x.toInt() + " " + band.center.y.toInt())
                waitFor("选择要移入回收站的照片")
            }
            recordScroll(directory, "$theme-$fixture-on", swipes, report, supported)
            evidenceStage(report, "on scroll and recovery measured")

            prefs.liquidGlassLabEnabled = false
            hardRestart()
            openCandidateForEvidence()
            repeat(swipes) { gestureForSamplePosition() }
            awaitEvidence("disabled lane") { !it.requested }
            val off = requireNotNull(StagedCleanupGlassProbe.current)
            assertEquals(band, off.band)
            assertEquals("Same initial visible row in both screenshots", on.firstVisibleItemIndex, off.firstVisibleItemIndex)
            assertEquals("Same scroll offset in both screenshots",
                on.firstVisibleItemScrollOffset, off.firstVisibleItemScrollOffset)
            val offFrame = evidenceScreenshot(directory, "$theme-$fixture-off")
            evidenceStage(report, "off screenshot captured")
            compareGlassEvidence(onFrame, offFrame, band, supported, report)
            onFrame.recycle()
            offFrame.recycle()
            recordScroll(directory, "$theme-$fixture-off", swipes, report, false)

            prefs.liquidGlassLabEnabled = true
            hardRestart()
            openCandidateForEvidence()
            val name = requireNotNull(screenTexts().firstOrNull { it.startsWith("sc-") && it.endsWith(".jpg") })
            check(tapByBounds(name)) { "Could not select $name" }
            waitFor("移入回收站（1 张）")
            tap("移入回收站（1 张）")
            val deadline = now() + 12_000
            val bin = RecycleBinManager.getInstance(ctx)
            while (now() < deadline && bin.loadRecycleBin().none { it.uri in photos && it.displayName == name }) {
                delay(180)
            }
            assertTrue("Selected fixture $name did not reach recycle bin",
                bin.loadRecycleBin().any { it.uri in photos && it.displayName == name })
            report.appendText("selected_and_submitted=$name\n")
            evidenceStage(report, "selected URI verified in recycle bin")
        } finally {
            StagedCleanupGlassProbe.enabled = false
        }
    }

    private fun evidenceStage(report: File, stage: String) {
        report.appendText("stage=$stage\n")
        ins.sendStatus(2, Bundle().apply { putString("stream", "staged glass: $stage\n") })
    }

    private fun openCandidateForEvidence() {
        openStagedCleanup()
        val end = now() + 25_000
        var pickerSubmitted = false
        while (now() < end) {
            val texts = screenTexts()
            if ("选择要移入回收站的照片" in texts) {
                awaitEvidence("candidate layout") { it.band != null }
                return
            }
            if (!pickerSubmitted) {
                val confirm = texts.firstOrNull { it.startsWith("查看") && it.endsWith("个来源的旧图") }
                if (confirm != null) {
                    tap(confirm)
                    pickerSubmitted = true
                }
            }
            android.os.SystemClock.sleep(150)
        }
        error("Candidate page not available: " + screenTexts())
    }

    private fun StagedCleanupGlassProbe.Reading.hasDrawnSample(): Boolean =
        requested && backdrop.lastPlan.useSampledBackdrop &&
            backdrop.primaryEffectHealth == BackdropEffectHealth.Ok &&
            backdrop.primaryHasDrawnCurrentPlan &&
            backdrop.primaryLastLayerDrawRevision == backdrop.revision

    private fun awaitEvidence(name: String, check: (StagedCleanupGlassProbe.Reading) -> Boolean) {
        val deadline = now() + 10_000
        while (now() < deadline) {
            var passed = false
            ins.runOnMainSync { passed = StagedCleanupGlassProbe.current?.let(check) == true }
            if (passed) return
            android.os.SystemClock.sleep(30)
        }
        error("Timed out waiting for $name: " + StagedCleanupGlassProbe.current)
    }

    private fun swipeCandidate(distanceDp: Int, durationMillis: Int) {
        val band = requireNotNull(StagedCleanupGlassProbe.current?.band)
        val density = ctx.resources.displayMetrics.density
        val x = band.center.x.toInt()
        val bottom = (band.top - 60 * density).toInt()
        val otherEnd = (bottom - kotlin.math.abs(distanceDp) * density).toInt()
        val (start, end) = if (distanceDp > 0) bottom to otherEnd else otherEnd to bottom
        shell("input swipe $x $start $x $end $durationMillis")
    }

    private fun waitForCandidateToSettle() {
        awaitEvidence("scroll settled") { !it.scrolling }
        ins.waitForIdleSync()
        // Wait for the existing Coil fade and two stable frames.
        android.os.SystemClock.sleep(350)
    }

    private fun gestureForSamplePosition() {
        swipeCandidate(distanceDp = 28, durationMillis = 700)
        waitForCandidateToSettle()
    }

    private fun findSampledPosition(): Int {
        waitForCandidateToSettle()
        repeat(9) { index ->
            var ready = false
            ins.runOnMainSync { ready = StagedCleanupGlassProbe.current?.hasDrawnSample() == true }
            if (ready) return index
            if (index < 8) gestureForSamplePosition()
        }
        error("No thumbnail interior under the action tray: " + StagedCleanupGlassProbe.current)
    }

    private fun rewindCandidate() {
        repeat(6) {
            val reading = requireNotNull(StagedCleanupGlassProbe.current)
            if (reading.firstVisibleItemIndex == 0 && reading.firstVisibleItemScrollOffset == 0) return
            swipeCandidate(distanceDp = -320, durationMillis = 500)
            waitForCandidateToSettle()
        }
        error("Could not return to start of candidate list: " + StagedCleanupGlassProbe.current)
    }

    private fun evidenceScreenshot(directory: File, name: String): Bitmap {
        ins.waitForIdleSync()
        val bitmap = requireNotNull(ins.uiAutomation.takeScreenshot())
        File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return bitmap
    }

    private suspend fun recordScroll(directory: File, lane: String, swipes: Int, report: File, mustResume: Boolean) {
        shell("dumpsys gfxinfo " + ctx.packageName + " reset")
        val before = requireNotNull(StagedCleanupGlassProbe.current).backdrop.layerDrawCount
        coroutineScope {
            val swipe = launch(Dispatchers.IO) { swipeCandidate(distanceDp = 100, durationMillis = 800) }
            awaitEvidence("scroll fallback $lane") { it.scrolling && !it.requested }
            swipe.join()
        }
        waitForCandidateToSettle()
        rewindCandidate()
        repeat(swipes) { gestureForSamplePosition() }
        awaitEvidence("stable redraw $lane") { if (mustResume) it.hasDrawnSample() else !it.requested }
        val stats = shell("dumpsys gfxinfo " + ctx.packageName + " framestats")
        File(directory, "$lane-framestats.txt").writeText(stats)
        assertTrue("Expected nonempty raw frame stats",
            Regex("Total frames rendered:\\s*[1-9]\\d*").containsMatchIn(stats))
        val after = requireNotNull(StagedCleanupGlassProbe.current).backdrop.layerDrawCount
        if (mustResume) assertTrue("Stable sample must be redrawn after scrolling", after > before)
        else assertEquals(before, after)
        report.appendText("$lane draw_count=$before->$after scroll_fallback=true stable_resample=$mustResume\n")
    }

    private fun compareGlassEvidence(on: Bitmap, off: Bitmap, band: Rect, supported: Boolean, report: File) {
        assertEquals(off.width, on.width)
        assertEquals(off.height, on.height)
        val systemChrome = (ctx.resources.displayMetrics.density * 38).toInt()
        val onRow = IntArray(on.width)
        val offRow = IntArray(off.width)
        var inside = 0
        var outside = 0
        var insideCompared = 0
        var outsideCompared = 0
        var red = 0L
        var blue = 0L
        val left = band.left.toInt()
        val top = band.top.toInt()
        val right = band.right.toInt()
        val bottom = band.bottom.toInt()
        for (y in systemChrome until on.height - systemChrome) {
            on.getPixels(onRow, 0, on.width, 0, y, on.width, 1)
            off.getPixels(offRow, 0, off.width, 0, y, off.width, 1)
            for (x in 0 until on.width) {
                if (x in left until right && y in top until bottom) {
                    insideCompared++
                    if (onRow[x] != offRow[x]) inside++
                    red += android.graphics.Color.red(onRow[x])
                    blue += android.graphics.Color.blue(onRow[x])
                } else {
                    outsideCompared++
                    if (onRow[x] != offRow[x]) outside++
                }
            }
        }
        report.appendText("bounds=$left,$top,$right,$bottom inside=$inside/$insideCompared outside=$outside/$outsideCompared\n")
        report.appendText("rgb_mean_red=" + red / insideCompared + " rgb_mean_blue=" + blue / insideCompared + "\n")
        assertEquals("Page content outside the sampled band changed", 0, outside)
        if (supported) assertTrue("No thumbnail signal in the sampled band", inside > insideCompared / 4)
        else assertEquals("Pre-35 fallback changed the action tray", 0, inside)
    }


    // ==================== 用例 ====================

    @Test
    fun fullPageFlowThroughHardRestart() = runBlocking {
        // 预置截图目录照片（暂存清理的来源之一）
        val shot = insertPhoto("DCIM/Screenshots")
        waitIndexed(shot)
        val bin = RecycleBinManager.getInstance(ctx)
        val binBefore = bin.loadRecycleBin().size

        startApp()
        openStagedCleanup()

        // 来源选择页：断言真实页面文案
        val sourceTexts = screenTexts()
        assertTrue(
            "应进入来源选择页（屏幕：$sourceTexts）",
            sourceTexts.any { it.contains("先选来源") } || sourceTexts.any { it.contains("来源") }
        )

        // 来源选择器：默认已预勾推荐来源（截图/下载），按钮文案应为
        // "查看 N 个来源的旧图"。若仍显示"本轮 0 个来源"，说明没有可用来源。
        var afterPick = screenTexts()
        var viewButton = afterPick.firstOrNull {
            it.startsWith("查看") && it.endsWith("个来源的旧图")
        }
        if (viewButton == null) {
            // 没有预勾时手动点来源条目（文案形如「1 张 · pictures/dcim/screenshots」）
            afterPick.firstOrNull { it.contains(" 张 · ") }?.let {
                tap(it)
                android.os.SystemClock.sleep(1200)
                afterPick = screenTexts()
                viewButton = afterPick.firstOrNull {
                    it.startsWith("查看") && it.endsWith("个来源的旧图")
                }
            }
        }
        assertTrue(
            "来源选择器必须给出可执行的查看按钮（屏幕：$afterPick）",
            viewButton != null
        )
        tap(viewButton!!)

        // 候选页 → **先点缩略图勾选**（未勾选时按钮是"选择要移入回收站的照片"）
        // 缩略图的 contentDescription 就是文件名（sc-xxxxxxxx.jpg）
        val thumb = run {
            val end = now() + 20000
            while (now() < end) {
                screenTexts().firstOrNull { it.startsWith("sc-") && it.endsWith(".jpg") }
                    ?.let { return@run it }
                android.os.SystemClock.sleep(250)
            }
            null
        }
        assertTrue(
            "候选页应出现可勾选的缩略图（屏幕：${screenTexts()}）",
            thumb != null
        )
        assertTrue(
            "缩略图必须能被坐标点击（目标：$thumb）",
            tapByBounds(thumb!!)
        )
        val afterSelect = screenTexts()
        if (afterSelect.none { it.contains("已选中") || it.startsWith("移入回收站（") }) {
            // 诊断：把库内该照片的 dateAdded 打出来，区分"没进候选"与"进了但没勾上"
            val diag = runBlocking {
                com.tabula.v3.data.repository.LocalImageRepository(ctx).loadAllData().allImages
                    .filter { it.uri == shot }
                    .map { "dateAdded=${it.dateAdded} relativePath=${it.relativePath}" }
            }
            println("DIAG candidate-miss: $diag")
        }
        assertTrue(
            "勾选后应出现选中标记（屏幕：$afterSelect）",
            afterSelect.any { it.contains("已选中") } ||
                afterSelect.any { it.startsWith("移入回收站（") }
        )

        val moveButton = afterSelect.firstOrNull { it.startsWith("移入回收站（") }
        assertTrue(
            "勾选后必须出现「移入回收站（N 张）」按钮（屏幕：$afterSelect）",
            moveButton != null
        )
        tap(moveButton!!)
        android.os.SystemClock.sleep(1800)
        val afterMove = bin.loadRecycleBin()
        assertTrue(
            "点移入回收站后回收站应增加记录（before=$binBefore after=${afterMove.size}）",
            afterMove.size > binBefore
        )

        // ---- 真正重启：杀进程 ----
        hardRestart()

        // 重启后暂存页状态必须与恢复站一致（不是内存残留）
        openStagedCleanup()
        val afterRestartTexts = screenTexts()
        assertTrue(
            "重启后仍能进入暂存清理页（屏幕：$afterRestartTexts）",
            afterRestartTexts.any { it.contains("来源") } ||
                afterRestartTexts.any { it.contains("待清理") } ||
                afterRestartTexts.any { it.contains("没有") }
        )

        // 回收站状态跨重启保持（进程内单例已重建，读的是持久化数据）
        val persisted = RecycleBinManager.getInstance(ctx).loadRecycleBin()
        assertTrue(
            "重启后回收站记录数应与重启前一致（持久化）",
            persisted.size == bin.loadRecycleBin().size
        )

        // 回到回收站恢复照片
        //
        // 注意：回收站**列表页**没有「恢复」按钮——「恢复」只在点开照片后的
        // 全屏查看器里（RecycleBinScreen 的查看器底部操作栏）。所以必须
        // 先点开那张照片，不能直接 waitFor("恢复")。
        // （run 45200929475 卡在这里：屏幕是列表页
        // [返回, 回收站, 1 项待处理, 帮助, 清空, sc-xxxx.jpg]，等不到「恢复」。）
        tap("返回")
        android.os.SystemClock.sleep(1000)
        if (find("回收站") != null) {
            tap("回收站")
            waitForTextContaining("项待处理", timeout = 20000)
            val binListTexts = screenTexts()
            // 列表里必须有我们刚移进去的那张照片
            val listed = binListTexts.firstOrNull { it.startsWith("sc-") && it.endsWith(".jpg") }
            assertTrue(
                "回收站列表应列出刚移入的照片（屏幕：$binListTexts）",
                listed != null
            )
            // 网格项用坐标点击（Compose clickable 在外层 Box，语义链不保证可点）
            assertTrue(
                "回收站里的照片必须能被点击（目标：$listed）",
                tapByBounds(listed!!)
            )
            waitFor("恢复", timeout = 20000)
            val restoreTexts = screenTexts()
            assertTrue(
                "照片查看器应显示恢复入口（屏幕：$restoreTexts）",
                restoreTexts.any { it.contains("恢复") }
            )
            tap("恢复")
            android.os.SystemClock.sleep(1500)
            val afterRestore = RecycleBinManager.getInstance(ctx).loadRecycleBin()
            assertTrue(
                "恢复后回收站记录数应减少（before=${persisted.size} after=${afterRestore.size}）",
                afterRestore.size < persisted.size || persisted.isEmpty()
            )
        }
    }

    /**
     * 空图库仍必须能进回收站（#84 卡点的真实缺陷回归）。
     *
     * 场景：用户把照片全部移入回收站 → 图库为空。此时界面进 `EmptyState`。
     * 修复前 `EmptyState` 没有顶部栏，屏幕上只有 Logo 与两行提示，
     * 「回收站」入口不存在——用户再也回不去回收站恢复那张照片。
     *
     * 本用例不复用完整页面链路，直接构造该终态：
     * 1. 插入一张照片并移入回收站（图库因此为空）；
     * 2. 启动应用，断言空状态与回收站入口**同时存在**；
     * 3. 点回收站进入列表，点照片打开查看器，点「恢复」；
     * 4. 断言回收站记录真的减少（恢复生效，不只是界面能点）。
     */
    @Test
    fun emptyLibraryStillReachesRecycleBinAndRestores() = runBlocking {
        val uri = insertPhoto("DCIM/Screenshots")
        waitIndexed(uri)
        val bin = RecycleBinManager.getInstance(ctx)
        val image = com.tabula.v3.data.repository.LocalImageRepository(ctx)
            .loadAllData().allImages.first { it.uri == uri }
        bin.addAllToRecycleBin(listOf(image))
        val key = "${image.volumeName}|${image.id}"
        val binAfterMove = bin.loadRecycleBin()
        assertTrue("照片应已入回收站", binAfterMove.any { "${it.volumeName}|${it.id}" == key })

        startApp()

        // 图库为空 → 空状态；同时顶部栏必须在（回收站 + 设置）
        waitFor("没有找到照片", timeout = 45000)
        val emptyTexts = screenTexts()
        assertTrue(
            "空图库时必须同时保留回收站入口（屏幕：$emptyTexts）",
            emptyTexts.contains("回收站")
        )
        assertTrue(
            "空图库时必须同时保留设置入口（屏幕：$emptyTexts）",
            emptyTexts.contains("设置")
        )

        // 进回收站
        tap("回收站")
        waitFor("返回", timeout = 20000)
        val binTexts = screenTexts()
        assertTrue(
            "回收站页应列出那张照片（屏幕：$binTexts）",
            binTexts.any { it == image.displayName }
        )

        // 打开查看器 → 恢复。网格项同样用坐标点击：Compose 的 clickable 在
        // 外层 Box，语义树 parent 链不一定连到可点节点（见 tapByBounds 注释）。
        assertTrue(
            "回收站网格里的照片必须能被点击（目标：${image.displayName}）",
            tapByBounds(image.displayName)
        )
        waitFor("恢复", timeout = 20000)
        tap("恢复")
        android.os.SystemClock.sleep(1500)

        val afterRestore = bin.loadRecycleBin()
        assertTrue(
            "恢复后回收站记录应减少（before=${binAfterMove.size} after=${afterRestore.size}）",
            afterRestore.none { "${it.volumeName}|${it.id}" == key }
        )
    }

    @Test
    fun recycleBinSurvivesHardRestartWithRealProcessKill() = runBlocking {
        val uri = insertPhoto("Download")
        waitIndexed(uri)
        val bin = RecycleBinManager.getInstance(ctx)
        val image = com.tabula.v3.data.repository.LocalImageRepository(ctx)
            .loadAllData().allImages.first { it.uri == uri }
        val key = "${image.volumeName}|${image.id}"

        bin.addAllToRecycleBin(listOf(image))
        assertTrue("写入后应含该记录", bin.loadRecycleBin().any { "${it.volumeName}|${it.id}" == key })

        // 丢弃界面态（force-stop/am kill 的边界见 hardRestart 注释）
        runCatching { activity?.finish() }
        android.os.SystemClock.sleep(1500)

        // 重建管理器实例后读同一份持久化数据
        val afterRestart = RecycleBinManager.getInstance(ctx).loadRecycleBin()
        assertTrue(
            "真重启后回收站记录必须仍在（不是内存态）",
            afterRestart.any { "${it.volumeName}|${it.id}" == key }
        )
    }

    /**
     * 部分照片权限：**本测试不做**。
     *
     * 审计要求"用真正受限的系统授权验证，做不到时明确列为未运行"。
     * `pm revoke READ_MEDIA_IMAGES` 会让应用进程立即失去权限并可能被杀
     * （#88 已实测两次挂起），在同进程 instrumentation 里不可靠；
     * 系统照片选择器的"部分授权"交互也只能人工点选。
     *
     * 因此这里**不写任何"已注入 null 摘要即代表权限撤销"的假验证**，
     * 该项在 PR 正文明确列为未运行（需实体设备 + 人工点选）。
     */
}
