package com.tabula.v3

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.Rect
import android.net.Uri
import android.provider.MediaStore
import android.util.Xml
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.repository.FileOperationManager
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.data.repository.mediaIdentityKey
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * PR #117 measures one library size per fresh emulator. All actions use the real UI.
 * The probe validates normal restoration and a MediaStore fixture that disappears after submit.
 */
@RunWith(AndroidJUnit4::class)
class IntentSubmitUndoBenchmarkTest {

    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val inserted = mutableListOf<Uri>()
    private val prefs = AppPreferences(ctx)

    /** 候选来源：固定 12 张合成优惠截图（与 IntentLargeBatchEntryUiTest 同源）。 */
    private val candidatePath = "DCIM/SubmitBench/"
    /** 未选背景来源，只扩大图库。 */
    private val backgroundPath = "DCIM/BulkB/"

    private val benchNames = (1..12).map { "bench-candidate-%02d.png".format(Locale.US, it) }

    @Before
    fun setUp() {
        prefs.hasCompletedOnboarding = true
        prefs.hasAcknowledgedDisclaimer = true
        prefs.hasStagedCleanupSourceChoice = false
        prefs.stagedCleanupSourceKeys = emptySet()
    }

    @After
    fun cleanUp() {
        runBlocking { runCatching { RecycleBinManager.getInstance(ctx).clearRecycleBin() } }
        inserted.forEach { runCatching { ctx.contentResolver.delete(it, null, null) } }
        inserted.clear()
    }

    // ---------- 夹具 ----------

    private fun drawCoupon(): Bitmap {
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
        val bitmap = drawCoupon()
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

    private fun findLabel(root: AccessibilityNodeInfo, target: String): AccessibilityNodeInfo? {
        var hit: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || hit != null || depth > 30) return
            if (n.text?.toString() == target || n.contentDescription?.toString() == target) {
                hit = n; return
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return hit
    }

    private fun find(target: String): AccessibilityNodeInfo? {
        val root = ins.uiAutomation.rootInActiveWindow ?: return null
        val hit = findLabel(root, target)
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

    private val candidateNamePattern = Regex("bench-candidate-[0-9]{2}[.]png")
    private val rebuildPattern = Regex("""finished=(\d+) analyzerMs=(\d+) attempts=(\d+)""")

    private fun candidateRows(): Map<String, AccessibilityNodeInfo> {
        val rows = linkedMapOf<String, AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 40) return
            val name = candidateNamePattern.find(node.contentDescription?.toString().orEmpty())?.value
            if (name != null && node.isVisibleToUser) {
                val row = generateSequence(node) { it.parent }.firstOrNull {
                    it.isVisibleToUser && it.isClickable
                }
                if (row != null) rows.putIfAbsent(name, row)
            }
            for (i in 0 until node.childCount) visit(node.getChild(i), depth + 1)
        }
        visit(ins.uiAutomation.rootInActiveWindow, 0)
        return rows
    }

    private fun selectCandidates(names: List<String>, result: JSONObject): Boolean {
        val remaining = names.toMutableSet()
        val seenViewports = mutableSetOf<Set<String>>()
        val scrollEvents = JSONArray()
        val checkedCounts = JSONArray()
        result.put("selectionScrolls", scrollEvents).put("verifiedSelectedCounts", checkedCounts)
        while (remaining.isNotEmpty()) {
            val rows = candidateRows()
            val visible = rows.keys.toSet()
            result.put("visibleCandidates", JSONArray(visible.sorted()))
            if (benchNames[6] in visible) result.put("itemSevenVisible", true)
            if (visible.isEmpty() || !seenViewports.add(visible)) return false
            for (name in visible.filter { it in remaining }) {
                result.put("target", name)
                val row = candidateRows()[name] ?: return false
                result.put("targetNode", describeNode(row))
                val expected = names.size - remaining.size + 1
                if (!row.performAction(AccessibilityNodeInfo.ACTION_CLICK) ||
                    !waitForSelectedCount(expected, timeoutMs = 2500)
                ) return false
                checkedCounts.put(expected)
                remaining.remove(name)
            }
            if (remaining.isEmpty()) break

            val container = candidateRows().values.firstNotNullOfOrNull { row ->
                generateSequence(row.parent) { it.parent }.firstOrNull { node ->
                    node.isScrollable && node.actionList.any {
                        it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    }
                }
            }
            val event = JSONObject()
                .put("before", JSONArray(visible.sorted()))
                .put("target", remaining.first())
            scrollEvents.put(event)
            result.put("target", remaining.first())
            result.put("targetNode", JSONObject.NULL)
            val moved = container?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true
            val after = if (moved) {
                awaitValue(2500) {
                    candidateRows().keys.toSet().takeIf { it.isNotEmpty() && it != visible }
                } ?: candidateRows().keys
            } else candidateRows().keys
            event.put("after", JSONArray(after.sorted()))
            log(JSONObject().put("phase", "selection-scroll")
                .put("round", result.getInt("round")).put("select", result.getInt("select"))
                .put("evidence", event)
                .put("container", container?.let(::describeNode) ?: JSONObject.NULL))
            if (!moved || after.isEmpty() || after == visible) return false
        }
        return benchNames[6] !in names || result.optBoolean("itemSevenVisible")
    }

