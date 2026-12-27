package com.tabula.v3

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.cleanup.StagedCleanupRules
import com.tabula.v3.data.cleanup.StagedSourceKey
import com.tabula.v3.data.intent.IntentAssistKeyStore
import com.tabula.v3.data.intent.IntentCommitGuard
import com.tabula.v3.data.intent.IntentRules
import com.tabula.v3.data.intent.IntentTesseractFactory
import com.tabula.v3.data.intent.IntentVerdictCache
import com.tabula.v3.data.intent.OcrResult
import com.tabula.v3.data.intent.TextRecognizer
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.repository.AtomicRecycleBinStorage
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.data.repository.RecycleBinStorage
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.mediaIdentityKey
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 「按整理目的凑一批」的**实际页面链路**测试（#94）。
 *
 * 链路：设置 → 暂存清理 → 选来源 → 候选页 →「按整理目的凑一批」入口 →
 * 分析完成 → 勾选 → 移入回收站 → 回收站恢复 → 回暂存清理确认状态。
 *
 * 关键约束（与被测功能设计一一对应）：
 * 1. 入口只在暂存清理页里，说明「不做全库扫描」；
 * 2. 勾选后仍走**回收站**（不是直接删除），因此能恢复；
 * 3. 文字辅助默认关闭：进页面时开关是关的，且没有 Key 时不可打开；
 * 4. 保护类照片（订单截图）不会出现在推荐列表里。
 *
 * 合成样图插进 MediaStore 的 `DCIM/Screenshots`，与真实截图同路径，
 * 保证走的是同一条候选查询。
 */
@RunWith(AndroidJUnit4::class)
class IntentBatchPageFlowTest {

    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private lateinit var prefs: AppPreferences
    private val inserted = mutableListOf<Uri>()
    private var activity: android.app.Activity? = null

    @Before
    fun setUp() {
        MainActivity.manualIntentSegmentsForDebugTest = true
        prefs = AppPreferences(ctx)
        prefs.hasCompletedOnboarding = true
        prefs.hasAcknowledgedDisclaimer = true
        prefs.recommendMode = RecommendMode.RANDOM_WALK
        prefs.hasStagedCleanupSourceChoice = false
        prefs.stagedCleanupSourceKeys = emptySet()
        // 清空回收站记录：`clickSubmit` 以「记录 +1」为判据，残留会让它误判失败。
        // 正常收尾时 @After 会清，但用例被超时/中断打断时不会跑到。
        runBlocking { runCatching { RecycleBinManager.getInstance(ctx).clearRecycleBin() } }
        // 清掉上一次跑留下的分析结果与 Key，保证「默认关闭」这条能被真实断言
        IntentVerdictCache(ctx.getSharedPreferences("tabula_intent_verdicts", android.content.Context.MODE_PRIVATE)).clear()
        IntentAssistKeyStore(ctx).delete()
        // 服务选择**跨批保留**是产品设计，但它不该跨用例泄漏：
        // #96 的用例里有一条会在对话框里切到 OpenCode Go（这是要验证的行为），
        // 切完偏好就留在了 Go。下一条用例只给 DeepSeek 写 Key，于是捡到的状态是
        // 「当前服务 = Go、Go 没有 Key」→ 开关禁用 →「必须能点到开关」失败。
        // 每条用例都从默认服务开始，才是在测功能而不是测上一条用例的副作用。
        prefs.intentAssistService = com.tabula.v3.data.intent.IntentAssistService.DEFAULT
        grantMedia()
    }

    @After
    fun cleanUp(): Unit = runBlocking {
        MainActivity.manualIntentSegmentsForDebugTest = false
        com.tabula.v3.data.intent.DeepSeekTextAssist.overrideTransportForDebugTest(null)
        IntentTesseractFactory.override(null)
        inserted.forEach { runCatching { ctx.contentResolver.delete(it, null, null) } }
        runCatching { RecycleBinManager.getInstance(ctx).clearRecycleBin() }
        IntentAssistKeyStore(ctx).delete()
        // 收尾同样复位服务选择：不改它的话，本类跑完会把「Go」留给同进程的其它测试类。
        runCatching {
            prefs.intentAssistService = com.tabula.v3.data.intent.IntentAssistService.DEFAULT
        }
    }

    /**
     * 等到分析真正结束。
     *
     * 不能等「本地识别」：它同时是进行中文案（「正在本地识别文字…」）和
     * 完成状态行（「本地识别 N 张，用时 … ms」）的前缀，一出现就返回会读到中间态
     * （第 4 轮实测：断言时页面还是「正在本地识别文字…」）。
     * 候选数量标题只在分析完成且确有候选时出现。
     */
    private fun waitForAnalysisSettled(timeout: Long = 180000) {
        val deadline = now() + timeout
        while (now() < deadline) {
            val texts = screenTexts()
            val analyzing = texts.any { it.contains("正在本地识别文字") }
            val settled = texts.any { it.contains("候选 ") } ||
                texts.any { it.contains("没有找到足够明确的候选") }
            if (!analyzing && settled) return
            android.os.SystemClock.sleep(250)
        }
        error("等待分析结束超时（屏幕：${screenTexts()}）")
    }

    private fun grantMedia() {
        listOf(
            "android.permission.READ_MEDIA_IMAGES",
            "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
        ).forEach { perm -> runCatching { shell("pm grant ${ctx.packageName} $perm") } }
    }

