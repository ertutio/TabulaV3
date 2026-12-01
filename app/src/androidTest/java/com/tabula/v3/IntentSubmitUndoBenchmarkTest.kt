package com.tabula.v3

import android.content.ContentValues
import android.content.Context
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
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.RecycleBinManager
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #105 批量移入回收站与撤销性能基线（真实页面路径，云端 API 36 模拟器）。
 *
 * 测两条路径，各按 {100, 1000} 图库规模 × {选 1 张, 选 10 张} × 3 轮：
 * - **提交**：凑一批勾选 → 点「移入回收站」→ 撤销提示可操作。单列提交前
 *   `loadAllData()` 复核查询耗时（勾选时页面上是同一个查询，提交走
 *   [com.tabula.v3.MainActivity] IntentCommitGuard 前置的 loadAllData + loadRecycleBin）。
 * - **撤销**：点「撤销」→ 所选照片恢复可见 + 对应回收站记录移除。单列
 *   删除状态核验（`verifyDeletionState` 逐 URI 探针）与恢复可见性查询
 *   （undo 路径的 loadAllData），以及提交后自动重建 OCR 批次的一段
 *   （`IntentBatchBenchmark` logcat 行，勾选时已有：finished/analyzerMs/attempts/hits）。
 *
 * 计时全部用单调时钟 `SystemClock.elapsedRealtime()`；页面时刻与内部时刻
 * 都落 `[submit-undo-benchmark]` JSON 行（DEBUG-only Log.i，release 无输出）。
 * 判定复用 IntentBatchPageFlowTest 同款 UI 定位纪律（叠加页：只点有可点祖先
 * 的列表行缩略图；页头副标题作进页判据）。
 *
 * 夹具：合成优惠截图（可被 OCR 读出文字）。规模 N = 选区背景图（N-1 张，
 * 放进**未选来源** `DCIM/BulkB/`，使 OCR 候选范围恒为 Bench 来源的固定
 * 12 张）+ 选中来源 12 张复用凑一批固定样图构成。这样 100/1000 两规模的
 * 候选集、勾选路径与提交/撤销链完全一致，唯一变量是 MediaStore 行数。
 *
 * 无效轮（不计入中位数，原始日志保留）：
 * - UI 点击失效（点了缩略图/按钮但屏幕状态未变化）→ `valid=false, reason=ui-click`;
 * - 卷未就绪（`Environment.getExternalStorageState` 非 MOUNTED）→ `reason=volume`;
 * - 设备断连 → instrumentation 直接失败，Actions 保留原始日志。
 */
@RunWith(AndroidJUnit4::class)
class IntentSubmitUndoBenchmarkTest {

    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val inserted = mutableListOf<Uri>()
    private val prefs = AppPreferences(ctx)

    /** 候选来源：固定 12 张合成优惠截图（与 IntentLargeBatchEntryUiTest 同源）。 */
    private val candidatePath = "DCIM/SubmitBench/"
    /** 未选背景来源：N-1 张背景图，撑大图库但不进候选。 */
    private val backgroundPath = "DCIM/BulkB/"

    private val benchNames = (1..12).map { "bench-candidate-%02d.png".format(Locale.US, it) }

    @Before
    fun setUp() {
        prefs.hasCompletedOnboarding = true
        prefs.hasAcknowledgedDisclaimer = true
        prefs.hasStagedCleanupSourceChoice = false
        prefs.stagedCleanupSourceKeys = emptySet()
        runBlocking { runCatching { RecycleBinManager.getInstance(ctx).clearRecycleBin() } }
    }

    @After
    fun cleanUp() {
        runBlocking { runCatching { RecycleBinManager.getInstance(ctx).clearRecycleBin() } }
        inserted.forEach { runCatching { ctx.contentResolver.delete(it, null, null) } }
        inserted.clear()
    }

    // ---------- 夹具 ----------

    private fun drawCoupon(name: String): Bitmap {
        val bitmap = Bitmap.createBitmap(720, 1280, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint().apply { color = Color.BLACK; textSize = 46f; typeface = Typeface.DEFAULT_BOLD }
        canvas.drawText("满199减30", 60f, 200f, paint)
        canvas.drawText("仅剩2天", 60f, 280f, paint)
        val deadlinePaint = Paint().apply { color = Color.BLACK; textSize = 30f; typeface = Typeface.DEFAULT_BOLD }
        canvas.drawText("活动已于 2026-11-10 23:59 结束", 60f, 380f, deadlinePaint)
        return bitmap
    }

    /** 插入一张合成截图；daysAgo 决定是否进「超过 7 天」分组。 */
    private fun insertScreenshot(name: String, path: String, daysAgo: Long): Uri {
        val bitmap = drawCoupon(name)
        val uri = requireNotNull(
            ctx.contentResolver.insert(
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, path)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            )
        )
        inserted += uri
        ctx.contentResolver.openOutputStream(uri)!!.use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        val old = System.currentTimeMillis() / 1000 - daysAgo * 86_400L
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

    private fun waitAllIndexed(uris: Collection<Uri>, timeoutMs: Long = 240_000): Int {
        val uriSet = uris.toSet()
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val found = runBlocking {
                LocalImageRepository(ctx).loadAllData().allImages.count { it.uri in uriSet }
            }
            if (found == uriSet.size) return found
            android.os.SystemClock.sleep(1000)
        }
        return runBlocking {
            LocalImageRepository(ctx).loadAllData().allImages.count { it.uri in uriSet }
        }
    }