    private fun describeNode(node: AccessibilityNodeInfo): JSONObject = JSONObject()
        .put("class", node.className?.toString().orEmpty())
        .put("bounds", Rect().also(node::getBoundsInScreen).toShortString())
        .put("description", node.contentDescription?.toString().orEmpty())
        .put("clickable", node.isClickable)
        .put("scrollable", node.isScrollable)
        .put("checkable", node.isCheckable)
        .put("checked", node.isChecked)
        .put("actions", JSONArray(node.actionList.map { it.id }))

    private fun captureFirstFailure(result: JSONObject) {
        val hierarchy = ctx.filesDir.resolve("submit-undo-failure.xml")
        if (hierarchy.exists()) return
        runCatching {
            hierarchy.outputStream().use { stream ->
                val xml = Xml.newSerializer()
                xml.setOutput(stream, "UTF-8")
                xml.startDocument("UTF-8", true)
                xml.startTag(null, "hierarchy")
                fun write(node: AccessibilityNodeInfo?, depth: Int) {
                    if (node == null || depth > 40) return
                    xml.startTag(null, "node")
                    xml.attribute(null, "text", node.text?.toString().orEmpty())
                    xml.attribute(null, "visible", node.isVisibleToUser.toString())
                    val description = describeNode(node)
                    description.keys().forEach { key ->
                        xml.attribute(null, key, description.getString(key))
                    }
                    for (i in 0 until node.childCount) write(node.getChild(i), depth + 1)
                    xml.endTag(null, "node")
                }
                write(ins.uiAutomation.rootInActiveWindow, 0)
                xml.endTag(null, "hierarchy")
                xml.endDocument()
            }
        }.onFailure { result.put("hierarchyCaptureError", it.toString()) }
        runCatching {
            val screenshot = requireNotNull(ins.uiAutomation.takeScreenshot())
            try {
                ctx.filesDir.resolve("submit-undo-failure.png").outputStream().use {
                    check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally {
                screenshot.recycle()
            }
        }.onFailure { result.put("screenshotCaptureError", it.toString()) }
    }

    private val awaitValuePollMs = 50L

    private fun <T : Any> awaitValue(timeoutMs: Long, read: () -> T?): T? {
        val deadline = now() + timeoutMs
        do {
            read()?.let { return it }
            android.os.SystemClock.sleep(awaitValuePollMs)
        } while (now() < deadline)
        return null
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

    private fun log(line: JSONObject) = android.util.Log.i("SubmitUndoBenchmark", line.toString())

    @Test
    fun measuresSubmitAndUndoOn100RowLibrary() = measureLibrary(100)

    @Test
    fun measuresSubmitAndUndoOn1000RowLibrary() = measureLibrary(1000)

    private fun measureLibrary(librarySize: Int) {
        val mode = InstrumentationRegistry.getArguments().getString("submitUndoMode") ?: "matrix"
        require(mode == "matrix" || mode == "probe" && librarySize == 100)
        val repo = LocalImageRepository(ctx)
        val bin = RecycleBinManager.getInstance(ctx)
        val initialLibraryRows = runBlocking { repo.loadAllData().allImages.size }
        val initialBinRows = runBlocking { bin.loadRecycleBin().size }
        log(JSONObject().put("phase", "setup").put("mode", mode)
            .put("librarySize", librarySize).put("deviceModel", android.os.Build.MODEL)
            .put("runId", UUID.randomUUID().toString()).put("initialLibraryRows", initialLibraryRows)
            .put("initialBinRows", initialBinRows).put("clock", "elapsedRealtime"))
        assertEquals("需要全新模拟器（图库）", 0, initialLibraryRows)
        assertEquals("需要全新模拟器（回收站）", 0, initialBinRows)

        val candidateUris = benchNames.mapIndexed { i, name ->
            insertScreenshot(name, candidatePath, daysAgo = 9L + i)
        }
        val backgroundCount = librarySize - benchNames.size
        val backgroundUris = (0 until backgroundCount).map { i ->
            insertScreenshot("bulk-b-%05d.png".format(Locale.US, i), backgroundPath, daysAgo = 40L + i % 300)
        }
        val indexedRows = waitAllIndexed(candidateUris + backgroundUris)
        val allImages = runBlocking { repo.loadAllData().allImages }
        val candidates = allImages.filter { it.uri in candidateUris }
        val candidateKeysByName = candidates.associate { it.displayName to it.mediaIdentityKey() }
        val binBefore = runBlocking { bin.loadRecycleBin().size }
        log(JSONObject().put("phase", "fixtures").put("librarySize", librarySize)
            .put("background", backgroundCount).put("indexedRows", indexedRows)
            .put("libraryRows", allImages.size).put("expectedRows", librarySize)
            .put("candidateNames", JSONArray(candidateKeysByName.keys.sorted()))
            .put("candidateIdentityKeys", JSONArray(candidateKeysByName.values.sorted()))
            .put("binRows", binBefore))
        assertEquals("夹具必须全部可查询", librarySize, indexedRows)
        assertEquals("图库行数", librarySize, allImages.size)
        assertEquals("候选文件名", benchNames.toSet(), candidateKeysByName.keys)
        assertEquals("候选媒体身份", benchNames.size, candidateKeysByName.values.toSet().size)
        assertEquals("初始回收站", 0, binBefore)

        prefs.hasStagedCleanupSourceChoice = true
        prefs.stagedCleanupSourceKeys = setOf("external_primary|" + candidatePath.trimEnd('/').lowercase(Locale.ROOT))

        val rounds = if (mode == "probe") listOf(10 to 1, 10 to 2)
            else listOf(1, 10).flatMap { select -> (1..3).map { round -> select to round } }
        rounds.forEachIndexed { i, (select, round) ->
            val negative = mode == "probe" && i == 1
            val result = JSONObject().put("phase", "round").put("librarySize", librarySize)
                .put("select", select).put("round", round).put("attemptNo", 1)
                .put("negativeProbe", negative).put("valid", false)
            try {
                measureRound(result, benchNames.take(select), candidateKeysByName, i == 0, negative)
            } catch (failure: Exception) {
                result.put("invalidStep", result.optString("currentStep", "unexpected"))
                    .put("invalidReason", failure.toString())
                captureFirstFailure(result)
                log(result)
                throw failure
            }
            log(result)
            if (negative) {
                check(!result.getBoolean("valid") &&
                    result.optString("invalidStep") == "undo-gallery-query-visible" &&
                    result.optString("invalidReason") == "expected 10 restored identities, observed 9") {
                    "负例必须准确识别只恢复 9 个身份：$result"
                }
            } else {
                check(result.getBoolean("valid")) { "基线轮失败：$result" }
            }
        }
    }

    private fun observedUndo(): AccessibilityNodeInfo? {
        val root = ins.uiAutomation.rootInActiveWindow ?: return null
        var saving = false
        var undo: AccessibilityNodeInfo? = null
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 30 || saving) return
            val labels = listOf(node.text?.toString(), node.contentDescription?.toString())
            if ("正在移入回收站…" in labels) {
                saving = true
                return
            }
            if (undo == null && "撤销" in labels) undo = actionableAncestor(node)
            for (index in 0 until node.childCount) walk(node.getChild(index), depth + 1)
        }
        walk(root, 0)
        return undo.takeUnless { saving }
    }

    private fun actionable(label: String): AccessibilityNodeInfo? =
        find(label)?.let(::actionableAncestor)

    private fun actionableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        return generateSequence(node) { it.parent }.firstOrNull {
            it.isVisibleToUser && it.isEnabled && it.isClickable &&
                !Rect().also(it::getBoundsInScreen).isEmpty
        }
    }