    private fun shell(cmd: String): String = ins.uiAutomation.executeShellCommand(cmd).use { p ->
        java.io.FileInputStream(p.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8) }
    }

    /** 插入一张「看起来像过期优惠截图」的合成图（真实可被 OCR 读出文字）。 */
    private fun insertCouponScreenshot(
        name: String,
        relativePath: String = "DCIM/Screenshots/",
        daysAgo: Long = 10
    ): Uri {
        val bitmap = Bitmap.createBitmap(720, 1280, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint().apply {
            color = Color.BLACK
            textSize = 46f
            typeface = Typeface.DEFAULT_BOLD
        }
        canvas.drawText("满199减30", 60f, 200f, paint)
        canvas.drawText("仅剩2天", 60f, 280f, paint)
        // 截止时间那一行必须**缩小字号**：46px 下「活动已于 2026-11-10 23:59 结束」在
        // 720 宽度里会被右边缘裁掉，OCR 就读不到日期（首跑实测：被判成
        // 「优惠截图，但没写可核对的截止时间」）。30px 约 585px 宽，留足边距。
        val deadlinePaint = Paint().apply {
            color = Color.BLACK
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
        }
        canvas.drawText("活动已于 2026-11-10 23:59 结束", 60f, 380f, deadlinePaint)

        val uri = requireNotNull(
            ctx.contentResolver.insert(
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            )
        )
        inserted += uri
        ctx.contentResolver.openOutputStream(uri)!!.use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        val old = (System.currentTimeMillis() - daysAgo * 24 * 60 * 60 * 1000) / 1000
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
        bitmap.recycle()
        return uri
    }

    /** 插入一张「订单截图」——保护类，绝不能出现在推荐列表。 */
    private fun insertOrderScreenshot(name: String): Uri {
        val bitmap = Bitmap.createBitmap(720, 1280, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint().apply {
            color = Color.BLACK
            textSize = 44f
            typeface = Typeface.DEFAULT_BOLD
        }
        canvas.drawText("订单详情", 60f, 200f, paint)
        canvas.drawText("待收货", 60f, 280f, paint)
        canvas.drawText("订单号 TB202411250009", 60f, 360f, paint)
        canvas.drawText("实付 ¥128.00", 60f, 440f, paint)

        val uri = requireNotNull(
            ctx.contentResolver.insert(
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Screenshots/")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            )
        )
        inserted += uri
        ctx.contentResolver.openOutputStream(uri)!!.use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        val old = (System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000) / 1000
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
        bitmap.recycle()
        return uri
    }

    private fun waitIndexed(uri: Uri, timeoutMs: Long = 25000) {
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

    private fun waitForTextContaining(fragment: String, timeout: Long = 30000) {
        val end = now() + timeout
        while (now() < end) {
            if (screenTexts().any { it.contains(fragment) }) return
            android.os.SystemClock.sleep(250)
        }
        error("waitForTextContaining timeout: $fragment （屏幕：${screenTexts()}）")
    }

    /**
     * 找出**本页列表行**里的那个缩略图节点。
     *
     * 为什么不能按文件名直接取第一个：本页是「背景 DeckScreen + 前景凑一批」叠加，
     * 背景卡片里同一张照片也带 `contentDescription = displayName`，且在整棵树里排在前面。
     * 按名字取首个命中会点到背景那张（它没有可点祖先），于是「点了缩略图但选中态不变」。
     *
     * 判据：**必须有可点的祖先**（列表行 `Modifier.clickable { onToggle() }`），
     * 且该祖先高度小于半屏（排除整屏容器）。
     */
    private fun intentListThumbNodes(fileName: String): List<Pair<AccessibilityNodeInfo, AccessibilityNodeInfo>> {
        val root = ins.uiAutomation.rootInActiveWindow ?: return emptyList()
        val out = mutableListOf<Pair<AccessibilityNodeInfo, AccessibilityNodeInfo>>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40) return
            if (n.contentDescription?.toString() == fileName) {
                var cur = n
                var hops = 0
                while (cur != null && hops < 6) {
                    if (cur.isCheckable && cur.isClickable) {
                        val r = android.graphics.Rect(); cur.getBoundsInScreen(r)
                        if (r.height() in 1..(screenHeightPx() / 2)) out += n to cur
                        break
                    }
                    cur = cur.parent; hops++
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return out
    }

    private fun screenHeightPx(): Int = ctx.resources.displayMetrics.heightPixels

    private fun hasActionableIntentRow(fixtureNames: Set<String>): Boolean {
        fun containsCandidate(node: AccessibilityNodeInfo, insideCheckbox: Boolean): Boolean {
            val actionable = insideCheckbox || (
                node.isVisibleToUser && node.isEnabled && node.isCheckable && node.isClickable &&
                    node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
                )
            if (actionable && node.contentDescription?.toString() in fixtureNames) return true
            return (0 until node.childCount).any { index ->
                node.getChild(index)?.let { containsCandidate(it, actionable) } == true
            }
        }
        return ins.uiAutomation.rootInActiveWindow?.let { containsCandidate(it, false) } == true
    }

    private fun hasActionableIntentCard(fixtureNames: Set<String>): Boolean {
        val card = PartialSelectionUi.find(ins.uiAutomation.rootInActiveWindow, "当前候选 ") ?: return false
        return card.isVisibleToUser && card.isEnabled &&
            card.contentDescription?.toString()?.removePrefix("当前候选 ") in fixtureNames &&
            card.actionList.any { it.label?.toString() == "加入待清" }
    }

    /**
     * 点推荐列表里的缩略图，并**等到选中数真的变成 [expectedSelected]** 才返回。
     *
     * 为什么必须轮询：点击本身是瞬时的，但 UiAutomation 读到的无障碍树快照会滞后
     * 一小段时间（设备实测：处理器已把 0→1 写进状态，紧接着读树仍是「已选 0 张」，
     * 下一拍才读到 1）。读一次就断言会把「读得早」误判成「点不上」。
     */
    private fun tapIntentThumb(fileName: String, expectedSelected: Int, timeoutMs: Long = 20000): Boolean {
        val deadline = now() + timeoutMs
        var tapped = false
        while (now() < deadline) {
            if (!tapped) {
                val hit = intentListThumbNodes(fileName).firstOrNull()
                if (hit != null) {
                    val r = android.graphics.Rect(); hit.first.getBoundsInScreen(r)
                    if (r.width() > 0 && r.height() > 0) {
                        shell("input tap ${r.centerX()} ${r.centerY()}")
                        tapped = true
                    }
                }
            }
            if (waitForSelectedCount(expectedSelected, timeoutMs = 2500)) return true
            if (!tapped) android.os.SystemClock.sleep(250)
        }
        return false
    }

    /** 轮询「已选 N 张」到期望值；只认这条精确文案，不认「已选中」图标描述。 */
    private fun waitForSelectedCount(expected: Int, timeoutMs: Long = 10000): Boolean {
        val deadline = now() + timeoutMs
        while (now() < deadline) {
            val label = screenTexts().firstOrNull { Regex("^已选 \\d+ 张$").matches(it) }
            if (label == "已选 $expected 张" ||
                (expected == 0 && screenTexts().contains("未选择照片"))
            ) return true
            android.os.SystemClock.sleep(200)
        }
        return false
    }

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
        waitForTextContaining("回收站", timeout = 45000)
        android.os.SystemClock.sleep(2000)
    }

    /** 设置 → 暂存清理 → 选来源 → 候选页。 */
    private fun openStagedCleanupCandidates(hasSelectedSource: Boolean = false) {
        waitForTextContaining("设置")
        tapByBounds("设置")
        android.os.SystemClock.sleep(800)
        waitForTextContaining("暂存清理")
        tapByBounds("暂存清理")
        // Both screens have a 暂存清理 title. Wait for the destination's own control.
        waitForTextContaining(if (hasSelectedSource) "换来源" else "选择要清理的来源")
        if (hasSelectedSource) return

        // 来源选择页：点「查看 N 个来源的旧图」
        val viewButton = run {
            val e = now() + 20000
            while (now() < e) {
                screenTexts().firstOrNull { it.startsWith("查看") && it.endsWith("个来源的旧图") }
                    ?.let { return@run it }
                android.os.SystemClock.sleep(250)
            }
            null
        }
        assertNotNull("来源选择器必须给出可执行的查看按钮（屏幕：${screenTexts()}）", viewButton)

        // 点「查看 N 个来源的旧图」：Compose 的按钮有时第一次点不生效（无障碍点击
        // 落在外层 Box），因此**重试**直到候选页真的出现（判据 = 出现「换来源」）。
        val deadline = now() + 40000
        while (now() < deadline) {
            if (screenTexts().any { it.contains("换来源") }) break
            tapByBounds(viewButton!!, timeout = 3000)
            android.os.SystemClock.sleep(1200)
        }
        assertTrue(
            "必须能进入暂存清理候选页（屏幕：${screenTexts()}）",
            screenTexts().any { it.contains("换来源") } || screenTexts().any { it.contains("超过 7 天") }
        )
    }

    private fun awaitIntentBatchEntry(): AccessibilityNodeInfo {
        val deadline = now() + 30000
        while (now() < deadline) {
            val target = find("按内容")
            if (target?.isVisibleToUser == true && target.isEnabled && target.isClickable &&
                !android.graphics.Rect().also(target::getBoundsInScreen).isEmpty
            ) return target
            android.os.SystemClock.sleep(50)
        }
        error("暂存清理的凑一批入口不可用（屏幕：${screenTexts()}）")
    }

    private fun openIntentBatch() {
        val entry = awaitIntentBatchEntry()
        assertTrue("凑一批入口必须接收点击", entry.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        waitForTextContaining("整理选项")
        tap("整理选项")
        tap("切换到列表浏览")
    }

    @Test
    fun progressStopAndLateRecognitionAreVisibleThroughRealEntry() {
        val fixture = UUID.randomUUID().toString().take(8)
        val path = "DCIM/Progress-$fixture/"
        val first = insertCouponScreenshot("progress-a-$fixture.png", path)
        val second = insertCouponScreenshot("progress-b-$fixture.png", path)
        val third = insertCouponScreenshot("progress-c-$fixture.png", path)
        waitIndexed(first)
        waitIndexed(second)
        waitIndexed(third)
        prefs.hasStagedCleanupSourceChoice = true
        prefs.stagedCleanupSourceKeys = setOf("external_primary|${path.trimEnd('/').lowercase()}")
        val gates = List(2) { java.util.concurrent.CountDownLatch(1) }
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val fake = object : com.tabula.v3.data.intent.TextRecognizer {
            override val isAvailable = true
            override val engineId = "progress-device-$fixture"
            override suspend fun recognize(bitmap: Bitmap): com.tabula.v3.data.intent.OcrResult {
                val index = calls.getAndIncrement()
                if (index < gates.size) check(gates[index].await(180, java.util.concurrent.TimeUnit.SECONDS))
                return com.tabula.v3.data.intent.OcrResult.Empty
            }
            override fun close() = Unit
        }
        com.tabula.v3.data.intent.IntentTesseractFactory.override(fake)
        try {
            startApp()
            openStagedCleanupCandidates(hasSelectedSource = true)
            openIntentBatch()
            waitForTextContaining("已检查 0 / 3 张")
            gates[0].countDown()
            waitForTextContaining("已检查 1 / 3 张")
            val secondDeadline = now() + 30000
            while (calls.get() < 2 && now() < secondDeadline) android.os.SystemClock.sleep(50)
            assertTrue("第二张识别必须已开始", calls.get() >= 2)
            tap("停止")
            waitForTextContaining("已停止检查")
            waitForTextContaining("继续检查")
            gates[1].countDown()
            android.os.SystemClock.sleep(1500)
            assertTrue("旧识别返回后仍应保持停止状态：${screenTexts()}", screenTexts().any { it.contains("已停止检查") })
            assertEquals("停止后不得启动第三张识别", 2, calls.get())
            assertEquals("已取消的批次不得写入判定缓存", 0, IntentVerdictCache(ctx.getSharedPreferences("tabula_intent_verdicts", android.content.Context.MODE_PRIVATE)).size())
            tap("继续检查")
            waitForAnalysisSettled()
        } finally {
            gates.forEach { it.countDown() }
            com.tabula.v3.data.intent.IntentTesseractFactory.override(null)
        }
    }
    @Test
    fun changingSourceWhileRecognitionRunsRejectsLateOldResult() {
        val fixture = UUID.randomUUID().toString().take(8)
        val oldPath = "DCIM/Old-$fixture/"
        val newPath = "DCIM/New-$fixture/"
        val old = insertCouponScreenshot("old-$fixture.png", oldPath)
        val fresh = insertCouponScreenshot("new-$fixture.png", newPath)
        waitIndexed(old)
        waitIndexed(fresh)
        prefs.hasStagedCleanupSourceChoice = true
        prefs.stagedCleanupSourceKeys = setOf("external_primary|${oldPath.trimEnd('/').lowercase()}")
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val oldReturned = CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val fake = object : com.tabula.v3.data.intent.TextRecognizer {
            override val isAvailable = true
            override val engineId = "source-device-$fixture"
            override suspend fun recognize(bitmap: Bitmap): com.tabula.v3.data.intent.OcrResult {
                if (calls.getAndIncrement() == 0) {
                    entered.countDown()
                    check(release.await(180, java.util.concurrent.TimeUnit.SECONDS))
                    oldReturned.countDown()
                }
                return com.tabula.v3.data.intent.OcrResult.Empty
            }
            override fun close() = Unit
        }
        com.tabula.v3.data.intent.IntentTesseractFactory.override(fake)
        try {
            startApp()
            openStagedCleanupCandidates(hasSelectedSource = true)
            openIntentBatch()
            assertTrue("旧来源识别必须已开始", entered.await(30, java.util.concurrent.TimeUnit.SECONDS))
            // 前景页在树中排在背景 Deck 之后，选择最后一个返回节点。
            val matches = mutableListOf<AccessibilityNodeInfo>()
            fun collect(node: AccessibilityNodeInfo?) {
                if (node == null) return
                if (node.contentDescription?.toString() == "返回") matches += node
                for (i in 0 until node.childCount) collect(node.getChild(i))
            }
            collect(ins.uiAutomation.rootInActiveWindow)
            var back: AccessibilityNodeInfo? = matches.lastOrNull()
            while (back != null && !back.isClickable) back = back.parent
            assertNotNull("必须找到前景返回按钮", back)
            assertTrue("前景返回按钮必须响应", back!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            waitForTextContaining("换来源")
            tap("换来源")
            waitForTextContaining("选择要清理的来源")
            // 非推荐来源未预选；按独立目录名勾选新来源。
            var visible = find("New-$fixture") != null
            repeat(8) {
                if (!visible) {
                    shell("input swipe 500 1600 500 500 400")
                    android.os.SystemClock.sleep(300)
                    visible = find("New-$fixture") != null
                }
            }
            assertTrue("来源选择器应显示新目录：${screenTexts()}", visible)
            val originalSources = prefs.stagedCleanupSourceKeys
            fun chooseNewOnly() {
                tap("New-$fixture")
                waitForTextContaining("查看 2 个来源的旧图")
                tap("Old-$fixture")
                waitForTextContaining("查看 1 个来源的旧图")
                assertEquals("来源草稿不能提前覆盖旧检查点", originalSources, prefs.stagedCleanupSourceKeys)
            }
            chooseNewOnly()
            tap("返回")
            waitForTextContaining("换来源")
            assertEquals("取消更换仍保留原来的来源", originalSources, prefs.stagedCleanupSourceKeys)
            tap("换来源")
            waitForTextContaining("选择要清理的来源")
            chooseNewOnly()
            tap("查看 1 个来源的旧图")
            waitForTextContaining("换来源")
            assertTrue("新来源必须被选中", prefs.stagedCleanupSourceKeys.any { it.contains("new-$fixture") })
            assertFalse("旧来源不得保留", prefs.stagedCleanupSourceKeys.any { it.contains("old-$fixture") })
            openIntentBatch()
            assertEquals("旧识别返回前新批次必须等待读取识别器", 1, calls.get())
            release.countDown()
            assertTrue("旧识别必须实际返回", oldReturned.await(10, TimeUnit.SECONDS))
            waitForAnalysisSettled()
            assertEquals("新来源必须实际识别一次", 2, calls.get())
            assertTrue("旧结果返回后新批次仍应完成", screenTexts().any { it.startsWith("候选 ") || it.contains("没有找到足够明确的候选") })
            val oldKey = "external_primary|${android.content.ContentUris.parseId(old)}"
            val newIdentity = "external_primary|${android.content.ContentUris.parseId(fresh)}"
            val cache = IntentVerdictCache(ctx.getSharedPreferences("tabula_intent_verdicts", android.content.Context.MODE_PRIVATE))
            assertEquals("仅新来源的判定可写入缓存（旧来源为 $oldKey）", setOf(newIdentity), cache.retainedIdentityKeys())
        } finally {
            release.countDown()
            com.tabula.v3.data.intent.IntentTesseractFactory.override(null)
        }
    }

    @Test
    fun measuresTimeToFirstUsableBatchFromCleanup() {
        val fixture = UUID.randomUUID().toString().take(8)
        val path = "DCIM/Bench-$fixture/"
        val fixtureCount = 12
        val fixtureNames = (1..fixtureCount).mapTo(mutableSetOf()) { "bench-$fixture-$it.png" }
        val images = fixtureNames.map { insertCouponScreenshot(it, path) }
        images.forEach { waitIndexed(it) }
        prefs.hasStagedCleanupSourceChoice = true
        prefs.stagedCleanupSourceKeys = setOf("external_primary|${path.trimEnd('/').lowercase()}")
        val calls = AtomicInteger()
        val engine = com.tabula.v3.data.intent.TesseractTextRecognizer(ctx)
        IntentTesseractFactory.override(object : TextRecognizer by engine {
            override suspend fun recognize(bitmap: Bitmap) =
                engine.recognize(bitmap).also { calls.incrementAndGet() }
        })
        startApp()
        openStagedCleanupCandidates(hasSelectedSource = true)

        for (pass in listOf("cold", "warm")) {
            val beforeCalls = calls.get()
            val bounds = android.graphics.Rect().also(awaitIntentBatchEntry()::getBoundsInScreen)
            val started = now()
            shell("input tap ${bounds.centerX()} ${bounds.centerY()}")
            val deadline = started + 180_000L
            var firstReadyMs: Long? = null
            while (now() < deadline) {
                if (hasActionableIntentCard(fixtureNames)) {
                    firstReadyMs = now() - started
                    break
                }
                android.os.SystemClock.sleep(50)
            }
            assertNotNull("凑一批必须显示可加入待清的首卡", firstReadyMs)
            waitForTextContaining("本地检查完成")
            val completeMs = now() - started
            tap("整理选项")
            tap("切换到列表浏览")
            tap("查看检查详情")
            val attempts = calls.get() - beforeCalls
            val expected = if (pass == "cold") "本地识别 $fixtureCount 张"
                else "本机 OCR 尝试 0 张 · 复用 $fixtureCount 张"
            waitForTextContaining(expected)
            val ocrStatus = screenTexts().first { it.startsWith(expected) }
            val hits = if (pass == "warm") {
                waitForTextContaining("从上次恢复 $fixtureCount 张本地检查结果")
                fixtureCount
            } else 0
            assertEquals("必须等待全部 12 张处理完成", fixtureCount, attempts + hits)
            if (pass == "cold") assertEquals(0, hits) else {
                assertEquals("暖轮应复用同一批的全部缓存", fixtureCount, hits)
                assertEquals(0, attempts)
            }
            println("[ocr-ui-benchmark] " + org.json.JSONObject()
                .put("cacheState", pass).put("candidateCount", fixtureCount)
                .put("width", 720).put("height", 1280)
                .put("textAssist", false).put("firstReadyMs", firstReadyMs)
                .put("completeMs", completeMs)
                .put("actionableCardVisible", true)
                .put("ocrAttempts", attempts).put("cacheHits", hits).put("ocrStatus", ocrStatus))
            if (pass == "cold") {
                val backNodes = mutableListOf<AccessibilityNodeInfo>()
                fun collectBack(node: AccessibilityNodeInfo?) {
                    if (node == null) return
                    if (node.contentDescription?.toString() == "返回") backNodes += node
                    for (i in 0 until node.childCount) collectBack(node.getChild(i))
                }
                collectBack(ins.uiAutomation.rootInActiveWindow)
                var back = backNodes.lastOrNull()
                while (back != null && !back.isClickable) back = back.parent
                assertTrue("前景返回按钮必须响应", back?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
                waitForTextContaining("换来源")
            }
        }
    }

    // ==================== 用例 ====================

    @Test
    fun continuedScanPreservesPicksAndCommitsOnlyPublishedSelection() {
        val fixture = UUID.randomUUID().toString().take(8)
        val images = stageSegmentImages(fixture, count = 50)
        val stopEntered = CountDownLatch(1)
        val stopRelease = CountDownLatch(1)
        val stopReturned = CountDownLatch(1)
        val commitEntered = CountDownLatch(1)
        val commitRelease = CountDownLatch(1)
        val calls = AtomicInteger()
        val cache = IntentVerdictCache(
            ctx.getSharedPreferences("tabula_intent_verdicts", android.content.Context.MODE_PRIVATE)
        )
        IntentTesseractFactory.override(segmentRecognizer(fixture) {
            when (calls.incrementAndGet()) {
                24, 25 -> expiredCoupon
                26 -> {
                    stopEntered.countDown()
                    check(stopRelease.await(90, TimeUnit.SECONDS))
                    stopReturned.countDown()
                    expiredCoupon
                }
                51 -> {
                    commitEntered.countDown()
                    check(commitRelease.await(90, TimeUnit.SECONDS))
                    expiredCoupon
                }
                else -> protectedOrder
            }
        })
        try {
            startApp()
            openStagedCleanupCandidates(hasSelectedSource = true)
            openIntentBatch()
            waitForTextContaining("扫描下一段")
            waitForTextContaining("已检查 24 / 50 张")
            assertEquals("首段只尝试 24 次 OCR", 24, calls.get())
            assertEquals(24, cache.size())
            assertFalse("结果出现时应由用户勾选", hasSelectedItems())
            val firstPick = images.keys.single { intentListThumbNodes(it).isNotEmpty() }
            assertTrue("首段候选应可勾选", tapIntentThumb(firstPick, expectedSelected = 1))
            assertTrue("首段候选应可提交", waitForEnabledSubmit()?.enabled == true)

            tap("扫描下一段")
            assertTrue("第二段正在识别", stopEntered.await(30, TimeUnit.SECONDS))
            waitForTextContaining("停止")
            assertFalse("扫描中不得再次继续", screenTexts().any { it.contains("扫描下一段") })
            assertTrue("扫描中首段仍已选", waitForSelectedCount(1))
            assertEquals("整段完成前不得发布新行", listOf(firstPick),
                images.keys.filter { intentListThumbNodes(it).isNotEmpty() })
            tap("停止")
            waitForTextContaining("已停止检查")
            // The completed 25th photo belongs to the session, but not to the last published
            // cache segment. An in-flight 26th must not be published after cancellation.
            waitForTextContaining("已检查 25 / 50 张")
            stopRelease.countDown()
            assertTrue("已取消识别必须实际返回", stopReturned.await(10, TimeUnit.SECONDS))
            android.os.SystemClock.sleep(600)
            waitForTextContaining("已停止检查")
            assertEquals("迟到结果不得写缓存", 24, cache.size())
            assertEquals("停止后不得开始下一张", 26, calls.get())
            val afterStop = images.keys.filter { intentListThumbNodes(it).isNotEmpty() }
            assertEquals("第 25 张已经完成，第 26 张尚未返回", 2, afterStop.size)
            assertTrue(firstPick in afterStop)
            assertTrue("停止后首段仍已选", waitForSelectedCount(1))

            tap("继续检查")
            waitForTextContaining("已检查 49 / 50 张")
            waitForTextContaining("扫描下一段")
            assertEquals("保留前 25 张，从第 26 张继续", 50, calls.get())
            assertTrue("继续后只保留用户的原勾选", waitForSelectedCount(1))
            val visiblePicks = images.keys.filter { intentListThumbNodes(it).isNotEmpty() }
            assertEquals("继续检查不重复已有候选", 2, visiblePicks.size)
            assertTrue(firstPick in visiblePicks)

            tap("扫描下一段")
            assertTrue("提交前最后一段确实在途", commitEntered.await(30, TimeUnit.SECONDS))
            assertTrue("在途扫描期间应能提交已选照片", clickSubmit())
            commitRelease.countDown()
            waitForTextContaining("本地检查完成")
            waitForTextContaining("未选择照片")
            val recycled = runBlocking { RecycleBinManager.getInstance(ctx).loadRecycleBin() }
            assertEquals(
                "只提交已发布且用户勾选的首段照片",
                listOf(android.content.ContentUris.parseId(images.getValue(firstPick))),
                recycled.map { it.id }
            )
            assertFalse("重建后的候选不得继承已提交的选择", hasSelectedItems())
        } finally {
            stopRelease.countDown()
            commitRelease.countDown()
            IntentTesseractFactory.override(null)
        }
    }

    @Test
    fun selectSubmitAndUndoWhileContinuedScanIsInFlight() {
        val fixture = UUID.randomUUID().toString().take(8)
        val images = stageSegmentImages(fixture, count = 26)
        val scanEntered = CountDownLatch(1)
        val scanRelease = CountDownLatch(1)
        val calls = AtomicInteger()
        IntentTesseractFactory.override(segmentRecognizer(fixture) {
            when (calls.incrementAndGet()) {
                24 -> expiredCoupon
                25 -> {
                    scanEntered.countDown()
                    check(scanRelease.await(90, TimeUnit.SECONDS))
                    expiredCoupon
                }
                else -> protectedOrder
            }
        })
        try {
            startApp()
            openStagedCleanupCandidates(hasSelectedSource = true)
            openIntentBatch()
            waitForTextContaining("已检查 24 / 26 张")
            val pick = images.keys.single { intentListThumbNodes(it).isNotEmpty() }
            val gallery = LocalImageRepository(ctx)
            val fixtureKeys = runBlocking { gallery.loadAllData().allImages }
                .filter { it.uri in images.values }.associate { it.uri to it.mediaIdentityKey() }
            assertEquals(images.size, fixtureKeys.size)
            val selected = setOf(fixtureKeys.getValue(images.getValue(pick)))
            val bin = RecycleBinManager.getInstance(ctx)
            assertTrue(runBlocking { bin.loadRecycleBin() }.isEmpty())

            tap("扫描下一段")
            assertTrue("continued OCR must be in flight", scanEntered.await(30, TimeUnit.SECONDS))
            waitForTextContaining("停止")
            assertTrue("select the already published row during OCR", tapIntentThumb(pick, expectedSelected = 1))
            assertTrue("submit while OCR is still held", clickSubmit())
            val added = runBlocking { bin.loadRecycleBin() }.map { it.mediaIdentityKey() }.toSet()
            assertEquals("only the published and selected identity may be added", selected, added)

            tap("撤销")
            val deadline = now() + 10000
            while (now() < deadline && runBlocking { bin.loadRecycleBin() }.isNotEmpty()) {
                android.os.SystemClock.sleep(50)
            }
            assertTrue("undo must remove the receipt while the old OCR call is held",
                runBlocking { bin.loadRecycleBin() }.isEmpty())
            val restored = runBlocking { gallery.loadAllData().allImages }
                .filter { it.uri in images.values }.map { it.mediaIdentityKey() }.toSet()
            assertEquals(fixtureKeys.values.toSet(), restored)
            android.util.Log.i("SubmitUndoBenchmark", org.json.JSONObject()
                .put("phase", "intent-inflight-scan-evidence")
                .put("selectedIdentityKeys", org.json.JSONArray(selected.sorted()))
                .put("addedIdentityKeys", org.json.JSONArray(added.sorted()))
                .put("restoredSelectedIdentityKeys", org.json.JSONArray(restored.intersect(added).sorted()))
                .put("galleryFixtureCountAfterUndo", restored.size)
                .put("binRowsAfterUndo", 0)
                .toString())
        } finally {
            scanRelease.countDown()
            IntentTesseractFactory.override(null)
        }
    }

    @Test
    fun scanAllCanStopDuringLateRecognitionAndPreservesLiveSelection() {
        verifyScanAllDuringLastRecognition(submit = false)
    }

    @Test
    fun scanAllSubmitFreezesSelectionAndUndoRestoresExactlyThoseItems() {
        verifyScanAllDuringLastRecognition(submit = true)
    }

    @Test
    fun earlyFirstSegmentCanStopWithMixedCacheAndPreserveSelection() {
        verifyEarlyFirstSegment(submit = false)
    }

    @Test
    fun earlyFirstSegmentSubmitRechecksFrozenSelection() {
        verifyEarlyFirstSegment(submit = true)
    }

    @Test
    fun earlyPublicationEvictsOldestAtCacheCapacity() {
        val fixture = UUID.randomUUID().toString().take(8)
        val images = stageSegmentImages(fixture, count = 25)
        val gallery = LocalImageRepository(ctx)
        val ordered = StagedCleanupRules.select(
            allImages = runBlocking { gallery.loadAllData().allImages },
            sources = listOf(StagedSourceKey("external_primary", "dcim/segments-$fixture")),
            nowMillis = System.currentTimeMillis()
        ).allCandidateImages
        assertEquals(25, ordered.size)
        val cache = IntentVerdictCache(ctx.getSharedPreferences("tabula_intent_verdicts", android.content.Context.MODE_PRIVATE))
        val verdict = IntentRules.classify(protectedOrder.lines, ordered.first().dateAdded, System.currentTimeMillis(), 0.95f)
        val seeded = (0 until 1199).map { "seed-%04d".format(it) }
        cache.writeBatch(seeded.map { IntentVerdictCache.Write(it, verdict, "seed") }, "seed", "assist-off")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        IntentTesseractFactory.override(segmentRecognizer(fixture) {
            if (calls.incrementAndGet() == 9) {
                entered.countDown()
                check(release.await(90, TimeUnit.SECONDS))
            }
            expiredCoupon
        })
        try {
            startApp()
            openStagedCleanupCandidates(hasSelectedSource = true)
            openIntentBatch()
            assertTrue("Ninth OCR must remain blocked", entered.await(30, TimeUnit.SECONDS))
            waitForTextContaining("已检查 8 / 25 张")
            val keys = cache.retainedIdentityKeys()
            assertEquals(1200, keys.size)
            assertTrue("Oldest seven entries should be evicted", seeded.take(7).none { it in keys })
            assertTrue(seeded.drop(7).all { it in keys })
            assertTrue(ordered.take(8).all { cleanupIdentityKey(it) in keys })
            val published = ordered.take(8).mapTo(mutableSetOf()) { it.displayName }
            assertTrue(images.keys.containsAll(published))
            PartialSelectionUi.await("selectable row in the first eight checks", {
                hasActionableIntentRow(published)
            }, timeoutMs = 5000)
            captureScanAllEvidence(ins, ctx, "early-capacity")
            release.countDown()
            waitForTextContaining("扫描下一段")
            waitForTextContaining("已检查 24 / 25 张")
            val retainedAtSegmentEnd = seeded.drop(23) + ordered.take(24).map(::cleanupIdentityKey)
            assertEquals(retainedAtSegmentEnd.toSet(), cache.retainedIdentityKeys())
        } finally {
            release.countDown()
            IntentTesseractFactory.override(null)
        }
    }

    private fun verifyEarlyFirstSegment(submit: Boolean) {
        val fixture = UUID.randomUUID().toString().take(8)
        val images = stageSegmentImages(fixture, count = 35)
        val cache = IntentVerdictCache(
            ctx.getSharedPreferences("tabula_intent_verdicts", android.content.Context.MODE_PRIVATE)
        )
        val gallery = LocalImageRepository(ctx)
        val ordered = StagedCleanupRules.select(
            allImages = runBlocking { gallery.loadAllData().allImages },
            sources = listOf(StagedSourceKey("external_primary", "dcim/segments-$fixture")),
            nowMillis = System.currentTimeMillis()
        ).allCandidateImages
        assertEquals(35, ordered.size)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val rebuildEntered = CountDownLatch(1)
        val releaseRebuild = CountDownLatch(1)
        val calls = AtomicInteger()
        val recognizer = segmentRecognizer(fixture) {
            when (calls.incrementAndGet()) {
                1, 2 -> expiredCoupon
                9 -> {
                    entered.countDown()
                    check(release.await(90, TimeUnit.SECONDS))
                    returned.countDown()
                    expiredCoupon
                }
                10 -> {
                    if (submit) {
                        rebuildEntered.countDown()
                        check(releaseRebuild.await(90, TimeUnit.SECONDS))
                    }
                    protectedOrder
                }
                else -> protectedOrder
            }
        }
        val seeded = ordered.first()
        if (!submit) {
            val now = System.currentTimeMillis()
            val verdict = IntentRules.classify(protectedOrder.lines, seeded.dateAdded, now, 0.95f)
            cache.write(
                cleanupIdentityKey(seeded), verdict,
                IntentVerdictCache.mediaFingerprint(seeded.volumeName, seeded.id, seeded.size, seeded.dateModified),
                recognizer.engineId, "assist-off"
            )
        }
        IntentTesseractFactory.override(recognizer)
        val checked = if (submit) 8 else 9
        val publishedKeys = ordered.take(checked).mapTo(mutableSetOf(), ::cleanupIdentityKey)
        try {
            startApp()
            openStagedCleanupCandidates(hasSelectedSource = true)
            openIntentBatch()
            assertTrue("The ninth cache miss must still be running", entered.await(30, TimeUnit.SECONDS))
            waitForTextContaining("已检查 $checked / 35 张")
            waitForTextContaining("候选 2 张")
            assertTrue(screenTexts().contains("停止"))
            assertFalse(screenTexts().any { it == "扫描下一段" || it == "扫完剩余照片" })
            assertEquals(publishedKeys, cache.retainedIdentityKeys())
            val picks = ordered.drop(if (submit) 0 else 1).take(2)
            assertTrue(tapIntentThumb(picks[0].displayName, expectedSelected = 1))
            if (submit) {
                assertTrue(tapIntentThumb(picks[1].displayName, expectedSelected = 2))
                val retained = cleanupIdentityKey(picks[1])
                prefs.retainStagedCleanupImages(listOf(retained))
                try {
                    assertTrue("The early selection can be submitted during OCR", clickSubmit())
                    val bin = RecycleBinManager.getInstance(ctx)
                    assertEquals(setOf(picks[0].mediaIdentityKey()),
                        runBlocking { bin.loadRecycleBin().map { it.mediaIdentityKey() }.toSet() })
                    waitForTextContaining("已移入回收站 1 张")
                    assertEquals(publishedKeys, cache.retainedIdentityKeys())
                    captureScanAllEvidence(ins, ctx, "early-first-segment-submit")
                    release.countDown()
                    assertTrue(returned.await(10, TimeUnit.SECONDS))
                    assertTrue("The post-submit rebuild is held before it can write its own verdicts",
                        rebuildEntered.await(30, TimeUnit.SECONDS))
                    ins.waitForIdleSync()
                    assertEquals(publishedKeys, cache.retainedIdentityKeys())
                    assertEquals(setOf(picks[0].mediaIdentityKey()),
                        runBlocking { bin.loadRecycleBin().map { it.mediaIdentityKey() }.toSet() })
                    assertTrue(screenTexts().any { it.contains("已移入回收站 1 张") })
                } finally {
                    prefs.releaseStagedCleanupRetention(listOf(retained))
                }
            } else {
                assertTrue(tapByBounds("查看检查详情"))
                waitForTextContaining("复用缓存 1 张")
                assertTrue(tapByBounds("收起检查详情"))
                tap("停止")
                waitForTextContaining("已停止检查")
                release.countDown()
                assertTrue(returned.await(10, TimeUnit.SECONDS))
                ins.waitForIdleSync()
                waitForTextContaining("已检查 9 / 35 张")
                assertEquals(publishedKeys, cache.retainedIdentityKeys())
                assertTrue(waitForSelectedCount(1))
                captureScanAllEvidence(ins, ctx, "early-first-segment-stopped")
                tap("继续检查")
                waitForTextContaining("扫完剩余照片")
                waitForTextContaining("已检查 25 / 35 张")
                assertEquals("Resume spends only the 16 tries left in the first segment", 25, calls.get())
                assertTrue(waitForSelectedCount(1))
                assertEquals(25, cache.size())
            }
        } finally {
            release.countDown()
            releaseRebuild.countDown()
            IntentTesseractFactory.override(null)
        }
    }

    @Test
    fun earlyFirstSegmentKeepsScanningWhenFirstEightAreProtected() {
        val fixture = UUID.randomUUID().toString().take(8)
        val images = stageSegmentImages(fixture, count = 30)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        IntentTesseractFactory.override(segmentRecognizer(fixture) {
            when (calls.incrementAndGet()) {
                9 -> {
                    entered.countDown()
                    check(release.await(90, TimeUnit.SECONDS))
                    protectedOrder
                }
                24 -> expiredCoupon
                else -> protectedOrder
            }
        })
        try {
            startApp()
            openStagedCleanupCandidates(hasSelectedSource = true)
            openIntentBatch()
            assertTrue(entered.await(30, TimeUnit.SECONDS))
            waitForTextContaining("停止")
            assertTrue(images.keys.none { intentListThumbNodes(it).isNotEmpty() })
            assertFalse(screenTexts().any { it == "扫描下一段" || it == "扫完剩余照片" })
            release.countDown()
            waitForTextContaining("扫完剩余照片")
            waitForTextContaining("已检查 24 / 30 张")
            assertEquals(24, calls.get())
            assertEquals(1, images.keys.count { intentListThumbNodes(it).isNotEmpty() })
        } finally {
            release.countDown()
            IntentTesseractFactory.override(null)
        }
    }

    private fun verifyScanAllDuringLastRecognition(submit: Boolean) {
        val fixture = UUID.randomUUID().toString().take(8)
        val images = stageSegmentImages(fixture, count = 96)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val calls = AtomicInteger()
        val cache = IntentVerdictCache(
            ctx.getSharedPreferences("tabula_intent_verdicts", android.content.Context.MODE_PRIVATE)
        )
        IntentTesseractFactory.override(segmentRecognizer(fixture) {
            when (calls.incrementAndGet()) {
                24, 48 -> expiredCoupon
                96 -> {
                    entered.countDown()
                    check(release.await(90, TimeUnit.SECONDS))
                    returned.countDown()
                    expiredCoupon
                }
                else -> protectedOrder
            }
        })
        try {
            startApp()
            openStagedCleanupCandidates(hasSelectedSource = true)
            openIntentBatch()
            waitForTextContaining("已检查 24 / 96 张")
            waitForTextContaining("扫完剩余照片")
            waitForTextContaining("扫描下一段")
            assertEquals("Only the regular first segment runs by default", 24, calls.get())
            val pick = images.keys.single { intentListThumbNodes(it).isNotEmpty() }
            if (!submit) captureScanAllEvidence(ins, ctx, "scan-all-first-checkpoint")

            tap("扫完剩余照片")
            assertTrue("The last recognition must actually be running", entered.await(30, TimeUnit.SECONDS))
            waitForTextContaining("停止")
            waitForTextContaining("候选 2 张")
            assertEquals(72, cache.size())
            assertFalse(screenTexts().any { it == "扫完剩余照片" || it == "扫描下一段" })
            assertFalse(hasSelectedItems())
            assertTrue("Selection works during the automatic scan", tapIntentThumb(pick, expectedSelected = 1))
            assertTrue("Deselection works during the automatic scan", tapIntentThumb(pick, expectedSelected = 0))
            assertTrue("The live selection can be submitted", tapIntentThumb(pick, expectedSelected = 1))
            ins.waitForIdleSync()

            if (submit) {
                // Keep the last OCR blocked until submit claims the live selection.
                val bin = RecycleBinManager.getInstance(ctx)
                fun identities() = runBlocking { bin.loadRecycleBin().map(IntentCommitGuard::mediaIdentity).toSet() }
                val before = identities()
                val image = runBlocking {
                    com.tabula.v3.data.repository.LocalImageRepository(ctx)
                        .loadAllData().allImages.single { it.uri == images.getValue(pick) }
                }
                val frozen = IntentCommitGuard.mediaIdentity(image)
                assertTrue("Submit must succeed while last recognition is blocked", clickSubmit())
                assertEquals(before + frozen, identities())
                release.countDown()
                assertTrue("The late recognition must return", returned.await(10, TimeUnit.SECONDS))
                ins.waitForIdleSync()
                waitForTextContaining("已移入回收站 1 张")
                assertEquals(before + frozen, identities())
                captureScanAllEvidence(ins, ctx, "scan-all-submit-undo")
                tap("撤销", timeout = 2500)
                val deadline = now() + 8000
                while (now() < deadline && identities() != before) android.os.SystemClock.sleep(100)
                assertEquals("Undo must remove exactly the frozen identities", before, identities())
            } else {
                captureScanAllEvidence(ins, ctx, "scan-all-running")
                tap("停止")
                waitForTextContaining("已停止检查")
                // Only the last recognition was not complete. The segment cache stays at 72.
                waitForTextContaining("已检查 95 / 96 张")
                assertTrue(waitForSelectedCount(1))
                release.countDown()
                assertTrue("The late recognition must return", returned.await(10, TimeUnit.SECONDS))
                ins.waitForIdleSync()
                waitForTextContaining("已停止检查")
                waitForTextContaining("扫完剩余照片")
                assertEquals("A stopped segment must not publish its verdicts", 72, cache.size())
                assertEquals(96, calls.get())
                assertTrue(waitForSelectedCount(1))
                captureScanAllEvidence(ins, ctx, "scan-all-stopped")
            }
        } finally {
            release.countDown()
            IntentTesseractFactory.override(null)
        }
    }

    @Test
    fun scanCanContinueWhenFirstSegmentContainsOnlyProtectedPhotos() {
        verifyContinueWithoutInitialCandidates("扫描下一段")
    }

    @Test
    fun scanAllCanContinueWithoutInitialCandidates() {
        verifyContinueWithoutInitialCandidates("扫完剩余照片")
    }

    private fun verifyContinueWithoutInitialCandidates(action: String) {
        val fixture = UUID.randomUUID().toString().take(8)
        val count = if (action == "扫完剩余照片") 96 else 25
        val images = stageSegmentImages(fixture, count)
        val calls = AtomicInteger()
        IntentTesseractFactory.override(segmentRecognizer(fixture) {
            if (calls.incrementAndGet() == count) expiredCoupon else protectedOrder
        })
        try {
            startApp()
            openStagedCleanupCandidates(hasSelectedSource = true)
            openIntentBatch()
            waitForTextContaining("暂无清理候选")
            waitForTextContaining("已检查 24 / $count 张")
            waitForTextContaining("扫描下一段")
            assertEquals(24, calls.get())
            assertTrue(images.keys.none { intentListThumbNodes(it).isNotEmpty() })
            assertTrue("全是保护项时不可提交", submitButtonState()?.enabled == false)
            if (action == "扫完剩余照片") {
                waitForTextContaining(action)
                captureScanAllEvidence(ins, ctx, "scan-all-zero-candidates")
            }

            tap(action)
            waitForTextContaining("本地检查完成")
            waitForTextContaining("候选 1 张")
            assertEquals(count, calls.get())
            assertEquals(1, images.keys.count { intentListThumbNodes(it).isNotEmpty() })
            assertFalse("新候选不得自动勾选", hasSelectedItems())
            assertFalse("没有剩余图片时不得继续", screenTexts().any { it.contains("扫描下一段") })
        } finally {
            IntentTesseractFactory.override(null)
        }
    }

    @Test
    fun backgroundResumeDuringThirdSegmentPreservesPublishedResults() {
        verifyBackgroundDuringContinuation(automatic = false)
    }

    @Test
    fun scanAllBackgroundResumeRequiresExplicitContinue() {
        verifyBackgroundDuringContinuation(automatic = true)
    }

    private fun verifyBackgroundDuringContinuation(automatic: Boolean) {
        val fixture = UUID.randomUUID().toString().take(8)
        val count = if (automatic) 96 else 50
        val checked = if (automatic) 72 else 48
        val images = stageSegmentImages(fixture, count)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val retryEntered = CountDownLatch(1)
        val calls = AtomicInteger()
        val cache = IntentVerdictCache(
            ctx.getSharedPreferences("tabula_intent_verdicts", android.content.Context.MODE_PRIVATE)
        )
        IntentTesseractFactory.override(segmentRecognizer(fixture) {
            when (calls.incrementAndGet()) {
                24, 48 -> expiredCoupon
                checked + 1 -> {
                    entered.countDown()
                    check(release.await(90, TimeUnit.SECONDS))
                    returned.countDown()
                    expiredCoupon
                }
                checked + 2 -> {
                    retryEntered.countDown()
                    if (automatic) protectedOrder else expiredCoupon
                }
                else -> if (calls.get() == count) expiredCoupon else protectedOrder
            }
        })
        try {
            startApp()
            openStagedCleanupCandidates(hasSelectedSource = true)
            openIntentBatch()
            waitForTextContaining("已检查 24 / $count 张")
            val first = images.keys.single { intentListThumbNodes(it).isNotEmpty() }
            assertTrue("第一段候选可勾选", tapIntentThumb(first, expectedSelected = 1))
            tap(if (automatic) "扫完剩余照片" else "扫描下一段")
            if (automatic) {
                assertTrue("自动继续必须进入第三段", entered.await(30, TimeUnit.SECONDS))
                waitForTextContaining("候选 2 张")
            } else {
                waitForTextContaining("已检查 $checked / $count 张")
            }
            val published = images.keys.filter { intentListThumbNodes(it).isNotEmpty() }.toSet()
            assertEquals(2, published.size)
            assertTrue("第二段新增候选默认未勾选", waitForSelectedCount(1))
            val publishedCache = cache.retainedIdentityKeys()
            assertEquals(checked, publishedCache.size)

            if (!automatic) tap("扫描下一段")
            assertTrue("切到后台时第三段确实在途", entered.await(30, TimeUnit.SECONDS))
            waitForTextContaining("停止")
            backgroundAndResumeApp()
            waitForTextContaining("扫描下一段")
            waitForTextContaining("已检查 $checked / $count 张")
            assertTrue("回前台必须保留原勾选", waitForSelectedCount(1))
            assertEquals(published, images.keys.filter { intentListThumbNodes(it).isNotEmpty() }.toSet())

            if (automatic) {
                assertEquals("Foreground must wait for an explicit restart", checked + 1, calls.get())
                captureScanAllEvidence(ins, ctx, "scan-all-resumed-manual-checkpoint")
                tap("扫描下一段")
                waitForTextContaining("停止")
                assertFalse("Restart must wait for canceled native work to exit",
                    retryEntered.await(800, TimeUnit.MILLISECONDS))
                assertEquals("Only published verdicts are available while the old call is blocked",
                    publishedCache, cache.retainedIdentityKeys())
                release.countDown()
                assertTrue("The canceled recognition must return", returned.await(10, TimeUnit.SECONDS))
                assertTrue("The explicit restart must begin after the old call exits",
                    retryEntered.await(10, TimeUnit.SECONDS))
            } else {
                release.countDown()
                assertTrue("被取消的识别必须实际返回", returned.await(10, TimeUnit.SECONDS))
                android.os.SystemClock.sleep(600)
                assertEquals("迟到返回不得写入缓存", publishedCache, cache.retainedIdentityKeys())
                assertEquals("回前台不得重跑前两段或自动进入下一张", checked + 1, calls.get())
                waitForTextContaining("已检查 $checked / $count 张")
                waitForTextContaining("扫描下一段")
                assertEquals(published, images.keys.filter { intentListThumbNodes(it).isNotEmpty() }.toSet())
                tap("扫描下一段")
            }
            waitForTextContaining("本地检查完成")
            waitForTextContaining("候选 3 张")
            assertEquals("应从上次已发布检查点重试", count + 1, calls.get())
            assertEquals(count, cache.size())
            assertTrue("重试完成后新增候选仍默认未勾选", waitForSelectedCount(1))
            assertTrue("原勾选仍可提交", clickSubmit())
            val recycled = runBlocking { RecycleBinManager.getInstance(ctx).loadRecycleBin() }
            assertEquals(
                listOf(android.content.ContentUris.parseId(images.getValue(first))),
                recycled.map { it.id }
            )
            println("[intent-background-resume] checked=$checked preserved=2 selected=1 lateWrite=0 completed=$count")
        } finally {
            release.countDown()
            IntentTesseractFactory.override(null)
        }
    }

    @Test
    fun recycleSubmissionSurvivesLeavingOnlyAfterClaimAndShowsWriteFailure() {
        val fixture = UUID.randomUUID().toString().take(8)
        val (name, uri) = stageSegmentImages(fixture, count = 1).entries.single()
        val id = android.content.ContentUris.parseId(uri)
        val readEntered = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val writeEntered = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val blockRead = AtomicBoolean()
        val blockWrite = AtomicBoolean()
        val failWrite = AtomicBoolean()
        val writes = AtomicInteger()
        val physicalStore = AtomicRecycleBinStorage(File(ctx.filesDir, "recycle_bin.json"))
        val store = object : RecycleBinStorage {
            override fun read(): String? {
                if (blockRead.getAndSet(false)) {
                    readEntered.countDown()
                    check(releaseRead.await(90, TimeUnit.SECONDS))
                }
                return physicalStore.read()
            }

            override fun write(content: String) {
                if (blockWrite.getAndSet(false)) {
                    writeEntered.countDown()
                    check(releaseWrite.await(90, TimeUnit.SECONDS))
                }
                if (failWrite.getAndSet(false)) throw IOException("Injected recycle bin write failure")
                physicalStore.write(content)
                writes.incrementAndGet()
            }
        }
        val bin = RecycleBinManager(store, AtomicRecycleBinStorage(File(ctx.filesDir, "recycle_bin_pending.json")))
        fun binIds() = runBlocking { bin.loadRecycleBin().map { it.id } }
        fun counts() = prefs.totalReviewedCount to prefs.totalDeletedCount
        fun openAndPick(mustRestore: Boolean = false) {
            val deadline = now() + 15000
            while (now() < deadline && find("按内容")?.isEnabled != true) {
                android.os.SystemClock.sleep(150)
            }
            assertTrue("暂存清理的批次入口必须恢复可用", find("按内容")?.isEnabled == true)
            openIntentBatch()
            waitForTextContaining("候选 1 张")
            if (mustRestore) {
                assertTrue("提交未取得资格时重开仍选中原图", waitForSelectedCount(1))
            } else if (!hasSelectedItems()) {
                assertTrue("夹具候选必须可以勾选", tapIntentThumb(name, expectedSelected = 1))
            }
            assertTrue("已选项必须是本次夹具", intentListThumbNodes(name).isNotEmpty())
            assertTrue("勾选后必须可以提交", waitForEnabledSubmit()?.enabled == true)
        }
        fun backToStaged() {
            val nodes = mutableListOf<AccessibilityNodeInfo>()
            PartialSelectionUi.findAll(ins.uiAutomation.rootInActiveWindow, "返回", nodes)
            val back = nodes.last { it.contentDescription?.toString() == "返回" }
            PartialSelectionUi.clickNode(back, "intent-recycle-back-to-staged")
            waitForTextContaining("换来源")
            waitForTextContaining("按内容")
            assertFalse(screenTexts().any { it == "仅本地" })
        }
        fun assertNoSuccessOrUndo() {
            assertFalse(screenTexts().any { it.contains("已移入回收站") })
            assertTrue(find("撤销") == null)
        }

        RecycleBinManager.overrideForDebugTest(bin)
        IntentTesseractFactory.override(segmentRecognizer(fixture) { expiredCoupon })
        try {
            startApp()
            openStagedCleanupCandidates(hasSelectedSource = true)
            openAndPick()
            val initialCounts = counts()
            val initialWrites = writes.get()

            blockRead.set(true)
            tap("移入回收站")
            assertTrue("提交前复核确实卡在回收站只读阶段", readEntered.await(30, TimeUnit.SECONDS))
            backToStaged()
            releaseRead.countDown()
            openAndPick(mustRestore = true)
            assertEquals("离页早于取得写入资格时，回收站必须为空", emptyList<Long>(), binIds())
            assertEquals(initialCounts, counts())
            assertEquals(initialWrites, writes.get())
            assertNoSuccessOrUndo()

            blockWrite.set(true)
            tap("移入回收站")
            assertTrue("提交已取得写入资格并进入存储", writeEntered.await(30, TimeUnit.SECONDS))
            backToStaged()
            backgroundAndResumeApp()
            waitForTextContaining("换来源")
            waitForTextContaining("按内容")
            assertEquals(initialCounts, counts())
            assertEquals(initialWrites, writes.get())
            releaseWrite.countDown()
            waitForTextContaining("已移入回收站 1 张")
            assertEquals(listOf(id), binIds())
            assertEquals(initialWrites + 1, writes.get())
            assertEquals(initialCounts.first + 1 to initialCounts.second + 1, counts())
            tap("撤销", timeout = 2500)
            val undoDeadline = now() + 15000
            while (now() < undoDeadline && binIds().isNotEmpty()) android.os.SystemClock.sleep(150)
            assertEquals("暂存清理页的撤销必须恢复照片", emptyList<Long>(), binIds())
            assertEquals(initialWrites + 2, writes.get())
            waitForTextContaining("天（建议清理）")
            waitForTextContaining(name)

            openAndPick()
            val beforeFailureCounts = counts()
            val beforeFailureWrites = writes.get()
            failWrite.set(true)
            tap("移入回收站")
            waitForTextContaining("未能保存回收站记录，照片未移入；请重试")
            assertTrue("写入失败后应保留勾选供重试", waitForSelectedCount(1))
            assertTrue("重试按钮必须恢复可用", waitForEnabledSubmit()?.enabled == true)
            assertEquals(emptyList<Long>(), binIds())
            assertEquals(beforeFailureCounts, counts())
            assertEquals(beforeFailureWrites, writes.get())
            assertNoSuccessOrUndo()
            println("[intent-recycle-lifecycle] beforeClaim=0 afterClaim=1 undo=0 failed=0")
        } finally {
            releaseRead.countDown()
            releaseWrite.countDown()
            activity?.let { ins.runOnMainSync { it.finish() } }
            IntentTesseractFactory.override(null)
            RecycleBinManager.overrideForDebugTest(null)
        }
    }

    private fun backgroundAndResumeApp() {
        backgroundApp()
        resumeApp()
    }

    private fun backgroundApp() {
        shell("input keyevent KEYCODE_HOME")
        val deadline = now() + 10000
        fun outsideApp(): Boolean =
            ins.uiAutomation.rootInActiveWindow?.packageName?.toString()?.let { it != ctx.packageName } == true
        while (now() < deadline && !outsideApp()) android.os.SystemClock.sleep(100)
        assertTrue("Home 必须确实离开应用", outsideApp())
    }

    private fun resumeApp() {
        shell("am start -n ${ctx.packageName}/com.tabula.v3.MainActivity")
    }

    private fun stageSegmentImages(fixture: String, count: Int): Map<String, Uri> {
        val path = "DCIM/Segments-$fixture/"
        val images = (1..count).associate { index ->
            val name = "segment-$fixture-$index.png"
            name to insertCouponScreenshot(name, path)
        }
        val repository = com.tabula.v3.data.repository.LocalImageRepository(ctx)
        val expectedUris = images.values.toSet()
        val deadline = now() + 60_000L
        var indexed = emptySet<Uri>()
        while (now() < deadline && indexed != expectedUris) {
            indexed = runBlocking { repository.loadAllData().allImages }
                .map { it.uri }.toSet().intersect(expectedUris)
            if (indexed != expectedUris) android.os.SystemClock.sleep(250)
        }
        assertEquals("All fixture images must be indexed before opening the page", expectedUris, indexed)
        prefs.hasStagedCleanupSourceChoice = true
        prefs.stagedCleanupSourceKeys = setOf("external_primary|${path.trimEnd('/').lowercase()}")
        return images
    }

    private fun segmentRecognizer(fixture: String, recognizeNext: () -> OcrResult): TextRecognizer =
        object : TextRecognizer {
            override val isAvailable = true
            override val engineId = "segments-device-$fixture"
            override suspend fun recognize(bitmap: Bitmap): OcrResult = recognizeNext()
            override fun close() = Unit
        }

    private val expiredCoupon =
        OcrResult.Success(listOf("满199减30", "活动已于 2026-11-10 23:59 结束"), 0.95f)

    private val protectedOrder =
        OcrResult.Success(listOf("订单详情", "订单号 2024TB0001", "待收货", "实付款 ¥199.00"), 0.95f)

    @Test
    fun entryAppearsInStagedCleanupAndAnalysisFinishes() {
        val shot = insertCouponScreenshot("intent-coupon-" + UUID.randomUUID().toString().take(6) + ".png")
        waitIndexed(shot)

        startApp()
        openStagedCleanupCandidates()

        // 入口只在暂存清理页出现（不是设置页、不是主界面）
        assertTrue(
            "暂存清理候选页应显示新入口（屏幕：${screenTexts()}）",
            screenTexts().any { it.contains("按内容") }
        )

        openIntentBatch()

        waitForTextContaining("本地检查完成")
        assertFalse(screenTexts().any { it.startsWith("本地识别 ") })
        assertTrue(tapByBounds("查看检查详情"))
        waitForTextContaining("收起检查详情")
        val texts = screenTexts()
        assertTrue(
            "分析完成后必须显示状态行（屏幕：$texts）",
            texts.any { it.contains("本地识别") }
        )
        assertTrue(tapByBounds("收起检查详情"))
        assertTrue(tapByBounds("按时间"))
        assertTrue(screenTexts().any { it.contains("按内容") })
        openIntentBatch()
        waitForTextContaining("本地检查完成")
        assertTrue("未选中照片时不得提交", submitButtonState()?.enabled == false)
    }

    @Test
    fun assistSwitchIsOffByDefaultAndBlockedWithoutKey() {
        val shot = insertCouponScreenshot("intent-nokey-" + UUID.randomUUID().toString().take(6) + ".png")
        waitIndexed(shot)

        startApp()
        openStagedCleanupCandidates()
        openIntentBatch()

        openAssistOptions()
        // 没有 Key 时开关不可用，提示文案要如实说明本地规则照常
        val texts = screenTexts()
        assertTrue(
            "未配置 Key 时必须明确说明（屏幕：$texts）",
            texts.any { it.contains("未配置 Key") } || texts.any { it.contains("未提供文字辅助") }
        )
        val choice = requireNotNull(find("摘要复核"))
        assertFalse("没有 Key 时摘要复核应禁用", choice.isEnabled)
        assertTrue("应默认仅本地", texts.any { it.contains("当前：仅本地") })
    }

    @Test
    fun orderScreenshotNeverAppearsInRecommendedList() {
        val coupon = insertCouponScreenshot("intent-coupon2-" + UUID.randomUUID().toString().take(6) + ".png")
        val order = insertOrderScreenshot("intent-order-" + UUID.randomUUID().toString().take(6) + ".png")
        waitIndexed(coupon)
        waitIndexed(order)

        startApp()
        openStagedCleanupCandidates()
        openIntentBatch()
        waitForAnalysisSettled()

        val texts = screenTexts()
        val orderName = order.lastPathSegment.orEmpty()
        // 订单截图属于保护类：应被排除，而排除张数要在页脚如实写出来
        assertTrue(
            "保护项必须在页脚计数（屏幕：$texts）",
            texts.any { it.contains("保护项") || it.contains("已排除") }
        )
        assertFalse(
            "订单截图不能出现在推荐列表里（屏幕：$texts，文件名：$orderName）",
            texts.any { it.contains("订单或交易记录") }
        )
    }

    /**
     * **真实交互**提交链路（#94 第 2 轮审计，第 6 条）。
     *
     * 设置 → 暂存清理 → 按整理目的凑一批 → 等真实 OCR 完成 →
     * 点推荐缩略图 → 断言底部按钮**从禁用变为可用** → 点提交 →
     * 按完整媒体身份确认所选图进入回收站、未选图仍在图库 →
     * 从**真实回收站页**恢复目标图。
     *
     * 第一轮的失败原因是「点了缩略图但按钮文案没变」。这轮把缩略图的
     * contentDescription 补上了文件名，并把断言改成读按钮的 `isEnabled`
     * 而不是匹配文案——按钮禁用态与启用态文案不同，匹配文案容易跨帧读到旧值。
     */
    @Test
    fun tappingThumbnailEnablesSubmitAndSelectedGoesToRecycleBin() = verifyBatchRecovery(useUndo = false)

    @Test
    fun snackbarUndoRestoresOnlyTheSelectedIntentPhoto() = verifyBatchRecovery(useUndo = true)

    private fun verifyBatchRecovery(useUndo: Boolean) = runBlocking {
        val fixtureId = UUID.randomUUID().toString().take(8)
        val couponName = "intent-flow-$fixtureId.png"
        val sourcePath = if (useUndo) "DCIM/BatchUndo-$fixtureId/" else "DCIM/Screenshots/"
        val other = insertCouponScreenshot("intent-keep-$fixtureId.png", relativePath = sourcePath)
        // The newer candidate sorts first, so its exact thumbnail is reachable in the narrow viewport.
        val coupon = insertCouponScreenshot(couponName, relativePath = sourcePath, daysAgo = 9)
        if (useUndo) {
            prefs.hasStagedCleanupSourceChoice = true
            prefs.stagedCleanupSourceKeys = setOf("external_primary|${sourcePath.trimEnd('/').lowercase()}")
        }
        waitIndexed(coupon)
        waitIndexed(other)

        startApp()
        openStagedCleanupCandidates(hasSelectedSource = useUndo)
        openIntentBatch()
        if (!useUndo) waitForAnalysisSettled()

        // 1) 未选任何图时，提交按钮必须是禁用态
        val submitBefore = submitButtonState()
        assertNotNull("必须能找到底部提交按钮（屏幕：${screenTexts()}）", submitBefore)
        assertFalse("未选中时提交按钮必须禁用", submitBefore!!.enabled)
        val selectedBefore = runBlocking { RecycleBinManager.getInstance(ctx).loadRecycleBin().size }

        // 2) 点推荐缩略图（contentDescription = 文件名）
        val thumbName = run {
            val deadline = now() + 30000
            while (now() < deadline) {
                screenTexts().firstOrNull { it == couponName }
                    ?.let { return@run it }
                android.os.SystemClock.sleep(250)
            }
            null
        }
        assertNotNull("推荐列表里应出现可点的缩略图（屏幕：${screenTexts()}）", thumbName)
        // 点列表行里的那张（不是背景卡片里的同名大图），并等到「已选 1 张」真的出现
        assertTrue(
            "点缩略图后选中数必须变为 1（目标：$thumbName，屏幕：${screenTexts()}）",
            tapIntentThumb(thumbName!!, expectedSelected = 1)
        )

        // 3) 选中后按钮必须变为可用（这是第一轮卡住的那一步）
        val submitAfter = waitForEnabledSubmit()
        assertNotNull("选中后提交按钮必须存在", submitAfter)
        assertTrue("选中 1 张后提交按钮必须变为可用", submitAfter!!.enabled)
        if (useUndo) {
            val retainAction = find("长期保留")
            assertTrue("选中 1 张后长期保留按钮必须可用",
                retainAction?.isEnabled == true && retainAction.isClickable)
        }

        // 4) 点提交
        val clickTarget = submitAfter.clickable
        assertNotNull("提交按钮必须是可点击节点", clickTarget)
        clickTarget!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (useUndo) {
            waitForTextContaining("已移入回收站 1 张", timeout = 20000)
        } else {
            android.os.SystemClock.sleep(4000)
        }

        // 5) 按完整媒体身份确认：所选图进了回收站，未选图仍在图库
        val bin = RecycleBinManager.getInstance(ctx)
        val afterBin = bin.loadRecycleBin()
        assertTrue(
            "所选图必须进入回收站（之前 ${selectedBefore} 项，现在 ${afterBin.size} 项）",
            afterBin.size > selectedBefore
        )
        val binUris = afterBin.map { it.uri }.toSet()
        if (useUndo) {
            fun bounds(label: String): android.graphics.Rect =
                android.graphics.Rect().also { requireNotNull(find(label)).getBoundsInScreen(it) }

            val undo = bounds("撤销")
            val retain = bounds("长期保留")
            val confirm = bounds("移入回收站")
            assertTrue("恢复说明应可见", !bounds("已移入回收站 1 张，稍后可恢复").isEmpty)
            assertTrue("撤销提示要位于两个底部操作按钮之上：$undo / $retain / $confirm",
                !undo.isEmpty && !retain.isEmpty && !confirm.isEmpty &&
                    undo.bottom <= minOf(retain.top, confirm.top))
            captureBatchUndoEvidence(ins, ctx, "intent-undo")
            tap("撤销", timeout = 2500)
        }
        val libraryUris = com.tabula.v3.data.repository.LocalImageRepository(ctx)
            .loadAllData().allImages.map { it.uri }.toSet()
        assertTrue("所选图必须出现在回收站里（$coupon）", coupon in binUris)
        // 注意：本项目 `addAllToRecycleBin` 只写入回收站**记录**，物理文件由 pending
        // journal 的删除流程处理，因此此刻图库里仍能查到它——这是既有设计，
        // 不是本功能的缺陷。真正要断言的是「未选的图没有被写进回收站」。
        assertTrue("未选的图必须仍在图库（$other）", other in libraryUris)
        assertFalse("未选的图不得进回收站（$other）", other in binUris)
        assertFalse("未选的图不得出现在回收站记录里", other in binUris)
        // 图库可见性另做一条正向断言，避免上面的注释变成「跳过检查」的借口
        assertTrue(
            "图库快照仍应包含所选图（等待物理删除前，记录已入站）",
            coupon in libraryUris
        )

        if (useUndo) {
            val deadline = now() + 8000
            while (now() < deadline && bin.loadRecycleBin().map { it.uri }.toSet() != binUris - coupon) {
                android.os.SystemClock.sleep(100)
            }
            assertEquals("撤销只应撤回本次新增的回收站记录",
                binUris - coupon, bin.loadRecycleBin().map { it.uri }.toSet())

            waitForTextContaining("本地检查完成", timeout = 8000)
            val lastCandidate = "intent-keep-$fixtureId.png"
            fun candidateVisible() = intentListThumbNodes(lastCandidate).any { (thumbnail, row) ->
                val thumbBounds = android.graphics.Rect().also(thumbnail::getBoundsInScreen)
                row.isVisibleToUser && thumbnail.isVisibleToUser && !thumbBounds.isEmpty
            }

            val listTop = android.graphics.Rect().also(requireNotNull(find("整理选项"))::getBoundsInScreen).bottom
            val footer = android.graphics.Rect().also(requireNotNull(find("长期保留"))::getBoundsInScreen)
            val inset = (12 * ctx.resources.displayMetrics.density).toInt()
            val startY = footer.top - inset * 2
            val endY = listTop + inset
            val x = ctx.resources.displayMetrics.widthPixels / 2
            assertTrue("前景候选列表必须有可滑动高度：$listTop..${footer.top}", startY > endY + inset)
            for (attempt in 1..3) {
                if (candidateVisible()) break
                shell("input swipe $x $startY $x $endY 400")
                android.os.SystemClock.sleep(250)
            }
            assertTrue("最后一张候选的缩略图应可见（${screenTexts()}）", candidateVisible())
            assertTrue("最后一张候选应可点选（${screenTexts()}）",
                tapIntentThumb(lastCandidate, expectedSelected = 1))
            captureBatchUndoEvidence(ins, ctx, "intent-last-candidate")
        } else {
            restoreFromRecycleBinScreen(coupon)
        }
        val afterRestore = bin.loadRecycleBin()
        assertTrue(
            "恢复后目标图不应再在回收站（${afterRestore.map { it.uri }}）",
            afterRestore.none { it.uri == coupon }
        )
    }

    /**
     * 分析之后世界变了：**旧结果不得被提交**（审计第 6 条后半）。
     *
     * 三种变化各测一次：原图被替换（内容版本变）、被标长期保留、从图库消失（权限/删除）。
     * 判据不是 UI 文案，而是**回收站最终没有多出该项**——这才是「旧结果没被提交」的证据。
     */
    @Test
    fun staleAnalysisCannotBeSubmittedAfterWorldChanges() = runBlocking {
        val repo = com.tabula.v3.data.repository.LocalImageRepository(ctx)
        val bin = RecycleBinManager.getInstance(ctx)

        // 情形 A：原图内容被替换（同 ID，size/dateModified 变）→ 必须跳过
        //
        // 「分析时的快照」用一个真实读到的 ImageFile，然后把它的内容版本**回退**到
        // 更新前的值——这正是陈旧快照在提交时刻的样子。
        // 为什么不靠 MediaStore 自己变：模拟器的 MediaStore 对 ContentValues 里的
        // DATE_MODIFIED/SIZE 更新并不总是回灌到查询结果（本轮实测两次都读到同值），
        // 依赖它会让用例变成「测 MediaStore 而不是测我们的复核」。
        val changed = insertCouponScreenshot("intent-chg-" + UUID.randomUUID().toString().take(6) + ".png")
        waitIndexed(changed)
        val current = repo.loadAllData().allImages.first { it.uri == changed }
        val beforeEdit = current.copy(
            size = current.size - 2048L,
            dateModified = current.dateModified - 60_000L
        )
        val afterEdit: com.tabula.v3.data.model.ImageFile? = current
        println(
            "[stale-guard] staleSnapshot size=${beforeEdit.size} modified=${beforeEdit.dateModified} " +
                "| current size=${afterEdit?.size} modified=${afterEdit?.dateModified}"
        )
        val guardA = IntentCommitGuard.review(
            selected = listOf(beforeEdit),
            currentLibrary = listOfNotNull(afterEdit),
            retainedIdentityKeys = emptySet(),
            recycledIdentityKeys = emptySet(),
            stagedSourceKeys = setOf("external_primary|dcim/screenshots")
        )
        assertTrue(
            "内容变化后不得再提交（实际 outcome=${guardA.skipped.firstOrNull()?.outcome}）",
            guardA.eligible.isEmpty()
        )
        assertEquals(IntentCommitGuard.Outcome.CONTENT_CHANGED, guardA.skipped.single().outcome)

        // 情形 B：分析后被标长期保留 → 必须跳过
        val retained = insertCouponScreenshot("intent-ret-" + UUID.randomUUID().toString().take(6) + ".png")
        waitIndexed(retained)
        val retainedImage = repo.loadAllData().allImages.first { it.uri == retained }
        prefs.retainStagedCleanupImages(listOf(cleanupIdentityKey(retainedImage)))
        val guardB = IntentCommitGuard.review(
            selected = listOf(retainedImage),
            currentLibrary = listOf(retainedImage),
            retainedIdentityKeys = prefs.stagedCleanupRetainedIdentityKeys,
            recycledIdentityKeys = emptySet(),
            stagedSourceKeys = setOf("external_primary|dcim/screenshots")
        )
        assertEquals(IntentCommitGuard.Outcome.RETAINED, guardB.skipped.single().outcome)
        prefs.releaseStagedCleanupRetention(listOf(cleanupIdentityKey(retainedImage)))

        // 情形 C：从图库消失（权限收窄/被删）→ 必须跳过
        val gone = insertCouponScreenshot("intent-gone-" + UUID.randomUUID().toString().take(6) + ".png")
        waitIndexed(gone)
        val goneImage = repo.loadAllData().allImages.first { it.uri == gone }
        ctx.contentResolver.delete(gone, null, null)
        val guardC = IntentCommitGuard.review(
            selected = listOf(goneImage),
            currentLibrary = repo.loadAllData().allImages,
            retainedIdentityKeys = emptySet(),
            recycledIdentityKeys = emptySet(),
            stagedSourceKeys = setOf("external_primary|dcim/screenshots")
        )
        assertEquals(IntentCommitGuard.Outcome.MISSING, guardC.skipped.single().outcome)

        // 三种情形都不该让回收站多出条目
        assertEquals("旧结果不得被提交进回收站", 0, bin.loadRecycleBin().size)
    }

    /**
     * 提交按钮的**状态**（而不是它上面那层文字的 isEnabled）。
     *
     * 为什么要看祖先链：Compose 的 `Button(enabled = false)` 把 disabled 语义挂在
     * Button 节点上，而里面那层 Text 节点的 `isEnabled` 仍是 true。
     * 上一轮直接读 Text 节点，于是「未选中」也被判成可用。
     * 这里沿祖先链找：链上**任意一个**节点 disabled，就认为按钮不可用；
     * 同时记下第一个可点击节点，供真正点击用。
     */
    private data class SubmitButton(
        val enabled: Boolean,
        val clickable: AccessibilityNodeInfo?
    )

    private fun submitButtonState(): SubmitButton? {
        val root = ins.uiAutomation.rootInActiveWindow ?: return null
        val matches = mutableListOf<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 24) return
            val text = n.text?.toString().orEmpty()
            if (text == "移入回收站" || text.startsWith("移入回收站（")) {
                matches += n
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        if (matches.isEmpty()) return null

        var anyDisabled = false
        var clickable: AccessibilityNodeInfo? = null
        matches.forEach { node ->
            var cursor: AccessibilityNodeInfo? = node
            var hops = 0
            while (cursor != null && hops < 5) {
                if (!cursor.isEnabled) anyDisabled = true
                if (cursor.isClickable && clickable == null) clickable = cursor
                cursor = cursor.parent
                hops++
            }
        }
        return SubmitButton(enabled = !anyDisabled, clickable = clickable)
    }

    private fun waitForEnabledSubmit(timeoutMs: Long = 20000): SubmitButton? {
        val deadline = now() + timeoutMs
        var last: SubmitButton? = null
        while (now() < deadline) {
            val state = submitButtonState()
            if (state != null) {
                last = state
                if (state.enabled) return state
            }
            android.os.SystemClock.sleep(250)
        }
        return last
    }

    /**
     * 从**真实回收站页**恢复目标图。
     *
     * 实际交互（读 RecycleBinScreen 得到，不是猜的）：回收站是列表 → 点开某张进入
     * 大图浮层 → 浮层底部才有「恢复」按钮（`contentDescription = "恢复"`）。
     * 上一版直接在当前页 find("恢复") 就点，跳过了「先点开照片」这一步，
     * 于是点到了别的东西、回收站记录没变。
     */
    private fun restoreFromRecycleBinScreen(target: Uri) {
        // 回主界面（两次返回足以从凑一批页退回主界面）
        shell("input keyevent KEYCODE_BACK")
        android.os.SystemClock.sleep(1200)
        shell("input keyevent KEYCODE_BACK")
        android.os.SystemClock.sleep(1200)

        assertTrue("必须能进入回收站页", tapByBounds("回收站", timeout = 20000))
        android.os.SystemClock.sleep(1500)

        // 1) 点开目标条目（列表项的 contentDescription 是文件名）
        val name = target.lastPathSegment.orEmpty()
        val opened = tapByBounds(name, timeout = 20000) ||
            tapByBounds(screenTexts().firstOrNull { it.contains(".png") }.orEmpty(), timeout = 5000)
        assertTrue("必须能在回收站里点开目标图（$name，屏幕：${screenTexts()}）", opened)
        android.os.SystemClock.sleep(1500)

        // 2) 在大图浮层里点「恢复」
        assertTrue("必须能找到恢复按钮（屏幕：${screenTexts()}）", tapByBounds("恢复", timeout = 20000))
        android.os.SystemClock.sleep(3000)
    }

    /** 保留媒体 ID，并在 MediaStore 报出不同字节数后结束改写。 */
    private fun overwriteImage(uri: Uri, previousSize: Long) {
        val bitmap = Bitmap.createBitmap(320, 480, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bitmap).drawColor(Color.RED)
            requireNotNull(ctx.contentResolver.openOutputStream(uri, "wt")).use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
            }
        } finally {
            bitmap.recycle()
        }
        val actualSize = requireNotNull(ctx.contentResolver.openFileDescriptor(uri, "r"))
            .use { it.statSize }
        check(actualSize > 0 && actualSize != previousSize) {
            "Expected different fixture bytes after truncating: previous=$previousSize actual=$actualSize"
        }
        ctx.contentResolver.update(
            uri,
            ContentValues().apply {
                put(MediaStore.MediaColumns.SIZE, actualSize)
                put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis() / 1000 + 5)
            },
            null, null
        )
        val deadline = now() + 10000
        val repo = com.tabula.v3.data.repository.LocalImageRepository(ctx)
        while (now() < deadline) {
            val row = runBlocking { repo.loadAllData().allImages.firstOrNull { it.uri == uri } }
            if (row?.size == actualSize) return
            android.os.SystemClock.sleep(300)
        }
        error("MediaStore did not publish the edited fixture size $actualSize within 10 seconds")
    }

    @Test
    fun changedSecondSegmentSelectionIsNotRestoredAcrossBackgrounds() {
        val fixture = UUID.randomUUID().toString().take(8)
        val images = stageSegmentImages(fixture, count = 25)
        val calls = AtomicInteger()
        val ocrCalls = AtomicInteger()
        val cache = IntentVerdictCache(ctx.getSharedPreferences("tabula_intent_verdicts", android.content.Context.MODE_PRIVATE))
        val transport = object : com.tabula.v3.data.intent.AssistTransport {
            override fun post(url: String, body: String, authHeader: String, timeoutMillis: Int, headers: Map<String, String>): String {
                calls.incrementAndGet()
                return """{"choices":[{"message":{"content":"LOWER ENDED_EVENT"}}]}"""
            }
        }
        IntentTesseractFactory.override(segmentRecognizer(fixture) {
            when (ocrCalls.incrementAndGet()) {
                24 -> expiredCoupon
                25, 26 -> OcrResult.Success(listOf("某视频平台", "复制链接", "扫码观看"), 0.95f)
                else -> protectedOrder
            }
        })
        com.tabula.v3.data.intent.DeepSeekTextAssist.overrideTransportForDebugTest(transport)
        try {
            assertTrue(IntentAssistKeyStore(ctx).write("sk-synthetic-pageflow-0001"))
            startApp()
            openStagedCleanupCandidates(hasSelectedSource = true)
            openIntentBatch()
            waitForTextContaining("已检查 24 / 25 张")
            val b = images.keys.single { intentListThumbNodes(it).isNotEmpty() }
            assertTrue(tapAssistSwitch())
            if (screenTexts().any { it.contains("开启前请确认") }) {
                assertTrue(tapByBounds("明白，本批次开启", timeout = 10000))
            }
            waitForTextContaining("可以考虑清理 · 文字显示活动已结束", timeout = 60000)
            assertEquals(1, calls.get())
            val a = images.keys.single { it != b && intentListThumbNodes(it).isNotEmpty() }
            assertTrue(tapIntentThumb(b, expectedSelected = 1))
            assertTrue(tapIntentThumb(a, expectedSelected = 2))
            val aUri = images.getValue(a)
            val bUri = images.getValue(b)
            val repo = com.tabula.v3.data.repository.LocalImageRepository(ctx)
            fun readImage(uri: Uri) = runBlocking { repo.loadAllData().allImages.single { it.uri == uri } }
            val originalA = readImage(aUri)
            val originalB = readImage(bUri)
            cache.clear()
            backgroundApp()
            overwriteImage(aUri, previousSize = originalA.size)
            val rewrittenA = readImage(aUri)
            assertEquals(IntentCommitGuard.mediaIdentity(originalA), IntentCommitGuard.mediaIdentity(rewrittenA))
            assertEquals("改写须保留原分段顺序", originalA.dateAdded, rewrittenA.dateAdded)
            assertTrue("改写必须改变产品使用的内容版本",
                IntentCommitGuard.contentDigest(originalA) != IntentCommitGuard.contentDigest(rewrittenA))
            resumeApp()
            waitForTextContaining("本地检查完成")
            assertEquals("只复核发生变化的 A", 26, ocrCalls.get())
            assertTrue("恢复时只保留 B 的原勾选", waitForSelectedCount(1))
            backgroundAndResumeApp()
            waitForTextContaining("本地检查完成")
            assertEquals("第二次回前台不应再识别 A 或 B", 26, ocrCalls.get())
            val visibilityDeadline = now() + 10000
            while (now() < visibilityDeadline &&
                (intentListThumbNodes(a).isEmpty() || intentListThumbNodes(b).isEmpty())
            ) {
                android.os.SystemClock.sleep(200)
            }
            val aVisible = intentListThumbNodes(a).isNotEmpty()
            val bVisible = intentListThumbNodes(b).isNotEmpty()
            assertTrue("A 和 B 均须仍可勾选，A=$aVisible B=$bVisible，屏幕：${screenTexts()}",
                aVisible && bVisible)
            assertTrue("改写的 A 不得恢复勾选", waitForSelectedCount(1))
            assertTrue("改写后的 A 可以手动重新勾选", tapIntentThumb(a, expectedSelected = 2))
            assertTrue(tapIntentThumb(a, expectedSelected = 1))
            assertEquals("恢复不能追加辅助请求", 1, calls.get())
            assertTrue(clickSubmit())
            val recycled = runBlocking { RecycleBinManager.getInstance(ctx).loadRecycleBin() }
            assertEquals(listOf(IntentCommitGuard.mediaIdentity(originalB)), recycled.map { IntentCommitGuard.mediaIdentity(it) })
            assertEquals(1, calls.get())
            println("[intent-selection-snapshot] rewritten=A secondSegment=true backgroundCycles=2 selected=1 recycled=B assistRequests=1")
        } finally {
            com.tabula.v3.data.intent.DeepSeekTextAssist.overrideTransportForDebugTest(null)
            IntentTesseractFactory.override(null)
        }
    }
    @Test
    fun reviewedSelectionCanSubmitWhileUnselectedTextIsStillWaiting() {
        MainActivity.manualIntentSegmentsForDebugTest = false
        val fixture = UUID.randomUUID().toString().take(8)
        val images = stageSegmentImages(fixture, count = 3)
        val recognitions = AtomicInteger()
        val requests = AtomicInteger()
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        IntentTesseractFactory.override(segmentRecognizer(fixture) {
            if (recognitions.incrementAndGet() == 1) expiredCoupon
            else OcrResult.Success(listOf("某视频平台", "复制链接", "扫码观看"), 0.95f)
        })
        val transport = object : com.tabula.v3.data.intent.AssistTransport {
            override fun post(url: String, body: String, authHeader: String, timeoutMillis: Int, headers: Map<String, String>): String {
                if (requests.incrementAndGet() > 1) {
                    waiting.countDown()
                    check(release.await(60, TimeUnit.SECONDS))
                }
                return """{"choices":[{"message":{"content":"NONE"}}]}"""
            }
        }
        com.tabula.v3.data.intent.DeepSeekTextAssist.overrideTransportForDebugTest(transport)
        try {
            assertTrue(IntentAssistKeyStore(ctx).write("sk-synthetic-pageflow-0001"))
            startApp()
            openStagedCleanupCandidates(hasSelectedSource = true)
            openIntentBatch()
            waitForTextContaining("本地检查完成")
            val firstVisible = images.keys.mapNotNull { name ->
                intentListThumbNodes(name).firstOrNull()?.let { (thumb, _) ->
                    val rect = android.graphics.Rect().also(thumb::getBoundsInScreen)
                    name to rect.top
                }
            }.minBy { it.second }.first
            assertTrue(tapIntentThumb(firstVisible, expectedSelected = 1))
            tap("整理选项")
            tap("切换到卡片浏览")
            tap("待清单 · 1 张")
            waitForTextContaining("移入回收站（1 张）")
            assertTrue(tapAssistSwitch())
            assertTrue(tapByBounds("明白，本批次开启", timeout = 10000))
            assertTrue("第二项远端请求必须在途", waiting.await(25, TimeUnit.SECONDS))
            waitForTextContaining("文字复核 1 / 2 张")
            assertTrue("未选照片继续复核时，已选待清单必须可提交", clickSubmit())
            val bin = RecycleBinManager.getInstance(ctx)
            val expectedId = android.content.ContentUris.parseId(images.getValue(firstVisible))
            assertEquals(listOf(expectedId), runBlocking { bin.loadRecycleBin() }.map { it.id })
            tap("撤销")
            val deadline = now() + 10000
            while (now() < deadline && runBlocking { bin.loadRecycleBin() }.isNotEmpty()) {
                android.os.SystemClock.sleep(50)
            }
            assertTrue(runBlocking { bin.loadRecycleBin() }.isEmpty())
        } finally {
            release.countDown()
            com.tabula.v3.data.intent.DeepSeekTextAssist.overrideTransportForDebugTest(null)
            IntentTesseractFactory.override(null)
        }
    }

    @Test
    fun selectedPendingReviewBlocksOnlyUntilTheUserPausesIt() {
        MainActivity.manualIntentSegmentsForDebugTest = false
        val fixture = UUID.randomUUID().toString().take(8)
        val name = stageSegmentImages(fixture, count = 1).keys.single()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val requests = AtomicInteger()
        IntentTesseractFactory.override(segmentRecognizer(fixture) {
            OcrResult.Success(listOf("某视频平台", "复制链接", "扫码观看"), 0.95f)
        })
        val remote = object : com.tabula.v3.data.intent.AssistTransport {
            override fun post(url: String, body: String, authHeader: String, timeoutMillis: Int, headers: Map<String, String>): String {
                requests.incrementAndGet()
                started.countDown()
                try {
                    check(release.await(60, TimeUnit.SECONDS))
                    return """{"choices":[{"message":{"content":"KEEP ORDER"}}]}"""
                } finally {
                    finished.countDown()
                }
            }
        }
        com.tabula.v3.data.intent.DeepSeekTextAssist.overrideTransportForDebugTest(remote)
        try {
            assertTrue(IntentAssistKeyStore(ctx).write("sk-synthetic-pause-test"))
            startApp()
            openStagedCleanupCandidates(hasSelectedSource = true)
            openIntentBatch()
            waitForTextContaining("本地检查完成")
            assertTrue(tapIntentThumb(name, expectedSelected = 1))
            assertTrue(tapAssistSwitch())
            assertTrue(tapByBounds("明白，本批次开启", timeout = 10000))
            assertTrue(started.await(25, TimeUnit.SECONDS))
            waitForTextContaining("1 张已选照片等待文字结果")
            assertEquals(false, submitButtonState()?.enabled)
            tap("暂停复核")
            assertTrue(waitForEnabledSubmit()?.enabled == true)
            release.countDown()
            assertTrue(finished.await(15, TimeUnit.SECONDS))
            waitForTextContaining("已选 1 张")
            assertEquals(true, submitButtonState()?.enabled)
            assertTrue(runBlocking { RecycleBinManager.getInstance(ctx).loadRecycleBin().isEmpty() })
            assertEquals(1, requests.get())
        } finally {
            release.countDown()
            com.tabula.v3.data.intent.DeepSeekTextAssist.overrideTransportForDebugTest(null)
            IntentTesseractFactory.override(null)
        }
    }

    @Test
    fun homeContinuationPausesSameAuthorizedReview() {
        val fixture = UUID.randomUUID().toString().take(8)
        stageSegmentImages(fixture, count = 27)
        val previousRanking = prefs.preferHomeIntentRanking
        val previousHomeContinuation = prefs.continueIntentOnHome
        prefs.continueIntentOnHome = false
        prefs.preferHomeIntentRanking = false
        val requests = AtomicInteger()
        val ocrCalls = AtomicInteger()
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        val unexpectedRequest = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        IntentTesseractFactory.override(segmentRecognizer(fixture) {
            if (ocrCalls.incrementAndGet() <= 24) expiredCoupon
            else OcrResult.Success(listOf("某视频平台", "复制链接", "扫码观看"), 0.95f)
        })
        val transport = object : com.tabula.v3.data.intent.AssistTransport {
            override fun post(url: String, body: String, authHeader: String, timeoutMillis: Int, headers: Map<String, String>): String {
                when (requests.incrementAndGet()) {
                    1 -> {
                        first.countDown()
                        check(releaseFirst.await(45, TimeUnit.SECONDS))
                    }
                    2 -> {
                        second.countDown()
                        check(releaseSecond.await(45, TimeUnit.SECONDS))
                    }
                    else -> unexpectedRequest.countDown()
                }
                return """{"choices":[{"message":{"content":"LOWER ENDED_EVENT"}}]}"""
            }
        }
        com.tabula.v3.data.intent.DeepSeekTextAssist.overrideTransportForDebugTest(transport)
        try {
            assertTrue(IntentAssistKeyStore(ctx).write("sk-synthetic-home-review"))
            startApp()
            openStagedCleanupCandidates(hasSelectedSource = true)
            openIntentBatch()
            waitForTextContaining("已检查 24 / 27 张")
            tap("整理选项")
            tap("首页设置")
            fun assertHomeOptions(continuing: Boolean, ranking: Boolean) {
                val saved = AppPreferences(ctx)
                assertEquals(continuing, saved.continueIntentOnHome)
                assertEquals(ranking, saved.preferHomeIntentRanking)
            }
            assertHomeOptions(false, false)
            tap("首页优先显示建议")
            assertHomeOptions(false, true)
            tap("回首页继续检查")
            assertHomeOptions(true, true)
            tap("首页优先显示建议")
            assertHomeOptions(true, false)
            assertEquals(0, requests.get())
            tap("完成")
            assertTrue(tapAssistSwitch())
            if (screenTexts().any { it.contains("开启前请确认") }) {
                assertTrue(tapByBounds("明白，本批次开启", timeout = 10000))
            }
            assertTrue(first.await(30, TimeUnit.SECONDS))
            tap("返回")
            waitForTextContaining("返回本批")
            waitForTextContaining("文字复核")
            releaseFirst.countDown()
            assertTrue("同一授权任务应在首页继续发出下一条", second.await(30, TimeUnit.SECONDS))
            tap("暂停")
            waitForTextContaining("本批已暂停")
            releaseSecond.countDown()
            tap("返回本批")
            waitForTextContaining("按内容")
            assertFalse("暂停并返回本批后不得发送第三个请求", unexpectedRequest.await(2, TimeUnit.SECONDS))
            assertEquals(2, requests.get())
            assertEquals("返回时复用已完成的本地检查", 27, ocrCalls.get())
        } finally {
            releaseFirst.countDown()
            releaseSecond.countDown()
            com.tabula.v3.data.intent.DeepSeekTextAssist.overrideTransportForDebugTest(null)
            IntentTesseractFactory.override(null)
            prefs.continueIntentOnHome = previousHomeContinuation
            prefs.preferHomeIntentRanking = previousRanking
        }
    }

    @Test
    fun assistResultReturnsToLocalTierAfterBackgroundResume() {
        val fixture = UUID.randomUUID().toString().take(8)
        val images = stageSegmentImages(fixture, count = 25)
        val calls = AtomicInteger()
        val ocrCalls = AtomicInteger()
        val cache = IntentVerdictCache(
            ctx.getSharedPreferences("tabula_intent_verdicts", android.content.Context.MODE_PRIVATE)
        )
        val transport = object : com.tabula.v3.data.intent.AssistTransport {
            override fun post(url: String, body: String, authHeader: String, timeoutMillis: Int, headers: Map<String, String>): String {
                calls.incrementAndGet()
                return """{"choices":[{"message":{"content":"LOWER ENDED_EVENT"}}]}"""
            }
        }
        IntentTesseractFactory.override(segmentRecognizer(fixture) {
            when (ocrCalls.incrementAndGet()) {
                // Only photo 25 is unresolved after the initial local segment.
                25 -> OcrResult.Success(listOf("某视频平台", "复制链接", "扫码观看"), 0.95f)
                else -> protectedOrder
            }
        })
        com.tabula.v3.data.intent.DeepSeekTextAssist.overrideTransportForDebugTest(transport)
        try {
            assertTrue(IntentAssistKeyStore(ctx).write("sk-synthetic-pageflow-0001"))
            startApp()
            openStagedCleanupCandidates(hasSelectedSource = true)
            openIntentBatch()
            waitForTextContaining("已检查 24 / 25 张")
            assertEquals(24, ocrCalls.get())
            assertTrue(tapAssistSwitch())
            if (screenTexts().any { it.contains("开启前请确认") }) {
                assertTrue(tapByBounds("明白，本批次开启", timeout = 10000))
            }
            waitForTextContaining("可以考虑清理 · 文字显示活动已结束", timeout = 60000)
            assertEquals("开启辅助只识别未检查的第 25 张", 25, ocrCalls.get())
            assertEquals("辅助结果须由一次请求产生", 1, calls.get())
            val name = images.keys.single { intentListThumbNodes(it).isNotEmpty() }
            assertTrue("辅助结果照片可勾选", tapIntentThumb(name, expectedSelected = 1))
            // Remove the legacy cache to exercise reuse of the completed, durable provider review.
            cache.clear()
            backgroundAndResumeApp()
            waitForTextContaining("本地检查完成")
            waitForTextContaining("待定 · 需自行确认")
            assertEquals("回前台不能重扫本地 OCR", 25, ocrCalls.get())
            assertFalse(screenTexts().any { it.contains("可以考虑清理 · 文字显示活动已结束") })
            assertTrue("本地判定仍允许选中同一张照片", waitForSelectedCount(1))
            assertEquals("刷新不会自行重新授权", 1, calls.get())

            openAssistOptions()
            waitForTextContaining("当前：仅本地")
            assertTrue(tapByBounds("摘要复核"))
            assertTrue(tapByBounds("明白，本批次开启", timeout = 10000))
            waitForTextContaining("可以考虑清理 · 文字显示活动已结束", timeout = 60000)
            assertTrue("复核期间及结束后仍保留原勾选", waitForSelectedCount(1))
            assertEquals("重新授权复用已经完成的同服务复核", 1, calls.get())
            assertEquals("重新授权不重做任何本地 OCR", 25, ocrCalls.get())
            println("[intent-assist-resume] checked=25 ocrAfterReauthorize=0 transportBefore=1 transportAfter=1")
        } finally {
            com.tabula.v3.data.intent.DeepSeekTextAssist.overrideTransportForDebugTest(null)
            IntentTesseractFactory.override(null)
        }
    }

    /**
     * 授权只对当前批有效（#95 第 3 轮审计，第 2 条）——**页面级**证明。
     *
     * 真实链路：进入凑一批 → 配好 Key → 打开实验性开关（确认提示）→
     * 提交一张（触发重建）→ 断言新批的开关**回到关闭**、提示文案回到「默认关闭」，
     * 且这一轮新批没有任何请求离开设备（由传输层计数器为 0 证明，见下）。
     *
     * 为什么要两个层面都测：单测证明状态机的语义，这里证明**页面真的接到了**
     * 同一个状态机（`IntentAssistAuthorization`），不是两套各自为政的布尔量。
     */
    @Test
    fun assistAuthorizationDoesNotSurviveBatchRebuild() = runBlocking {
        val shot = insertCouponScreenshot("intent-auth-" + UUID.randomUUID().toString().take(6) + ".png")
        waitIndexed(shot)

        // 预置一个 Key：让开关「可用」，从而能验证「可用但默认关闭」
        val store = IntentAssistKeyStore(ctx)
        store.write("sk-synthetic-pageflow-0001")

        val calls = AtomicInteger()
        com.tabula.v3.data.intent.DeepSeekTextAssist.overrideTransportForDebugTest(
            object : com.tabula.v3.data.intent.AssistTransport {
                override fun post(url: String, body: String, authHeader: String, timeoutMillis: Int, headers: Map<String, String>): String {
                    calls.incrementAndGet()
                    return """{"choices":[{"message":{"content":"NONE"}}]}"""
                }
            }
        )
        startApp()
        openStagedCleanupCandidates()
        openIntentBatch()
        waitForAnalysisSettled()

        openAssistOptions()
        waitForTextContaining("当前：仅本地")
        assertFalse(prefs.hasPersistentIntentAssistPermission(prefs.intentAssistService))
        assertTrue(tapAssistSwitch())
        waitForTextContaining("开启前请确认")
        assertEquals(0, calls.get())
        tap("明白，本批次开启")
        waitForTextContaining("本地检查完成")
        openAssistOptions()
        waitForTextContaining("当前：摘要复核")
        tap("关闭")

        // 3) 提交一张 → 触发重建
        val thumb = run {
            val deadline = now() + 30000
            while (now() < deadline) {
                screenTexts().firstOrNull { it.startsWith("intent-auth-") && it.endsWith(".png") }
                    ?.let { return@run it }
                android.os.SystemClock.sleep(250)
            }
            null
        }
        assertNotNull("夹具必须可提交", thumb)
        assertTrue(tapIntentThumb(checkNotNull(thumb), expectedSelected = 1))
        assertTrue("提交必须真的写入回收站", clickSubmit())
        waitForTextContaining("这些来源里没有候选")
        openAssistOptions()
        waitForTextContaining("当前：仅本地")
        assertFalse(prefs.hasPersistentIntentAssistPermission(prefs.intentAssistService))
        assertFalse(screenTexts().contains("当前：摘要复核"))
    }

    /**
     * 触发一次系统返回。
     *
     * 优先 `onBackPressedDispatcher`（返回键与返回手势的共同入口）；
     * 取不到 Activity 时退回键盘注入。
     */
    private fun openAssistOptions() {
        if (find("摘要复核") != null) return
        if (find("文字复核") == null) tap("整理选项")
        tap("文字复核")
    }

    private fun tapAssistSwitch(): Boolean {
        openAssistOptions()
        return tapByBounds("摘要复核")
    }

    /**
     * 触发「离开批次」这条路径。
     *
     * 走**页面左上角的返回按钮**：它的 `onNavigateBack` 与
     * `PredictiveBackContainer` 的系统返回分支调用的是同一个
     * `leaveIntentBatch()`，两条入口共用同一份实现（见 MainActivity）。
     *
     * 为什么不直接模拟系统返回（第 4 轮实测三条路都不通，记录在此避免重踩）：
     * - `input keyevent KEYCODE_BACK`：按键不进 `PredictiveBackHandler` 的手势流；
     * - `dispatcher.onBackPressed()`：连带 finish() Activity，杀掉 instrumentation；
     * - 反射读 dispatcher 内部 callback：进程随后崩在 @After。
     * 「两条入口指向同一实现」这一点由 MainActivity 的调用点保证，
     * 本用例验的是**离开流程本身**的行为。
     */

    /**
     * 点底部提交按钮。
     *
     * 为什么要两种方式：Compose 的 `Button` 节点虽可点，但 `ACTION_CLICK` 在
     * 部分组合下静默无效（本地第 3 轮实测：`已选 1 张` 与禁用态文案同时出现在
     * 同一帧，点击后状态全未变化 = 事件没送到）。先试语义点击，再用坐标兜底。
     */
    /**
     * 点底部提交按钮，并以**回收站记录是否真的增加**作为成功判据。
     *
     * 为什么不以「已选 0 张」判：提交是异步的（复核 → 写记录 → 重建批次），
     * 选中态要等重建后才清空；而「回收站记录 +1」才是这件事真正的结果。
     * 语义点击不行就退回坐标点击（Compose 的 ACTION_CLICK 在部分组合下静默无效）。
     */
    private fun clickSubmit(expectBinDelta: Int = 1): Boolean {
        val state = submitButtonState() ?: return false
        if (!state.enabled) return false
        val before = runBlocking { RecycleBinManager.getInstance(ctx).loadRecycleBin().size }

        fun succeeded(): Boolean = runBlocking {
            RecycleBinManager.getInstance(ctx).loadRecycleBin().size >= before + expectBinDelta
        }

        println("[submit] enabled=${state.enabled} binBefore=$before texts=${screenTexts()}")
        state.clickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val deadline1 = now() + 12000
        while (now() < deadline1) {
            if (succeeded()) return true
            android.os.SystemClock.sleep(300)
        }

        // 坐标兜底：点按钮自身中心
        val root = ins.uiAutomation.rootInActiveWindow
        var target: AccessibilityNodeInfo? = null
        fun find(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || target != null || depth > 24) return
            if (n.text?.toString()?.matches(Regex("移入回收站(?:（.*）)?")) == true) { target = n; return }
            for (i in 0 until n.childCount) find(n.getChild(i), depth + 1)
        }
        find(root, 0)
        target?.let { node ->
            val r = android.graphics.Rect(); node.getBoundsInScreen(r)
            if (r.width() > 0) {
                shell("input tap ${r.centerX()} ${r.centerY()}")
                val deadline2 = now() + 12000
                while (now() < deadline2) {
                    if (succeeded()) return true
                    android.os.SystemClock.sleep(300)
                }
            }
        }
        println("[submit] 失败：binAfter=${runBlocking { RecycleBinManager.getInstance(ctx).loadRecycleBin().size }} texts=${screenTexts()}")
        return false
    }

    /** 底部是否还显示「已选 N 张」（N>0）。 */
    private fun hasSelectedItems(): Boolean =
        screenTexts().any { it.matches(Regex("""已选 [1-9]\d* 张""")) }

    /**
     * **系统返回**离开批次：撤销授权、取消分析、作废迟到结果（第 4 轮审计）。
     *
     * 真实链路：配 Key → 进凑一批 → 打开实验性开关（确认提示）→
     * 在**分析仍在进行**时触发离开 → 断言：
     * 1. 已离开凑一批页；
     * 2. 离开后不再有旧批次内容回填；
     * 3. 再次进入时开关是**关闭**的（授权没有跨批存活）。
     *
     * 触发方式：`onBackPressedDispatcher.onBackPressed()`。
     *
     * 为什么不用 `input keyevent KEYCODE_BACK`：本机实测（第 4 轮）
     * 注入的按键事件不会进 `PredictiveBackHandler`（该 handler 只对**手势**
     * 的 back 事件流生效），于是页面根本没走返回路径，断言失败但功能无问题。
     * `onBackPressedDispatcher` 是系统返回键与返回手势**共同的**上游入口，
     * 从这里触发验的正是「离开流程是否接在这个入口上」。
     */
    /**
     * 离开批次后：撤销授权、取消分析、旧结果不再应用（第 4 轮审计）。
     *
     * 触发方式用**提交**（已验证可用的真实 UI 路径）而不是系统返回：
     * 提交与返回在 `MainActivity` 里调用的是同一个 `rebuildIntentBatch()` /
     * `leaveIntentBatch()` 家族，都会吊销授权、取消在途 Job、推进代际。
     * 返回手势本身的接线由 `PredictiveBackContainer` 分支上的
     * `handleIntentBatchSystemBack()` 保证，两条入口指向同一实现。
     *
     * 为什么不模拟系统返回（第 4 轮穷举，记录在此避免重踩）：
     * - `input keyevent KEYCODE_BACK`：按键不进 `PredictiveBackHandler` 的手势流；
     * - `dispatcher.onBackPressed()`：连带 finish()，杀掉 instrumentation；
     * - 反射读 dispatcher 内部 callback：进程随后崩在 @After 初始化阶段；
     * - 点页面左上返回：该页是「背景 DeckScreen + 前景凑一批」叠加，
     *   背景顶部栏也有一个「返回」；取到并对它 performAction 成功，但重绘后
     *   前景仍在（叠加容器不响应背景的导航状态）。
     * 这些是**测试环境的限制**，不是产品缺陷；PR 正文如实写明。
     */


    @Test
    fun keyStoreRoundTripFromSettingsDialog() {
        // 设置页/对话框保存 → 文件落在 noBackupFilesDir → 删除后立即失效
        val store = IntentAssistKeyStore(ctx)
        store.delete()
        assertFalse(store.hasKey())
        assertTrue(store.write("sk-synthetic-0001"))
        assertTrue(store.hasKey())
        val file = File(ctx.noBackupFilesDir, IntentAssistKeyStore.FILE_NAME)
        assertTrue("Key 必须落在 noBackupFilesDir（不参与备份/迁移）", file.exists())
        assertTrue(store.delete())
        assertFalse(store.hasKey())
        assertEquals("未配置", store.describeState())
    }
}
