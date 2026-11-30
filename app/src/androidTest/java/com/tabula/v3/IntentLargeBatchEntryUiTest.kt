package com.tabula.v3

import android.content.ContentValues
import android.content.Context
import android.graphics.Rect
import android.net.Uri
import android.provider.MediaStore
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.intent.IntentVerdictCache
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #105 大批量夹具上的**实际入口**首张结果可操作时间：暂存清理 → 凑一批，
 * 96 张（与 `IntentLargeBatchOcrBenchmarkTest` 同一份 perf_large_manifest 夹具）。
 *
 * 与 12 张版 `IntentBatchPageFlowTest.measuresTimeToFirstUsableBatchFromCleanup` 的分工：
 * 那条钉入口链路行为；本条把候选放大到 96 张，**同时记录两个时钟**：
 * - `pageElapsedMs`：发出入口点击前 → 同一快照可见识别状态和首个可操作候选。
 * - `analyzerMs`：同一轮分析结果的调试计时记录。
 *
 * 硬断言：冷轮零命中、暖轮复用缓存、两次的识别+命中数覆盖 96 张。
 */
@RunWith(AndroidJUnit4::class)
class IntentLargeBatchEntryUiTest {

    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val testContext = ins.context
    private val inserted = mutableListOf<Uri>()
    private val prefs = com.tabula.v3.data.preferences.AppPreferences(ctx)

    private val cacheDir by lazy { File(ctx.cacheDir, "intent-large-entry").apply { mkdirs() } }

    @Before
    fun setUp() {
        prefs.hasCompletedOnboarding = true
        prefs.hasAcknowledgedDisclaimer = true
        prefs.hasStagedCleanupSourceChoice = false
        prefs.stagedCleanupSourceKeys = emptySet()
        // 大字号/服务选择等不碰：本条不涉及辅助。
        IntentVerdictCache(
            ctx.getSharedPreferences("tabula_intent_verdicts", Context.MODE_PRIVATE)
        ).clear()
    }

    @After
    fun cleanUp() {
        inserted.forEach { runCatching { ctx.contentResolver.delete(it, null, null) } }
        inserted.clear()
    }

    private data class ManifestRow(
        val file: String, val savedDaysAgo: Int
    )

    private fun loadManifestNames(): List<ManifestRow> {
        val raw = testContext.assets.open("intent_samples/perf_large_manifest.json")
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val root = JSONObject(raw)
        val files = root.getJSONArray("files")
        return (0 until files.length()).map { i ->
            val o = files.getJSONObject(i)
            ManifestRow(o.getString("file"), o.getInt("savedDaysAgo"))
        }
    }