    private fun touchFreshUndo(first: AccessibilityNodeInfo, result: JSONObject, firstAt: Long): Long {
        val automation = ins.uiAutomation
        val receipt = "已移入回收站 ${result.getInt("selectedCount")} 张"
        val trace = JSONObject().put("phase", "undo-input")
            .put("librarySize", result.getInt("librarySize"))
            .put("select", result.getInt("select")).put("round", result.getInt("round"))
            .put("firstAttemptElapsedMs", firstAt).put("firstActionClickReturned", false)
            .put("firstNodeText", first.text?.toString().orEmpty())
            .put("firstLabelText", findLabel(first, "撤销")?.text?.toString().orEmpty())
            .put("firstClickableAncestor", describeNode(first))
            .put("expectedReceipt", receipt)
        try {
            automation.clearCache()
            val root = automation.rootInActiveWindow
            val label = root?.let { findLabel(it, "撤销") }
            val notice = root?.let { findLabel(it, receipt) }
            trace.put("freshTreeElapsedMs", mono())
                .put("freshWindowId", root?.windowId ?: -1)
                .put("firstWindowId", first.windowId)
                .put("receiptVisible", notice?.isVisibleToUser == true)
                .put("freshNodeText", label?.text?.toString().orEmpty())
                .put("freshNode", label?.let(::describeNode) ?: JSONObject.NULL)
            check(root != null && root.packageName == ctx.packageName &&
                root.windowId == first.windowId && notice?.isVisibleToUser == true &&
                label?.isVisibleToUser == true && label.isEnabled) {
                "撤销提示或按钮已从当前窗口消失"
            }
            val button = requireNotNull(generateSequence(label) { it.parent }.firstOrNull {
                it.isVisibleToUser && it.isEnabled && it.isClickable && it.windowId == first.windowId
            }) { "新界面树未找到可点击的撤销按钮" }
            val bounds = Rect().also(button::getBoundsInScreen)
            val display = ctx.resources.displayMetrics
            val screen = Rect(0, 0, display.widthPixels, display.heightPixels)
            trace.put("freshClickableAncestor", describeNode(button))
                .put("screenBounds", screen.toShortString())
            check(!bounds.isEmpty && screen.contains(bounds)) { "新撤销按钮屏幕边界无效" }

            val x = bounds.exactCenterX()
            val y = bounds.exactCenterY()
            val downTime = now()
            fun inject(action: Int): Boolean {
                val event = MotionEvent.obtain(downTime, now(), action, x, y, 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                return try {
                    automation.injectInputEvent(event, true)
                } finally {
                    event.recycle()
                }
            }

            val touchAt = mono()
            result.put("undoInput", "touch").put("undoTouchElapsedMs", touchAt)
            trace.put("touchElapsedMs", touchAt).put("x", x.toDouble()).put("y", y.toDouble())
            val down = inject(MotionEvent.ACTION_DOWN)
            trace.put("touchDownAccepted", down)
            check(down) { "新撤销按钮触摸按下未被注入" }
            val up = inject(MotionEvent.ACTION_UP)
            trace.put("touchUpAccepted", up).put("touchFinishedElapsedMs", mono())
            check(up) { "新撤销按钮触摸抬起未被注入" }
            return touchAt
        } finally {
            log(trace)
        }
    }

    private fun measureRound(
        result: JSONObject,
        names: List<String>,
        candidateKeysByName: Map<String, String>,
        firstRound: Boolean,
        negative: Boolean
    ) {
        val repo = LocalImageRepository(ctx)
        val bin = RecycleBinManager.getInstance(ctx)
        fun records() = runBlocking { bin.loadRecycleBin() }
        fun expect(condition: Boolean, reason: String) {
            check(condition) { reason }
        }

        result.put("currentStep", "open-intent-batch")
        if (firstRound) {
            startApp()
            openStagedCleanupCandidates()
        } else {
            expect(tapByBounds("返回"), "没有找到凑一批的返回按钮")
            waitForTextContaining("换来源", timeout = 15000)
        }
        expect(openIntentBatch(), "无法打开凑一批")
        result.put("currentStep", "select")
        // All twelve fixtures must be indexed, while the page presents up to ten suggestions.
        waitForTextContaining("全部检查完成", timeout = 180000)
        val beforeKeys = records().map { it.mediaIdentityKey() }.toSet()
        result.put("binRowsBefore", beforeKeys.size)
        expect(beforeKeys.isEmpty(), "本轮开始时回收站应为空")
        expect(selectCandidates(names, result), "选图或滚动失败")
        val selectedKeys = names.map { candidateKeysByName.getValue(it) }.toSet()
        result.put("selectedNames", JSONArray(names)).put("selectedCount", names.size)
            .put("selectedIdentityKeys", JSONArray(selectedKeys.sorted()))

        result.put("currentStep", "submit")
        val submit = requireNotNull(waitForEnabledSubmit()?.clickable) { "提交按钮未启用" }
        val submitStart = mono()
        result.put("submitStartElapsedMs", submitStart)
        expect(submit.performAction(AccessibilityNodeInfo.ACTION_CLICK), "提交按钮拒绝点击")

        var polls = 0
        var previousPollEnd = -1L
        var successfulPollStart = -1L
        var successfulPollEnd = -1L
        val readyMs = requireNotNull(awaitValue(60000) {
            val started = mono()
            polls++
            val button = observedUndo()
            val finished = mono()
            if (button == null) {
                previousPollEnd = finished
                null
            } else {
                successfulPollStart = started
                successfulPollEnd = finished
                finished - submitStart
            }
        }) { "撤销未就绪" }
        log(JSONObject().put("phase", "intent-undo-observed")
            .put("atElapsedMs", successfulPollEnd).put("submitStartElapsedMs", submitStart)
            .put("pollSleepMs", awaitValuePollMs).put("pollCount", polls).put("rootQueriesPerPoll", 1)
            .put("lastMissEndElapsedMs", previousPollEnd)
            .put("successfulPollStartElapsedMs", successfulPollStart))

        val afterSubmit = records()
        val added = afterSubmit.filter { it.mediaIdentityKey() !in beforeKeys }
        val addedKeys = added.map { it.mediaIdentityKey() }.toSet()
        result.put("submitUndoReadyMs", readyMs)
            .put("addedToBinIdentityKeys", JSONArray(addedKeys.sorted()))
            .put("binRowsAfterSubmit", afterSubmit.size)
        expect(addedKeys == selectedKeys && added.size == selectedKeys.size,
            "提交后的回收站身份与勾选不一致")

        // Freeze all ten receipt identities before removing a single test-owned media row.
        // Keep its receipt in the bin so production undo must account for the missing item.
        val victimKey = if (negative) {
            result.put("currentStep", "negative-inject")
            val victim = added.first { it.displayName == names.last() }
            expect(victim.uri in inserted, "负例目标必须来自本轮夹具")
            expect(ctx.contentResolver.delete(victim.uri, null, null) == 1, "负例没有移除测试夹具")
            victim.mediaIdentityKey().also { result.put("negativeVictimIdentityKey", it) }
        } else null

        result.put("currentStep", "undo-record-removal")
        val undo = requireNotNull(awaitValue(2500) {
            if (screenTexts().any { it == "正在移入回收站…" }) null else actionable("撤销")
        }) { "撤销按钮不可点击" }
        val firstUndoAttempt = mono()
        val accepted = undo.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        result.put("undoFirstAttemptElapsedMs", firstUndoAttempt).put("undoActionClickReturned", accepted)
            .put("undoInput", "accessibility")
        val undoStart = if (accepted) firstUndoAttempt else touchFreshUndo(undo, result, firstUndoAttempt)
        result.put("undoStartElapsedMs", undoStart)
        val after = requireNotNull(awaitValue(60000) {
            records().map { it.mediaIdentityKey() }.toSet().takeIf { keys -> keys.intersect(addedKeys).isEmpty() }
        }) { "撤销后仍有本轮回收站记录" }
        result.put("binRowsAfterUndo", after.size)

        result.put("currentStep", "undo-gallery-query-visible")
        val expectedVisible = addedKeys - setOfNotNull(victimKey)
        var visibleKeys = emptySet<String>()
        var libraryRows = -1
        val galleryObserved = awaitValue(60000) {
            val images = runBlocking { repo.loadAllData().allImages }
            libraryRows = images.size
            visibleKeys = images.map { it.mediaIdentityKey() }.toSet().intersect(addedKeys)
            (mono() - undoStart).takeIf { visibleKeys == expectedVisible }
        }
        result.put("libraryRows", libraryRows).put("galleryVisibleIdentityKeys", JSONArray(visibleKeys.sorted()))
            .put("undoGalleryQueryVisibleMs", if (negative) -1 else galleryObserved ?: -1L)
            .put("undoPageRestoreMs", -1)

        val end = mono()
        val logLines = shell("logcat -d -v raw -s SubmitUndoBenchmark:I IntentBatchBenchmark:I '*:S'")
            .lineSequence().toList()
        val operations = logLines.mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
        fun operation(phase: String, start: Long, until: Long) = requireNotNull(operations.singleOrNull {
            it.optString("phase") == phase && it.optLong("atElapsedMs") in start..until
        }) { "缺少可唯一对应本轮的生产记录：$phase" }
        val submitWrite = operation("submit-bin-write", submitStart, undoStart)
        val inCall = operation("undo-in-call", firstUndoAttempt, end)
        val observedInCall = inCall.getLong("atElapsedMs")
        // The existing log is emitted after these spans. It provides an upper bound,
        // not the exact production callback start.
        val startLatest = observedInCall - inCall.getLong("verifyDeletionStateMs") -
            inCall.getLong("restoreVisibilityQueryMs").coerceAtLeast(0L)
        result.put("undoProductionObservedElapsedMs", observedInCall)
            .put("undoProductionStartLatestElapsedMs", startLatest)
        expect(startLatest >= undoStart, "生产撤销证据早于记录的实际输入")
        val removal = operation("undo-record-removal", undoStart, end)
        result.put("submitBinWriteMs", submitWrite.getLong("atElapsedMs") - submitStart)
            .put("undoRecordRemovalMs", removal.getLong("atElapsedMs") - undoStart)

        // A rebuild that finishes outside its action window is unavailable for that endpoint.
        val rebuilds = logLines.mapNotNull { rebuildPattern.find(it)?.groupValues }
        fun recordRebuild(suffix: String, start: Long, endExclusive: Long) {
            val evidence = rebuilds.singleOrNull { it[1].toLong() in start until endExclusive }
            result.put("rebuildAfter${suffix}Ms", evidence?.get(2)?.toLong() ?: -1L)
                .put("rebuildAfter${suffix}Attempts", evidence?.get(3)?.toInt() ?: -1)
        }
        recordRebuild("Submit", submitWrite.getLong("atElapsedMs"), firstUndoAttempt)
        recordRebuild("Undo", removal.getLong("atElapsedMs"), end)
        fun keys(field: String): Set<String> {
            val values = removal.getJSONArray(field)
            return (0 until values.length()).map { values.getString(it) }.toSet()
        }
        val restoredKeys = keys("restoredIdentityKeys")
        val removedKeys = keys("removedIdentityKeys")
        val missingKeys = keys("missingIdentityKeys")
        result.put("measurementEndElapsedMs", end).put("restoredCount", restoredKeys.size)
            .put("restoredIdentityKeys", JSONArray(restoredKeys.sorted()))
            .put("removedFromBinIdentityKeys", JSONArray(removedKeys.sorted()))
            .put("missingIdentityKeys", JSONArray(missingKeys.sorted()))

        expect(galleryObserved != null && after == beforeKeys && removedKeys == addedKeys &&
            restoredKeys == expectedVisible && visibleKeys == expectedVisible && missingKeys == setOfNotNull(victimKey) &&
            libraryRows == result.getInt("librarySize") - (if (negative) 1 else 0),
            "撤销后图库、生产恢复记录或回收站的身份不一致")
        if (negative) {
            result.put("invalidStep", "undo-gallery-query-visible")
                .put("invalidReason", "expected ${selectedKeys.size} restored identities, observed ${restoredKeys.size}")
            return
        }

        // These calls replay the operations after all end-to-end clocks have stopped.
        var start = mono()
        runBlocking {
            repo.loadAllData()
            bin.readRecycleBinForReview()
        }
        result.put("postTestSubmitReviewQueryMs", mono() - start)
        start = mono()
        runBlocking { repo.loadAllData().allImages.associateBy { it.mediaIdentityKey() } }
        result.put("postTestRestoreGalleryQueryMs", mono() - start)
        start = mono()
        runBlocking { FileOperationManager(ctx).verifyDeletionState(added.map { it.uri }) }
        result.put("postTestVerifyDeletionStateMs", mono() - start)
        result.remove("currentStep")
        result.put("valid", true)
    }
}
