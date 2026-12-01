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
import com.tabula.v3.data.intent.IntentTesseractFactory
import com.tabula.v3.data.intent.IntentVerdictCache
import com.tabula.v3.data.intent.TextRecognizer
import java.io.File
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
 * The #112 96-photo fixture suite driven through 暂存清理 → 凑一批 on both revisions.
 * An enabled fixture checkbox gives time to first usable result. Completion is the final OCR
 * status (and 全部检查完成 on the segmented revision). Each new visible, enabled 继续扫描 action
 * is clicked once on detection, without an artificial delay between segments.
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
        if (BuildConfig.OFFLINE_OCR_EXPERIMENT) IntentTesseractFactory.shutdown()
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

    private data class BatchSnapshot(
        val status: String?,
        val candidate: String?,
        val checked: Int?,
        val total: Int?,
        val complete: Boolean,
        val continueButton: AccessibilityNodeInfo?
    )

    private fun batchSnapshot(names: Set<String>): BatchSnapshot? {
        val root = ins.uiAutomation.rootInActiveWindow ?: return null
        if (root.packageName?.toString() != ctx.packageName) return null
        var status: String? = null
        var candidate: String? = null
        var progress: MatchResult? = null
        var complete = false
        var continueButton: AccessibilityNodeInfo? = null
        val progressPattern = Regex("已检查 (\\d+) / (\\d+) 张")

        fun scan(node: AccessibilityNodeInfo?, insideCandidate: Boolean) {
            if (node == null || !node.isVisibleToUser) return
            val label = node.text?.toString()
            if (label?.startsWith("本地识别") == true) status = label
            if (label != null) progressPattern.find(label)?.let { progress = it }
            if (label == "全部检查完成") complete = true
            if (label == "继续扫描") {
                val button = generateSequence(node) { it.parent }.take(5).firstOrNull {
                    it.isVisibleToUser && it.isEnabled && it.isClickable &&
                        it.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_CLICK }
                }
                if (button != null) continueButton = button
            }
            // The staged list and Deck may expose the same filenames.
            val actionable = node.isEnabled && node.isCheckable && node.isClickable &&
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            val inRow = insideCandidate || actionable
            val name = node.contentDescription?.toString()
            if (inRow && candidate == null && name in names) candidate = name
            for (index in 0 until node.childCount) scan(node.getChild(index), inRow)
        }
        scan(root, false)
        return BatchSnapshot(
            status, candidate, progress?.groupValues?.get(1)?.toInt(),
            progress?.groupValues?.get(2)?.toInt(), complete, continueButton
        )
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

    private data class AnalysisSegment(
        val analyzerMs: Long,
        val attempts: Int,
        val hits: Int,
        val decoded: Int,
        val decodeNanos: Long,
        val recognitionNanos: Long,
        val checked: Int?,
        val total: Int?
    )

    private fun analysisSegments(started: Long, readyAt: Long): List<AnalysisSegment> {
        val pattern = Regex(
            "finished=(\\d+) analyzerMs=(\\d+) attempts=(\\d+) hits=(\\d+) " +
                "decoded=(\\d+) decodeNanos=(\\d+) recognitionNanos=(\\d+)" +
                "(?: checked=(\\d+) total=(\\d+))?"
        )
        return shell("logcat -d --pid=${android.os.Process.myPid()} -s IntentBatchBenchmark:I")
            .lineSequence()
            .mapNotNull(pattern::find)
            .filter { it.groupValues[1].toLong() in started..readyAt }
            .map {
                val fields = it.groupValues
                AnalysisSegment(
                    fields[2].toLong(), fields[3].toInt(), fields[4].toInt(), fields[5].toInt(),
                    fields[6].toLong(), fields[7].toLong(), fields[8].toIntOrNull(), fields[9].toIntOrNull()
                )
            }
            .toList()
    }

    private fun peakResidentKiB(): Long =
        Regex("(?m)^VmHWM:\\s+(\\d+)\\s+kB$")
            .find(File("/proc/self/status").readText())
            ?.groupValues?.get(1)?.toLong()
            ?: error("VmHWM missing from /proc/self/status")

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
        val args = InstrumentationRegistry.getArguments()
        val engine = args.getString("offlineOcrEngine")
        if (engine != null) {
            check(BuildConfig.OFFLINE_OCR_EXPERIMENT)
            check(IntentVerdictCache.MAX_ENTRIES == 400)
            when (engine) {
                "tesseract" -> Unit
                "ppocr" -> {
                    val candidate = Class.forName("com.tabula.v3.data.intent.PpOcrV5ExperimentRecognizer")
                        .getConstructor(Context::class.java)
                        .newInstance(ctx.applicationContext) as TextRecognizer
                    IntentTesseractFactory.override(candidate)
                }
                else -> error("Unknown experimental OCR engine: $engine")
            }
        }
        val manifest = loadManifestNames()
        assertEquals(96, manifest.size)
        val sample = InstrumentationRegistry.getArguments().getString("intentScanSample") ?: "standalone"
        require(sample.matches(Regex("[A-Za-z0-9-]+"))) { "Invalid sample id: $sample" }
        val path = "DCIM/LargeEntry-Bench-$sample/"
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

        val mode = InstrumentationRegistry.getArguments().getString("intentScanMode") ?: "segmented"
        require(mode == "legacy" || mode == "segmented") { "Invalid scan mode: $mode" }
        val passes = if (engine == null) listOf("cold", "warm") else listOf("cold")
        for (pass in passes) {
            val target = awaitEntryTarget() ?: recordInvalidEntry(pass, "entry-target-not-found")
            if (batchSnapshot(names)?.status != null) recordInvalidEntry(pass, "result-visible-before-click")
            val tap = "input tap ${target.centerX()} ${target.centerY()}"
            val peakBefore = peakResidentKiB()
            val started = SystemClock.elapsedRealtime()
            // Dispatch once. A late action may have already started a cold analysis.
            try {
                shell(tap)
            } catch (failure: Exception) {
                recordInvalidEntry(pass, "tap-dispatch-failed: ${failure.javaClass.simpleName}", started)
            }
            val deadline = started + 240_000L
            var firstCandidate: String? = null
            var firstReadyAt = 0L
            var finalStatus: String? = null
            var fullReadyAt = 0L
            val continueClicks = linkedMapOf<Int, Long>()
            while (SystemClock.elapsedRealtime() < deadline) {
                val snapshot = batchSnapshot(names)
                val observedAt = SystemClock.elapsedRealtime()
                if (snapshot?.status != null) {
                    if (firstCandidate == null && snapshot.candidate != null) {
                        firstCandidate = snapshot.candidate
                        firstReadyAt = observedAt
                    }
                    if (mode == "legacy" || snapshot.complete) {
                        finalStatus = snapshot.status
                        fullReadyAt = observedAt
                        break
                    }
                    val checked = snapshot.checked
                    if (snapshot.continueButton != null && checked != null &&
                        snapshot.total == manifest.size && checked in 1 until manifest.size &&
                        checked !in continueClicks
                    ) {
                        continueClicks[checked] = SystemClock.elapsedRealtime() - started
                        if (!snapshot.continueButton.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            recordInvalidEntry(pass, "continue-click-failed-at-$checked", started)
                        }
                    }
                }
                SystemClock.sleep(50)
            }
            val result = firstCandidate ?: recordInvalidEntry(pass, "no-actionable-fixture", started)
            val ocrStatus = finalStatus ?: recordInvalidEntry(pass, "scan-not-complete", started)
            val attempts = checkNotNull(
                Regex("本地识别 (\\d+) 张").find(ocrStatus)
            ).groupValues[1].toInt()
            val hits = Regex("复用缓存 (\\d+) 张").find(ocrStatus)?.groupValues?.get(1)?.toInt() ?: 0
            val peakAfter = peakResidentKiB()
            val segments = analysisSegments(started, fullReadyAt)
            if (segments.size != continueClicks.size + 1 ||
                segments.sumOf { it.attempts } != attempts || segments.sumOf { it.hits } != hits
            ) {
                recordInvalidEntry(pass, "analysis-log-disagrees-with-ui: $segments", started)
            }
            if (mode == "segmented" &&
                (segments.map { it.checked } != continueClicks.keys.toList() + manifest.size ||
                    segments.any { it.total != manifest.size })
            ) {
                recordInvalidEntry(pass, "analysis-log-disagrees-with-checked-counts: $segments", started)
            }
            assertEquals(manifest.size, attempts + hits)
            if (pass == "cold") {
                assertEquals(0, hits)
                if (mode == "segmented") assertTrue("冷轮必须点击继续扫描", continueClicks.isNotEmpty())
            } else {
                assertTrue("暖轮必须复用缓存", hits > 0)
            }
            println("[ocr-large-ui-benchmark] " + JSONObject()
                .put("phase", "measure").put("cacheState", pass).put("mode", mode)
                .put("candidateCount", manifest.size).put("firstCandidate", result)
                .put("textAssist", false)
                .put("pageElapsedMs", firstReadyAt - started)
                .put("fullScanMs", fullReadyAt - started)
                .put("analyzerMs", segments.sumOf { it.analyzerMs })
                .put("decodeMs", segments.sumOf { it.decodeNanos } / 1_000_000.0)
                .put("nativeRecognitionMs", segments.sumOf { it.recognitionNanos } / 1_000_000.0)
                .put("decodedCount", segments.sumOf { it.decoded })
                .put("ocrAttempts", attempts).put("cacheHits", hits)
                .put("processPeakBeforeClickKiB", peakBefore)
                .put("processPeakAtCompletionKiB", peakAfter)
                .put("continueClicks", JSONArray(continueClicks.map { (checked, elapsed) ->
                    JSONObject().put("checked", checked).put("elapsedMs", elapsed)
                }))
                .put("ocrStatus", ocrStatus))
            if (pass == "cold" && engine == null) {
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