    /** 把 assets 夹具插入指定来源目录（与页面来源键对齐）。 */
    private fun stageFixture(row: ManifestRow, index: Int, path: String): Uri {
        val file = File(cacheDir, row.file)
        testContext.assets.open("intent_samples/${row.file}").use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, row.file)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, path)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values
        ) ?: error("无法插入 ${row.file}")
        inserted += uri
        ctx.contentResolver.openOutputStream(uri)!!.use { out ->
            file.inputStream().copyTo(out)
        }
        val old = System.currentTimeMillis() / 1000 - row.savedDaysAgo * 86_400L + index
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

    // ---- 以下 UI 辅助与 IntentBatchPageFlowTest 同款（本页是叠加页，定位纪律一致） ----

    private fun shell(cmd: String): String =
        ins.uiAutomation.executeShellCommand(cmd).use { p ->
            java.io.FileInputStream(p.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8) }
        }

    private fun now() = android.os.SystemClock.uptimeMillis()

    private fun screenTexts(): Set<String> {
        val root = ins.uiAutomation.rootInActiveWindow ?: return emptySet()
        val out = mutableSetOf<String>()
        fun walk(n: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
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

    private fun find(target: String): android.view.accessibility.AccessibilityNodeInfo? {
        val root = ins.uiAutomation.rootInActiveWindow ?: return null
        var hit: android.view.accessibility.AccessibilityNodeInfo? = null
        fun walk(n: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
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

    private fun tapByBounds(target: String, timeout: Long = 20000): Boolean {
        val end = now() + timeout
        while (now() < end) {
            val root = ins.uiAutomation.rootInActiveWindow
            var hit: android.view.accessibility.AccessibilityNodeInfo? = null
            fun walk(n: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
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

    private data class ReadyBatch(val status: String, val candidate: String)

    private fun readyBatch(names: Set<String>): ReadyBatch? {
        val root = ins.uiAutomation.rootInActiveWindow ?: return null
        if (root.packageName?.toString() != ctx.packageName) return null
        var status: String? = null
        var candidate: String? = null

        fun scan(node: AccessibilityNodeInfo?, insideCandidate: Boolean) {
            if (node == null || !node.isVisibleToUser) return
            val label = node.text?.toString()
            if (label?.startsWith("本地识别") == true) status = label
            // The staged list and Deck may also expose the same filenames.
            // The batch row is an enabled, actionable checkbox.
            val action = node.isEnabled && node.isCheckable && node.isClickable &&
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            val inRow = insideCandidate || action
            val name = node.contentDescription?.toString()
            if (inRow && candidate == null && name in names) candidate = name
            for (index in 0 until node.childCount) scan(node.getChild(index), inRow)
        }
        scan(root, false)
        return ReadyBatch(status ?: return null, candidate ?: return null)
    }

    private fun awaitEntryTarget(): Rect? {
        val deadline = now() + 30_000L
        while (now() < deadline) {
            val target = find("按整理目的凑一批")
            if (target?.isVisibleToUser == true && target.isEnabled && target.isClickable) {
                val bounds = Rect().also(target::getBoundsInScreen)
                if (!bounds.isEmpty) return bounds
            }
            SystemClock.sleep(50)
        }
        return null
    }

    private fun recordInvalidEntry(pass: String, reason: String, started: Long? = null): Nothing {
        println("[ocr-large-ui-benchmark] " + JSONObject()
            .put("phase", "invalid-entry").put("cacheState", pass)
            .put("reason", reason)
            .put("attemptElapsedMs", started?.let { SystemClock.elapsedRealtime() - it } ?: JSONObject.NULL))
        error("凑一批（$pass）：$reason，屏幕：${screenTexts()}")
    }

    private fun analyzerDuration(started: Long, readyAt: Long, attempts: Int, hits: Int): Long {
        val record = Regex("finished=(\\d+) analyzerMs=(\\d+) attempts=(\\d+) hits=(\\d+)")
        val records = shell("logcat -d --pid=${android.os.Process.myPid()} -s IntentBatchBenchmark:I")
            .lineSequence()
            .mapNotNull(record::find)
            .filter {
                val (_, _, recordedAttempts, recordedHits) = it.destructured
                it.groupValues[1].toLong() in started..readyAt &&
                    recordedAttempts.toInt() == attempts && recordedHits.toInt() == hits
            }
            .toList()
        check(records.size == 1) { "本轮分析完成记录应有一条，实际 ${records.size} 条" }
        return records.single().groupValues[2].toLong()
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
        waitForTextContaining("换来源")
    }

    @Test
    fun measuresFirstUsableBatchOn96Fixtures() {
        val manifest = loadManifestNames()
        assertEquals(96, manifest.size)
        val path = "DCIM/LargeEntry-Bench/"
        val names = manifest.map { it.file }.toSet()
        // 先清掉上一次运行可能残留的同名夹具
        inserted.forEach { runCatching { ctx.contentResolver.delete(it, null, null) } }
        inserted.clear()
        val uris = manifest.mapIndexed { index, row -> stageFixture(row, index, path) }
        val uriSet = uris.toSet()
        // 等图库索引齐 96 张（与 12 张版同一 waitIndexed 语义，批量轮询版）
        val indexDeadline = now() + 120_000L
        while (now() < indexDeadline) {
            val indexed = runBlocking {
                com.tabula.v3.data.repository.LocalImageRepository(ctx)
                    .loadAllData().allImages.count { it.uri in uriSet }
            }
            if (indexed == 96) break
            android.os.SystemClock.sleep(1000)
        }
        val indexedFinal = runBlocking {
            com.tabula.v3.data.repository.LocalImageRepository(ctx)
                .loadAllData().allImages.count { it.uri in uriSet }
        }
        assertEquals("96 张夹具必须全部进图库索引", 96, indexedFinal)
        prefs.hasStagedCleanupSourceChoice = true
        prefs.stagedCleanupSourceKeys = setOf("external_primary|${path.trimEnd('/').lowercase()}")

        println("[ocr-large-ui-benchmark] " + JSONObject()
            .put("phase", "setup").put("candidateCount", 96)
            .put("textAssist", false)
            .put("entry", "staged-cleanup -> intent-batch")
        )

        startApp()
        openStagedCleanupCandidates()

        for (pass in listOf("cold", "warm")) {
            val target = awaitEntryTarget() ?: recordInvalidEntry(pass, "entry-target-not-found")
            if (readyBatch(names) != null) recordInvalidEntry(pass, "result-visible-before-click")
            val tap = "input tap ${target.centerX()} ${target.centerY()}"
            val started = SystemClock.elapsedRealtime()
            // Dispatch once. A late action may have already started a cold analysis.
            try {
                shell(tap)
            } catch (failure: Exception) {
                recordInvalidEntry(pass, "tap-dispatch-failed: ${failure.javaClass.simpleName}", started)
            }
            val deadline = started + 240_000L
            var ready: ReadyBatch? = null
            while (SystemClock.elapsedRealtime() < deadline) {
                ready = readyBatch(names)
                if (ready != null) break
                SystemClock.sleep(50)
            }
            val readyAt = SystemClock.elapsedRealtime()
            val pageElapsedMs = readyAt - started
            val result = ready ?: recordInvalidEntry(pass, "result-not-ready-after-single-tap", started)
            val ocrStatus = result.status
            val attempts = checkNotNull(
                Regex("本地识别 (\\d+) 张").find(ocrStatus)
            ).groupValues[1].toInt()
            val hits = Regex("复用缓存 (\\d+) 张").find(ocrStatus)?.groupValues?.get(1)?.toInt() ?: 0
            val analyzerMs = analyzerDuration(started, readyAt, attempts, hits)
            assertEquals(96, attempts + hits)
            if (pass == "cold") assertEquals(0, hits) else assertTrue("暖轮必须复用缓存", hits > 0)
            println("[ocr-large-ui-benchmark] " + JSONObject()
                .put("phase", "measure").put("cacheState", pass)
                .put("candidateCount", 96).put("firstCandidate", result.candidate)
                .put("textAssist", false)
                .put("pageElapsedMs", pageElapsedMs)
                .put("analyzerMs", analyzerMs)
                .put("ocrAttempts", attempts).put("cacheHits", hits)
                .put("ocrStatus", ocrStatus))
            if (pass == "cold") {
                // 返回凑一批入口（候选页），暖轮重进；退回判据 = 入口行重新可见
                var back: android.view.accessibility.AccessibilityNodeInfo? = null
                fun collectBack(n: android.view.accessibility.AccessibilityNodeInfo?) {
                    if (n == null) return
                    if (n.contentDescription?.toString() == "返回") back = n
                    for (i in 0 until n.childCount) collectBack(n.getChild(i))
                }
                collectBack(ins.uiAutomation.rootInActiveWindow)
                var node = back
                while (node != null && !node.isClickable) node = node.parent
                assertTrue("前景返回按钮必须响应", node?.performAction(
                    android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK
                ) == true)
                waitForTextContaining("换来源")
            }
        }
    }
}