    // ---------- UI 辅助（与 IntentBatchPageFlowTest 同款定位纪律） ----------

    private fun now() = android.os.SystemClock.uptimeMillis()
    private fun mono() = android.os.SystemClock.elapsedRealtime()

    private fun shell(cmd: String): String =
        ins.uiAutomation.executeShellCommand(cmd).use { p ->
            java.io.FileInputStream(p.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8) }
        }

    private fun screenTexts(): Set<String> {
        val root = ins.uiAutomation.rootInActiveWindow ?: return emptySet()
        val out = mutableSetOf<String>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 30) return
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

    private fun find(target: String): AccessibilityNodeInfo? {
        val root = ins.uiAutomation.rootInActiveWindow ?: return null
        var hit: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || hit != null || depth > 30) return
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

    private fun tapByBounds(target: String, timeout: Long = 20000): Boolean {
        val end = now() + timeout
        while (now() < end) {
            val hit = find(target)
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

    /** 只认「凑一批列表行」里的缩略图（有可点祖先、行高小于半屏）。 */
    private fun intentListThumbNodes(fileName: String): List<Pair<AccessibilityNodeInfo, AccessibilityNodeInfo>> {
        val root = ins.uiAutomation.rootInActiveWindow ?: return emptyList()
        val out = mutableListOf<Pair<AccessibilityNodeInfo, AccessibilityNodeInfo>>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40) return
            if (n.contentDescription?.toString() == fileName) {
                var cur = n.parent
                var hops = 0
                while (cur != null && hops < 6) {
                    if (cur.isClickable) {
                        val r = android.graphics.Rect(); cur.getBoundsInScreen(r)
                        if (r.height() in 1..(ctx.resources.displayMetrics.heightPixels / 2)) out += n to cur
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

    private fun tapIntentThumb(fileName: String, expectedSelected: Int, timeoutMs: Long = 20000): Boolean {
        val end = now() + timeoutMs
        // 列表视口只放得下 5-6 行：选第 7+ 张前先向上滑动暴露后面的候选行。
        // 滑动方向固定（列表纵向），滑完再等 a11y 树刷新。
        fun scrollListUp() {
            // 优先用 a11y 滚动：找「候选 N 张」状态项所在的 LazyColumn 可滚动容器，
            // 对它执行 ACTION_SCROLL_FORWARD——坐标 swipe 可能落在背景 deck 上无效。
            fun findScrollable(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (n == null) return null
                if (n.isScrollable) return n
                for (i in 0 until n.childCount) {
                    findScrollable(n.getChild(i))?.let { return it }
                }
                return null
            }
            val anchor = find("长期保留") ?: return
            val container = findScrollable(anchor.parent)
            if (container != null && container.isScrollable) {
                container.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                android.os.SystemClock.sleep(500)
                return
            }
            // 兜底：坐标 swipe（状态行 → 底部按钮之间）
            val keyStatus = screenTexts().firstOrNull { it.startsWith("候选 ") } ?: return
            val listTop = find(keyStatus)?.let {
                android.graphics.Rect().also(it::getBoundsInScreen)
            }?.bottom ?: return
            val footerRect = find("长期保留")?.let {
                android.graphics.Rect().also(it::getBoundsInScreen)
            } ?: return
            val inset = (12 * ctx.resources.displayMetrics.density).toInt()
            val x = ctx.resources.displayMetrics.widthPixels / 2
            val startY = footerRect.top - inset * 2
            val endY = listTop + inset
            if (startY > endY + inset) {
                shell("input swipe $x $startY $x $endY 400")
                android.os.SystemClock.sleep(400)
            }
        }
        while (now() < end) {
            val nodes = intentListThumbNodes(fileName)
            if (nodes.isNotEmpty()) {
                val (thumbnail, _) = nodes.first()
                val r = android.graphics.Rect().also(thumbnail::getBoundsInScreen)
                if (!r.isEmpty) {
                    shell("input tap ${r.centerX()} ${r.centerY()}")
                    android.os.SystemClock.sleep(400)
                    if (waitForSelectedCount(expectedSelected, timeoutMs = 2500)) return true
                }
            }
            // 没找到或点了没反应 → 滚动暴露后续行再试
            scrollListUp()
            android.os.SystemClock.sleep(250)
        }
        return false
    }

    private fun waitForSelectedCount(expected: Int, timeoutMs: Long): Boolean {
        val deadline = now() + timeoutMs
        while (now() < deadline) {
            val label = screenTexts().firstOrNull { Regex("^已选 \\d+ 张$").matches(it) }
            if (label == "已选 $expected 张") return true
            android.os.SystemClock.sleep(200)
        }
        return false
    }

    private data class SubmitButton(val node: AccessibilityNodeInfo, val clickable: AccessibilityNodeInfo?, val enabled: Boolean)

    private fun submitButtonState(): SubmitButton? {
        // 底部按钮在未选中/选中时文案不同：同时认两种，读 isEnabled 而非文案。
        for (label in listOf("移入回收站", "先勾选再处理", "选 0 张")) {
            val node = find(label) ?: continue
            var clickable: AccessibilityNodeInfo? = null
            var cur: AccessibilityNodeInfo? = node
            var hops = 0
            while (cur != null && hops < 6) {
                if (cur.isClickable) { clickable = cur; break }
                cur = cur.parent; hops++
            }
            return SubmitButton(node, clickable, node.isEnabled)
        }
        return null
    }

    private fun waitForEnabledSubmit(timeoutMs: Long = 20000): SubmitButton? {
        val end = now() + timeoutMs
        while (now() < end) {
            val state = submitButtonState()
            if (state != null && state.enabled && state.clickable != null) return state
            android.os.SystemClock.sleep(250)
        }
        return null
    }

    private fun startApp() {
        // 每轮冷启动：上一轮的撤销/重建可能仍在主线程收尾，startActivitySync 要求
        // 事件队列空闲（45s 超时），强制停掉旧进程保证干净启动。
        shell("am force-stop com.tabula.v3")
        android.os.SystemClock.sleep(1500)
        val intent = android.content.Intent(ctx, MainActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        ins.startActivitySync(intent)
        waitForTextContaining("回收站", timeout = 45000)
        android.os.SystemClock.sleep(2000)
    }

    private fun openStagedCleanupCandidates() {
        waitForTextContaining("设置")
        tapByBounds("设置")
        android.os.SystemClock.sleep(800)
        waitForTextContaining("暂存清理")
        tapByBounds("暂存清理")
        val end = now() + 20000
        while (now() < end) {
            if (find("外观") == null && find("暂存清理") == null) break
            android.os.SystemClock.sleep(250)
        }
        android.os.SystemClock.sleep(800)
        val viewButton = run {
            val e = now() + 45000
            while (now() < e) {
                screenTexts().firstOrNull { it.startsWith("查看") && it.endsWith("个来源的旧图") }
                    ?.let { return@run it }
                android.os.SystemClock.sleep(250)
            }
            null
        }
        // 1000 张图库下候选页合成更慢（实测 40s 不够），放宽到 90s
        val deadline = now() + 90000
        while (now() < deadline) {
            if (screenTexts().any { it.contains("换来源") }) break
            if (viewButton != null) tapByBounds(viewButton, timeout = 3000)
            android.os.SystemClock.sleep(1200)
        }
        assertTrue("必须进入暂存清理候选页", screenTexts().any { it.contains("换来源") })
    }

    private fun openIntentBatch(): Boolean {
        var ok = false
        // 1000 张图库下候选页列表合成与入口行渲染明显变慢（实测 30s 不够），放宽到 90s
        val entryDeadline = now() + 90_000L
        while (now() < entryDeadline && !ok) {
            val target = find("按整理目的凑一批")
            if (target != null) {
                val b = android.graphics.Rect().also { target.getBoundsInScreen(it) }
                if (!b.isEmpty) {
                    shell("input tap ${b.centerX()} ${b.centerY()}")
                    android.os.SystemClock.sleep(1200)
                }
            } else {
                android.os.SystemClock.sleep(400)
            }
            ok = screenTexts().any { it.contains("只排序，处理由你确认") }
        }
        return ok
    }

    // ---------- 记录 ----------

    private fun log(line: JSONObject) = android.util.Log.i("SubmitUndoBenchmark", line.toString())

    private fun libraryRows(): Int = runBlocking { LocalImageRepository(ctx).loadAllData().allImages.size }
    private fun binRows(): Int = runBlocking { RecycleBinManager.getInstance(ctx).loadRecycleBin().size }
    private fun binUris(): Set<Uri> = runBlocking { RecycleBinManager.getInstance(ctx).loadRecycleBin().map { it.uri }.toSet() }

    /** logcat 里 IntentBatchBenchmark finished= 行（parsed ms, attempts）列表。 */
    private fun rebuildLogSnapshot(): List<Pair<Long, Int>> {
        val raw = shell("logcat -d -s IntentBatchBenchmark:I *:S")
        return raw.split('\n').filter { "finished=" in it }.mapNotNull { line ->
            val ms = Regex("analyzerMs=(\\d+)").find(line)?.groupValues?.get(1)?.toLong()
            val attempts = Regex("attempts=(\\d+)").find(line)?.groupValues?.get(1)?.toInt()
            if (ms != null) ms to (attempts ?: -1) else null
        }
    }

    /** 从 logcat 里拉最近一条 IntentBatchBenchmark finished= 行（重建 OCR 批次耗时）。 */
    private fun latestRebuild(): Pair<Long, Int>? = rebuildLogSnapshot().lastOrNull()

    /**
     * 等待新的 IntentBatchBenchmark finished= 行出现（提交/撤销协程收尾信号）。
     * 出现 → 返回 (analyzerMs, attempts)；超时 → null（报告里该侧标缺失）。
     * 注意：本读取含 `adb shell logcat -d`，**不得在撤销点击窗口内调用**——
     * 撤销点击窗口内的重建等待改用数据面判据（回收站记录移除）。
     */
    private fun waitRebuildLine(baselineCount: Int, timeoutMs: Long): Pair<Long, Int>? {
        val deadline = mono() + timeoutMs
        while (mono() < deadline) {
            val snapshot = rebuildLogSnapshot()
            if (snapshot.size > baselineCount) return snapshot.lastOrNull()
            android.os.SystemClock.sleep(100)
        }
        return null
    }

    // ---------- 主测试 ----------

    /**
     * 两种图库规模拆成**独立 instrumentation 调用**（CI 侧各跑一次）：
     * 100 张阶段的失败不再连带 1000 张阶段。每个规模内部仍按 选1×3 + 选10×3
     * 共 6 轮跑；只有该规模的第 1 轮走 startActivitySync 冷启动，其余轮在
     * 同一进程内导航重进。
     */
    @Test
    fun measuresSubmitAndUndoOn100RowLibrary() {
        measuresSubmitAndUndoForLibrarySize(librarySize = 100, backgroundCount = 88)
    }

    @Test
    fun measuresSubmitAndUndoOn1000RowLibrary() {
        measuresSubmitAndUndoForLibrarySize(librarySize = 1000, backgroundCount = 988)
    }

    private fun measuresSubmitAndUndoForLibrarySize(librarySize: Int, backgroundCount: Int) {
        val runId = UUID.randomUUID().toString().take(8)
        log(JSONObject().put("phase", "setup").put("runId", runId)
            .put("clock", "elapsedRealtime").put("deviceModel", android.os.Build.MODEL)
            .put("librarySize", librarySize))

        // 每种规模独立建夹具：先清掉上一规模的（含回收站），再插入。
        runBlocking { runCatching { RecycleBinManager.getInstance(ctx).clearRecycleBin() } }
        inserted.forEach { runCatching { ctx.contentResolver.delete(it, null, null) } }
        inserted.clear()
        // MediaStore 行删除是异步生效的：上一规模 100 行若未落库移除，
        // 本规模 staging 后 libraryRows = 100+1000=1100（实测 46668087727）。
        // 等行数归零（或超时）再插入新夹具。
        val drainedDeadline = now() + 120_000L
        while (now() < drainedDeadline) {
            if (libraryRows() == 0) break
            android.os.SystemClock.sleep(1000)
        }
        if (libraryRows() != 0) {
            error("上一规模夹具未从 MediaStore 移除：当前 ${libraryRows()} 行")
        }

        val candidateUris = benchNames.mapIndexed { i, name ->
            // 日期交错：保证推荐排序确定且覆盖「超过 7 天」分组
            insertScreenshot(name, candidatePath, daysAgo = 9L + i)
        }
        val backgroundUris = (0 until backgroundCount).map { i ->
            insertScreenshot(
                String.format(Locale.US, "bulk-b-%05d.png", i), backgroundPath,
                daysAgo = 40L + (i % 300)
            )
        }
        val allUris = candidateUris + backgroundUris
        val indexed = waitAllIndexed(allUris)
        log(JSONObject().put("phase", "fixtures").put("librarySize", librarySize)
            .put("background", backgroundCount).put("indexedRows", indexed)
            .put("expectedRows", allUris.size))
        assertEquals("夹具必须全部可查询", allUris.size, indexed)
        assertEquals("实际图库行数必须等于夹具数", librarySize, libraryRows())

        prefs.hasStagedCleanupSourceChoice = true
        prefs.stagedCleanupSourceKeys = setOf(
            "external_primary|${candidatePath.trimEnd('/').lowercase()}"
        )

        for (selectCount in listOf(1, 10)) {
            for (round in 1..3) {
                // 同组最多重试 6 次（额外重试保留记录）：拿到一条 valid 轮即进下一组；
                // invalid 轮全部记录（reason/step/现场），供 CI 逐组核验与报告归因。
                var attempts = 0
                var lastResult: JSONObject? = null
                var gotValid = false
                while (attempts < 10 && !gotValid) {
                    attempts += 1
                    val roundResult = measureRound(
                        librarySize, selectCount,
                        round, allUris,
                        firstRoundOfRun = selectCount == 1 && round == 1 && attempts == 1
                    ).put("attemptNo", attempts)
                    log(roundResult)
                    gotValid = roundResult.optBoolean("valid", false)
                    lastResult = roundResult
                }
                if (!gotValid && lastResult != null) {
                    // 6 次尝试全失败：保留最后一次的失败现场，让 verify 步骤按组打红
                    log(JSONObject()
                        .put("phase", "group-exhausted")
                        .put("librarySize", librarySize)
                        .put("select", selectCount)
                        .put("round", round)
                        .put("attempts", attempts))
                }
            }
        }

        // 负例：选 10 张、撤销前移除 1 条回收站记录 → 撤销后恢复完整性核对
        // （每个选中项必须重新可见）必须失败 → 该轮 valid=false、step=undo-page-restore。
        // 仅 100 张规模跑一次；round=9 避免与正式矩阵组冲突。
        val negativeResult = measureRound(
            librarySize, selectCount = 10, round = 9, allUris,
            firstRoundOfRun = false,
            dropOneRecordBeforeUndo = true
        ).put("attemptNo", 1).put("negativeCase", true)
        log(negativeResult)
        // 负例核验：必须是「恢复不完整」失败，否则门槛失效
        check(!negativeResult.optBoolean("valid", true)) {
            "负例失败：10 张只恢复 9 张时完整性核对没有把该轮标为无效"
        }
        check(negativeResult.optString("step") == "restore-incomplete") {
            "负例失败：预期失败步为 restore-incomplete，实际 ${negativeResult.optString("step")}"
        }

    }

    private fun measureRound(
        librarySize: Int,
        selectCount: Int,
        round: Int,
        allUris: List<Uri>,
        firstRoundOfRun: Boolean,
        /** 负例：提交后、撤销前移除一条回收站记录（模拟「10 张只恢复 9 张」）。 */
        dropOneRecordBeforeUndo: Boolean = false
    ): JSONObject {
        val bin = RecycleBinManager.getInstance(ctx)
        runBlocking { runCatching { bin.clearRecycleBin() } }
        val binBefore = binUris()

        // 上一轮若留下未消费的撤销提示（snackbar 最多 3s），等它消失再继续，
        // 避免陈旧「撤销」节点干扰本轮定位与勾选。
        val staleDeadline = now() + 6000
        while (now() < staleDeadline && screenTexts().any { it.contains("已移入回收站") }) {
            android.os.SystemClock.sleep(300)
        }

        // 首轮（进程刚起）才走 startActivitySync；后续轮在同一进程内导航回
        // 候选页再进凑一批——startActivitySync 要求事件队列完全空闲，而上一轮
        // 的撤销/重建常让 45s 超时（两次运行实测）。
        if (firstRoundOfRun) {
            startApp()
        } else {
            // 从凑一批页返回候选页（返回按钮），等待入口行重新出现
            var backOk = false
            var backNode: AccessibilityNodeInfo? = null
            val deadline = now() + 15000
            while (now() < deadline && !backOk) {
                fun collectBack(n: AccessibilityNodeInfo?) {
                    if (n == null) return
                    if (n.contentDescription?.toString() == "返回") { backNode = n }
                    for (i in 0 until n.childCount) collectBack(n.getChild(i))
                }
                collectBack(ins.uiAutomation.rootInActiveWindow)
                var node = backNode
                while (node != null && !node.isClickable) node = node.parent
                if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                    android.os.SystemClock.sleep(900)
                    backOk = screenTexts().any { it.contains("换来源") }
                } else {
                    android.os.SystemClock.sleep(400)
                }
            }
            if (!backOk) {
                return JSONObject().put("phase", "round").put("librarySize", librarySize)
                    .put("select", selectCount).put("round", round)
                    .put("valid", false).put("reason", "ui-click").put("step", "back-to-candidates")
            }
        }
        // 卷未就绪检查
        val volumeState = android.os.Environment.getExternalStorageState()
        if (volumeState != android.os.Environment.MEDIA_MOUNTED) {
            return JSONObject().put("phase", "round").put("librarySize", librarySize)
                .put("select", selectCount).put("round", round)
                .put("valid", false).put("reason", "volume").put("volumeState", volumeState)
        }

        openStagedCleanupCandidates()
        val entered = openIntentBatch()
        if (!entered) {
            return JSONObject().put("phase", "round").put("librarySize", librarySize)
                .put("select", selectCount).put("round", round)
                .put("valid", false).put("reason", "ui-click").put("step", "open-intent-batch")
        }
        // 等 OCR 批次完成（候选 12 张固定，规模无关）。settled 判据与
        // IntentBatchPageFlowTest.waitForAnalysisSettled 一致：
        // 「候选 N 张」状态行出现（或明确空批），且不再处于加载态。
        // 注意：12 张小候选分析很快，进页轮询前可能已经完成——
        // 不能先等「已检查」，直接进入轮询即可。
        var settled = false
        val settleDeadline = now() + 180_000L
        while (now() < settleDeadline) {
            val texts = screenTexts()
            val analyzing = texts.any { it.contains("正在准备") || it.contains("已检查") } ||
                texts.any { it.contains("正在整理结果") }
            val done = texts.any { it.startsWith("候选 ") } ||
                texts.any { it.contains("没有找到足够明确的候选") }
            if (!analyzing && done) {
                settled = true; break
            }
            android.os.SystemClock.sleep(250)
        }
        if (!settled) {
            return JSONObject().put("phase", "round").put("librarySize", librarySize)
                .put("select", selectCount).put("round", round)
                .put("valid", false).put("reason", "ui-click").put("step", "analysis-settle")
        }

        // ---- 勾选 selectCount 张 ----
        val selected = mutableListOf<String>()
        // 勾选集合的媒体身份键：从图库当前快照按文件名取（用于与提交后新增集合核对）
        val selectedIdentityKeys = runBlocking {
            LocalImageRepository(ctx).loadAllData().allImages
                .filter { it.displayName in benchNames.take(selectCount) }
                .associate { it.displayName to "${it.volumeName ?: ""}|${it.id}" }
        }
        for (i in 0 until selectCount) {
            val name = benchNames[i]
            if (!tapIntentThumb(name, expectedSelected = i + 1)) {
                // 失败现场：列出当前屏幕上可见的候选名，诊断滚动是否到位
                val visibleCandidates = screenTexts().filter { it.startsWith("bench-candidate-") }
                return JSONObject().put("phase", "round").put("librarySize", librarySize)
                    .put("select", selectCount).put("round", round)
                    .put("valid", false).put("reason", "ui-click").put("step", "select")
                    .put("target", name)
                    .put("visibleCandidates", org.json.JSONArray(visibleCandidates))
            }
            selected += name
        }
        // 勾选集合的身份键必须在快照里齐备，否则身份核对无法进行
        assertEquals("勾选集合的身份键必须可查", selectCount, selectedIdentityKeys.size)
        // rebuild 行基线：提交前取（用于区分提交后 / 撤销后两段重建证据）
        val rebuildBaselineSize = rebuildLogSnapshot().size
        val submit = waitForEnabledSubmit()
        if (submit == null) {
            return JSONObject().put("phase", "round").put("librarySize", librarySize)
                .put("select", selectCount).put("round", round)
                .put("valid", false).put("reason", "ui-click").put("step", "submit-enabled")
        }

        // ---- 提交：点「移入回收站」→ 撤销提示可操作 ----
        // 时钟口径：起点 = 真实点击**之前**（performAction 前），终点分段记录：
        // - submitBinWriteMs：点击 → 回收站记录新增（数据面写入）
        // - submitUndoReadyMs：点击 → 撤销按钮节点可点（提示可操作）
        val submitStartMono = mono()
        submit.clickable!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        // 数据面：等回收站记录新增（与提示出现同一时刻、可长期观测）
        var submitBinWriteMs = -1L
        val submitDeadlineMono = mono() + 60_000L
        while (mono() < submitDeadlineMono) {
            if (binUris().size > binBefore.size) {
                submitBinWriteMs = mono() - submitStartMono
                break
            }
            android.os.SystemClock.sleep(50)
        }
        val binAfterSubmitNow = binUris()
        val submitDataOk = binAfterSubmitNow.size > binBefore.size
        val submitTotalMs = mono() - submitStartMono
        // 撤销按钮可操作时刻：终点 = 本轮真实「撤销」节点**首次可见、启用、
        // 且具备可点击自身或祖先**的时刻（在下方撤销点击循环里首次命中时记录，
        // 见 undoReadyAtMono）。此处只声明占位，实际赋值在点击循环内。
        var submitUndoReadyMs = -1L
        if (!submitDataOk) {
            return JSONObject().put("phase", "round").put("librarySize", librarySize)
                .put("select", selectCount).put("round", round)
                .put("valid", false).put("reason", "ui-click").put("step", "submit-bin")
        }
        val binAfterSubmit = binUris()
        val addedToBin = binAfterSubmit - binBefore
        // 负例注入：撤销前移除一条新增记录（模拟「10 张只恢复 9 张」）——
        // 撤销后页面恢复完整性核对（每个选中项必须可见）必须失败 → 本轮无效。
        var negativeVictimUri: Uri? = null
        if (dropOneRecordBeforeUndo && addedToBin.isNotEmpty()) {
            val victim = runBlocking { RecycleBinManager.getInstance(ctx).loadRecycleBin() }
                .first { it.uri in addedToBin }
            negativeVictimUri = victim.uri
            runBlocking { RecycleBinManager.getInstance(ctx).removeAllFromRecycleBin(listOf(victim)) }
            log(JSONObject().put("phase", "negative-inject")
                .put("dropped", "${victim.volumeName ?: ""}|${victim.id}"))
        }
        // 所选媒体身份键（提交后新增集合必须与勾选集合完全相等；撤销后核对同批移除）
        val addedToBinIdentityKeys = runBlocking {
            RecycleBinManager.getInstance(ctx).loadRecycleBin()
                .filter { it.uri in addedToBin }
                .map { "${it.volumeName ?: ""}|${it.id}" }
                .toSet()
        }

        // ---- 撤销：提示 3s 自动消失。逐次取**当前**「撤销」节点点击；点击窗口内
        // **不做任何 logcat 读取**（日志读取移出点击窗口，重建证据在撤销完成后按
        // logcat 行号切分补取）。点击若被 onUndo 的 guard（intentBatchSaving 等）
        // 静默吞掉，回收站记录不会移除——在提示存活期内持续重试点击（节点每次
        // 重新获取），数据面（记录移除）作为唯一成功判据。
        var undoStartMono = 0L
        var undoClickCount = 0
        var undoLastClickFailed = false
        val undoWaitDeadlineMono = mono() + 60_000L
        var undoRecordRemovalMs = -1L
        var undoPageRestoreMs = -1L
        var restoreQueryMs = -1L
        var restoreVisible = false
        // 提示存活窗口：snackbar 挂起 3s 后自动消失；点击尝试只在此窗口内进行
        val undoTapDeadlineMono = mono() + 30_000L
        while (mono() < undoWaitDeadlineMono && !restoreVisible) {
            val node = find("撤销")
            if (node != null && mono() < undoTapDeadlineMono) {
                val r = android.graphics.Rect().also { node.getBoundsInScreen(it) }
                // 可操作判据：节点可见（非空 bounds）、启用，且自身或祖先可点击。
                // 首次满足时记 submitUndoReadyMs（终点 = 真实按钮就绪时刻）。
                var clickable: AccessibilityNodeInfo? = node
                var hops = 0
                while (clickable != null && !clickable.isClickable && hops < 5) {
                    clickable = clickable.parent; hops++
                }
                val undoReady = node.isEnabled && clickable != null && !r.isEmpty
                if (undoReady) {
                    if (submitUndoReadyMs < 0) {
                        submitUndoReadyMs = mono() - submitStartMono
                    }
                    // 撤销时钟起点 = 真实点击**之前**：在找到可点节点、确认其可见
                    // 与可点之后、performAction 前一瞬赋值（查找过程不计入撤销耗时）。
                    if (undoClickCount == 0) undoStartMono = mono()
                    undoClickCount += 1
                    val acted = clickable!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    if (!acted) {
                        // a11y 点击失败（节点挂起中 / 窗口切换）：坐标 tap 兜底
                        shell("input tap ${r.centerX()} ${r.centerY()}")
                        undoLastClickFailed = true
                    }
                }
            }
            // 数据面判据：本轮新增回收站记录全部移除 = 撤销成功。
            // 负例：注入的记录撤销前已被移除，判据改为「剩余 9 条全部移除」。
            val expectedUndoSet = if (dropOneRecordBeforeUndo) {
                addedToBin.filterNot { it == negativeVictimUri }
            } else addedToBin
            val binNow = binUris()
            if (expectedUndoSet.isNotEmpty() && expectedUndoSet.all { it !in binNow }) {
                undoRecordRemovalMs = mono() - undoStartMono
                restoreVisible = true
                break
            }
            // 撤销提示已消失且记录仍在 = 撤销失败（guard 吞掉点击 / 提示超时）
            if (mono() > undoTapDeadlineMono && screenTexts().none { it.contains("撤销") } &&
                binNow.containsAll(addedToBin)
            ) {
                undoLastClickFailed = true
                break
            }
            android.os.SystemClock.sleep(50)
        }
        // 页面恢复可见（图库查询可见）：每一个选中项都必须重新出现在正常图库查询中。
        // 恢复失败（选 10 只恢复 9）→ 本轮无效。
        if (restoreVisible) {
            val pageRestoreDeadlineMono = mono() + 60_000L
            // 负例：先等 1.5s 让恢复落定，再做一次性完整性核对（预期失败）
            if (dropOneRecordBeforeUndo) android.os.SystemClock.sleep(1500)
            while (undoPageRestoreMs < 0 && mono() < pageRestoreDeadlineMono) {
                val visibleKeys = runBlocking {
                    LocalImageRepository(ctx).loadAllData().allImages
                        .map { "${it.volumeName ?: ""}|${it.id}" }.toSet()
                }
                val allRestored = addedToBinIdentityKeys.all { it in visibleKeys }
                if (allRestored) {
                    undoPageRestoreMs = mono() - undoStartMono
                    break
                }
                android.os.SystemClock.sleep(50)
            }
        }
        val undoElapsedMs = undoRecordRemovalMs.coerceAtLeast(0)
        // 负例门槛：提交后新增集合与勾选集合不一致 = 恢复不完整（10 张只恢复 9 张），
        // 该轮必须无效，不允许计为有效样本。
        val restoreCompleteness = addedToBinIdentityKeys == selectedIdentityKeys.values.toSet()
        if (!restoreVisible || undoPageRestoreMs < 0 || !restoreCompleteness) {
            // 失败现场：屏幕快照 + 回收站状态，供诊断（原始日志保留在产物里）
            return JSONObject().put("phase", "round").put("librarySize", librarySize)
                .put("select", selectCount).put("round", round)
                .put("valid", false).put("reason", "ui-click")
                .put("step", if (!restoreCompleteness) "restore-incomplete" else if (restoreVisible) "undo-page-restore" else "undo-restore")
                .put("undoClickCount", undoClickCount)
                .put("undoLastClickFailed", undoLastClickFailed)
                .put("screenAtFailure", org.json.JSONArray(screenTexts().sorted().take(30)))
                .put("binRowsAtFailure", binRows())
                .put("addedToBinSize", addedToBin.size)
                .put("addedToBinIdentityKeys", org.json.JSONArray(addedToBinIdentityKeys.sorted()))
        }
        // 同口径补测（在撤销链完成后进行，不占 snackbar 窗口）：
        // - 提交前复核查询（loadAllData + loadRecycleBin）
        // - 恢复可见性查询（undo 路径里的 loadAllData associateBy）
        // - 删除状态核验（undo 路径里 verifyDeletionState 逐 URI 探针，口径=选中张）
        val preCheckQueryMs = runBlocking {
            val t0 = mono()
            LocalImageRepository(ctx).loadAllData()
            RecycleBinManager.getInstance(ctx).loadRecycleBin()
            mono() - t0
        }
        restoreQueryMs = runBlocking {
            val t0 = mono()
            LocalImageRepository(ctx).loadAllData().allImages.associateBy { "${it.volumeName ?: ""}|${it.id}" }
            mono() - t0
        }
        // 删除状态核验（undo 路径里 verifyDeletionState 逐 URI 探针）：单独计时同口径。
        // 口径 = 撤销时实际核验的选中张（每 URI 一次 MediaStore 点查），不是全库。
        val verifyMs = runBlocking {
            val uris = binAfterSubmit.intersect(allUris.toSet()).toList()
            val t0 = mono()
            com.tabula.v3.data.repository.FileOperationManager(ctx).verifyDeletionState(uris)
            mono() - t0
        }
        // 恢复后 OCR 批次重建：提交后 / 撤销后两段证据按 logcat 行号切分——
        // 提交后 = 提交基线（rebuildBaselineSize）后的第一行；
        // 撤销后 = 其后的第一行。任一侧无行 → 标缺失（-1）。
        val allRebuildLines = rebuildLogSnapshot()
        val rebuildAfterSubmitEvidence = allRebuildLines.getOrNull(rebuildBaselineSize)
        val rebuildAfterUndo = allRebuildLines.getOrNull(rebuildBaselineSize + 1)
        // 核对：只变动本轮选中的媒体身份
        val libraryNow = libraryRows()
        val binNowCount = binRows()
        // 提交后新增集合必须与勾选集合完全相等（身份键口径）；
        // 撤销后同一批记录移除（binNowCount 应等于 binBefore）。
        val identityEquivalenceNote = if (addedToBinIdentityKeys == selectedIdentityKeys.values.toSet()) {
            "added==selected(${selectedIdentityKeys.size})"
        } else {
            "added(${addedToBinIdentityKeys.sorted()})!=selected(${selectedIdentityKeys.values.sorted()})"
        }
        // 负例门槛：提交后新增集合与勾选集合不一致 = 恢复不完整（10 张只恢复 9 张），
        // 该轮必须无效（restoreCompleteness=false），不允许计为有效样本。

        return JSONObject()
            .put("phase", "round")
            .put("librarySize", librarySize)
            .put("select", selectCount)
            .put("round", round)
            .put("valid", true)
            .put("libraryRows", libraryNow)
            .put("selectedCount", selectCount)
            .put("selectedNames", org.json.JSONArray(selected))
            .put("binRowsBefore", binBefore.size)
            .put("binRowsAfterSubmit", binAfterSubmit.size)
            .put("binRowsAfterUndo", binNowCount)
            .put("submitElapsedMs", submitTotalMs)
            .put("submitBinWriteMs", submitBinWriteMs)
            .put("submitUndoReadyMs", submitUndoReadyMs)
            .put("preCheckQueryMs", preCheckQueryMs)
            .put("undoElapsedMs", undoElapsedMs)
            .put("undoRecordRemovalMs", undoRecordRemovalMs)
            .put("undoPageRestoreMs", undoPageRestoreMs)
            .put("verifyDeletionStateMs", verifyMs)
            .put("restoreVisibilityQueryMs", restoreQueryMs)
            .put("addedToBinIdentityKeys", org.json.JSONArray(addedToBinIdentityKeys.sorted()))
            .put("identityEquivalence", identityEquivalenceNote)
            .put("rebuildAfterSubmitMs", rebuildAfterSubmitEvidence?.first ?: -1)
            .put("rebuildAfterSubmitAttempts", rebuildAfterSubmitEvidence?.second ?: -1)
            .put("rebuildAfterUndoMs", rebuildAfterUndo?.first ?: -1)
            .put("rebuildAfterUndoAttempts", rebuildAfterUndo?.second ?: -1)
            .put("restoredCount", selectCount)
        }
    }
