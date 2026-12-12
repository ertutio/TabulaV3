package com.tabula.v3

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.graphics.Rect
import android.net.Uri
import android.provider.MediaStore
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.tabula.v3.data.cleanup.StagedCleanupRules
import com.tabula.v3.data.cleanup.StagedSourceKey
import com.tabula.v3.data.intent.IntentVerdictCache
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.LocalImageRepository
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Calendar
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
 * The #112 96-photo fixture suite driven through 暂存清理 → 凑一批 on both revisions.
 * An enabled fixture checkbox gives time to first usable result. Completion is the final OCR
 * status (and 本地检查完成 on the segmented revision). Each new visible, enabled 继续扫描 action
 * is clicked once on detection, without an artificial delay between segments.
 */
@RunWith(AndroidJUnit4::class)
class IntentLargeBatchEntryUiTest {
    private val benchmark = IntentBatchPageBenchmark()

    @Before fun setUp() = benchmark.setUp()

    @After fun cleanUp() = benchmark.cleanUp()

    @Test fun measuresFirstUsableBatchOn96Fixtures() = benchmark.measureOriginal96()
}

/** Drives the actual page entry and scan actions for both benchmark suites. */
internal class IntentBatchPageBenchmark {

    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val testContext = ins.context
    private val inserted = mutableListOf<Uri>()
    private val prefs = com.tabula.v3.data.preferences.AppPreferences(ctx)

    fun setUp() {
        prefs.hasCompletedOnboarding = true
        prefs.hasAcknowledgedDisclaimer = true
        prefs.hasStagedCleanupSourceChoice = false
        prefs.stagedCleanupSourceKeys = emptySet()
        // 大字号/服务选择等不碰：本条不涉及辅助。
        clearVerdicts()
    }

    fun clearVerdicts() {
        IntentVerdictCache(
            ctx.getSharedPreferences("tabula_intent_verdicts", Context.MODE_PRIVATE)
        ).clear()
    }

    fun cleanUp() {
        inserted.forEach { runCatching { ctx.contentResolver.delete(it, null, null) } }
        inserted.clear()
    }

    private data class ManifestRow(
        val file: String, val savedDaysAgo: Int, val sha256: String
    )

    private fun loadManifestNames(): List<ManifestRow> {
        val raw = testContext.assets.open("intent_samples/perf_large_manifest.json")
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val root = JSONObject(raw)
        val files = root.getJSONArray("files")
        return (0 until files.length()).map { i ->
            val o = files.getJSONObject(i)
            ManifestRow(o.getString("file"), o.getInt("savedDaysAgo"), o.getString("sha256"))
        }
    }

    /** 把 assets 夹具插入指定来源目录（与页面来源键对齐）。 */
    private fun stageFixture(
        row: ManifestRow,
        displayName: String,
        old: Long,
        path: String,
        verifyContent: Boolean = false
    ): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, path)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values
        ) ?: error("无法插入 $displayName")
        inserted += uri
        val contentDigest = if (verifyContent) MessageDigest.getInstance("SHA-256") else null
        testContext.assets.open("intent_samples/${row.file}").use { asset ->
            val input = contentDigest?.let { DigestInputStream(asset, it) } ?: asset
            checkNotNull(ctx.contentResolver.openOutputStream(uri)).use { out -> input.copyTo(out) }
        }
        if (contentDigest != null) {
            check(contentDigest.toHex() == row.sha256) { "Fixture bytes disagree with manifest: ${row.file}" }
        }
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
        val selectableCount: Int?,
        val checked: Int?,
        val total: Int?,
        val complete: Boolean,
        val scanning: Boolean,
        val continueButton: AccessibilityNodeInfo?,
        val scanAllButton: AccessibilityNodeInfo?
    )

    private fun batchSnapshot(names: Set<String>): BatchSnapshot? {
        val root = ins.uiAutomation.rootInActiveWindow ?: return null
        if (root.packageName?.toString() != ctx.packageName) return null
        var status: String? = null
        var candidate: String? = null
        var selectableCount: Int? = null
        var progress: MatchResult? = null
        var complete = false
        var scanning = false
        var continueButton: AccessibilityNodeInfo? = null
        var scanAllButton: AccessibilityNodeInfo? = null
        val progressPattern = Regex("已检查 (\\d+) / (\\d+) 张")

        val selectablePattern = Regex("候选 (\\d+) 张")
        fun scan(node: AccessibilityNodeInfo?, insideCandidate: Boolean) {
            if (node == null || !node.isVisibleToUser) return
            val label = node.text?.toString()
            if (label?.startsWith("本地识别") == true || label == "查看检查详情") status = label
            if (label != null) progressPattern.find(label)?.let { progress = it }
            if (label != null) selectablePattern.matchEntire(label)?.let { selectableCount = it.groupValues[1].toInt() }
            if (label?.startsWith("本地检查完成") == true || label == "全部检查完成") complete = true
            if (label == "停止") scanning = true
            val nextSegment = label == "扫描下一段" || label == "继续扫描" // 已冻结的基线 APK 使用旧标签
            if (nextSegment || label == "扫完剩余照片" || label == "继续扫完") {
                val button = generateSequence(node) { it.parent }.take(5).firstOrNull {
                    it.isVisibleToUser && it.isEnabled && it.isClickable &&
                        it.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_CLICK }
                }
                if (nextSegment) continueButton = button else scanAllButton = button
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
            status, candidate, selectableCount, progress?.groupValues?.get(1)?.toInt(),
            progress?.groupValues?.get(2)?.toInt(), complete, scanning, continueButton, scanAllButton
        )
    }

    private fun awaitEntryTarget(): Rect? {
        val deadline = now() + 30_000L
        while (now() < deadline) {
            val target = find("按内容") ?: find("按整理目的凑一批")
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
        val total: Int?,
        val cache: CacheSegment?
    ) {
        fun toJson() = JSONObject()
            .put("checked", checked ?: JSONObject.NULL).put("total", total ?: JSONObject.NULL)
            .put("analyzerMs", analyzerMs).put("ocrAttempts", attempts).put("cacheHits", hits)
            .put("decodedCount", decoded).put("decodeNanos", decodeNanos)
            .put("recognitionNanos", recognitionNanos)
            .apply {
                cache?.let {
                    put("cacheCapacity", it.capacity).put("textAssist", it.assist)
                        .put("candidateDigest", it.digest)
                        .put("cachedBefore", it.before).put("cachedAfter", it.after)
                        .put("cacheAdded", it.added).put("cacheEvicted", it.evicted)
                }
            }
    }

    private data class CacheSegment(
        val capacity: Int,
        val assist: Boolean,
        val digest: String,
        val before: Int,
        val after: Int,
        val added: Int,
        val evicted: Int
    )

    private fun analysisSegments(started: Long, readyAt: Long): List<AnalysisSegment> {
        val pattern = Regex(
            "finished=(\\d+) analyzerMs=(\\d+) attempts=(\\d+) hits=(\\d+) " +
                "decoded=(\\d+) decodeNanos=(\\d+) recognitionNanos=(\\d+)" +
                "(?: checked=(\\d+) total=(\\d+))?" +
                "(?: cacheCapacity=(\\d+) assist=(true|false) candidateDigest=([0-9a-f]{64}) " +
                "cachedBefore=(\\d+) cachedAfter=(\\d+) cacheAdded=(\\d+) cacheEvicted=(\\d+))?"
        )
        return shell("logcat -d --pid=${android.os.Process.myPid()} -s IntentBatchBenchmark:I")
            .lineSequence()
            .mapNotNull(pattern::find)
            .filter { it.groupValues[1].toLong() in started..readyAt }
            .map {
                val fields = it.groupValues
                val cache = fields[10].toIntOrNull()?.let { capacity ->
                    CacheSegment(
                        capacity, fields[11].toBooleanStrict(), fields[12],
                        fields[13].toInt(), fields[14].toInt(), fields[15].toInt(), fields[16].toInt()
                    )
                }
                AnalysisSegment(
                    fields[2].toLong(), fields[3].toInt(), fields[4].toInt(), fields[5].toInt(),
                    fields[6].toLong(), fields[7].toLong(), fields[8].toIntOrNull(),
                    fields[9].toIntOrNull(), cache
                )
            }
            .toList()
    }

    private fun peakResidentKiB(): Long =
        Regex("(?m)^VmHWM:\\s+(\\d+)\\s+kB$")
            .find(File("/proc/self/status").readText())
            ?.groupValues?.get(1)?.toLong()
            ?: error("VmHWM missing from /proc/self/status")

    fun launchActivity(): Activity {
        val intent = android.content.Intent(ctx, MainActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return ins.startActivitySync(intent)
    }

    private fun awaitAppReady() {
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
            if (find("外观") == null && find("换来源") != null) break
            android.os.SystemClock.sleep(250)
        }
        android.os.SystemClock.sleep(800)
        waitForTextContaining("换来源")
    }

    fun measureOriginal96() {
        val manifest = loadManifestNames()
        assertEquals(96, manifest.size)
        val sample = InstrumentationRegistry.getArguments().getString("intentScanSample") ?: "standalone"
        require(sample.matches(Regex("[A-Za-z0-9-]+"))) { "Invalid sample id: $sample" }
        val path = "DCIM/LargeEntry-Bench-$sample/"
        val names = manifest.map { it.file }.toSet()
        // 先清掉上一次运行可能残留的同名夹具
        inserted.forEach { runCatching { ctx.contentResolver.delete(it, null, null) } }
        inserted.clear()
        val uris = manifest.mapIndexed { index, row ->
            val old = System.currentTimeMillis() / 1000 - row.savedDaysAgo * 86_400L + index
            stageFixture(row, row.file, old, path)
        }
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

        launchActivity()
        awaitAppReady()
        openStagedCleanupCandidates()

        val mode = InstrumentationRegistry.getArguments().getString("intentScanMode") ?: "segmented"
        require(mode == "legacy" || mode == "segmented") { "Invalid scan mode: $mode" }
        for (pass in listOf("cold", "warm")) {
            printMetric(measurePass(pass, mode, manifest.size, names).row)
            if (pass == "cold") backToStagedCleanup()
        }
    }

    private data class PairedFixture(
        val names: Set<String>,
        val fixtureDigest: String,
        val expectedCandidateDigest: String
    )

    private fun MessageDigest.toHex(): String =
        digest().joinToString("") { "%02x".format(Locale.ROOT, it) }

    fun stageLabeledFixtures(files: Set<String>): Set<String> = stagePairedFixture(files.size, files).names

    private fun stagePairedFixture(candidateCount: Int, files: Set<String>? = null): PairedFixture {
        val all = loadManifestNames()
        check(all.size == 96 && all.map { it.file }.toSet().size == all.size)
        // When Android assigns the same insertion timestamp to several images, break filename bias.
        val manifest = if (files == null) all else all.filter { it.file in files }.sortedBy { it.sha256 }
        if (files != null) check(manifest.map { it.file }.toSet() == files)
        val path = "Pictures/Screenshots/Capacity-${UUID.randomUUID()}/"
        val source = StagedSourceKey("external_primary", path.trimEnd('/').lowercase(Locale.ROOT))
        val anchorSeconds = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 12)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis / 1000L
        val expectedByUri = linkedMapOf<Uri, String>()
        val fixtureDescriptors = mutableMapOf<String, String>()
        repeat(candidateCount) { index ->
            val asset = manifest[index % manifest.size]
            val name = "bench-%04d-%s".format(Locale.ROOT, index, asset.file)
            val offset = index - asset.savedDaysAgo * 86_400L
            val uri = stageFixture(asset, name, anchorSeconds + offset, path, verifyContent = true)
            check(expectedByUri.put(uri, name) == null) { "Repeated MediaStore URI: $uri" }
            fixtureDescriptors[name] = "$name|${asset.sha256}|$offset\n"
        }
        val repo = LocalImageRepository(ctx)
        val deadline = now() + 120_000L
        var selected = emptyList<ImageFile>()
        while (now() < deadline) {
            val indexed = runBlocking { repo.loadAllData().allImages }
            selected = StagedCleanupRules.select(
                allImages = indexed,
                sources = listOf(source),
                nowMillis = System.currentTimeMillis()
            ).allCandidateImages
            if (selected.size >= candidateCount) break
            SystemClock.sleep(1000)
        }
        check(
            selected.size == candidateCount && selected.associate { it.uri to it.displayName } == expectedByUri
        ) {
            "Selected staged source does not match the $candidateCount MediaStore fixtures " +
                "(selected=${selected.size}, unknown=${selected.count { it.uri !in expectedByUri }})"
        }
        prefs.hasStagedCleanupSourceChoice = true
        prefs.stagedCleanupSourceKeys = setOf("${source.volumeName}|${source.relativePath}")
        val fixtureDigest = MessageDigest.getInstance("SHA-256")
        val expectedDigest = MessageDigest.getInstance("SHA-256")
        selected.forEach { image ->
            fixtureDigest.update(fixtureDescriptors.getValue(image.displayName).toByteArray(Charsets.UTF_8))
            val fingerprint = IntentVerdictCache.mediaFingerprint(
                image.volumeName, image.id, image.size, image.dateModified
            )
            expectedDigest.update("$fingerprint|${image.dateAdded}\n".toByteArray(Charsets.UTF_8))
        }
        return PairedFixture(expectedByUri.values.toSet(), fixtureDigest.toHex(), expectedDigest.toHex())
    }

    fun compareScanAll(
        prepareColdPass: () -> Unit,
        scrollTo: (Activity, Int) -> Unit,
        readResult: (String, Set<String>) -> Map<String, String>
    ) {
        val fixture = stagePairedFixture(96)
        val order = InstrumentationRegistry.getArguments().getString("intentScanAllOrder") ?: "manual,auto"
        check(order in setOf("manual,auto", "auto,manual"))
        // Finishing the Activity also discards the previous in-memory paused session.
        val completeRows = File(ctx.filesDir, "intent-scan-all-complete.jsonl")
        completeRows.writeText("")
        val results = order.split(",").associateWith { label ->
            clearVerdicts()
            prepareColdPass()
            val activity = launchActivity()
            try {
                awaitAppReady()
                openStagedCleanupCandidates()
                val mode = if (label == "auto") "scan-all" else "segmented"
                val measure = measurePass("cold", mode, 96, fixture.names, compareScanAll = true)
                val classifications = readResult(label, fixture.names)
                val result = completedResult(activity, fixture.names, classifications, scrollTo)
                val classificationDigest = MessageDigest.getInstance("SHA-256")
                classifications.toSortedMap().forEach { (name, classification) ->
                    classificationDigest.update("$name|$classification\n".toByteArray(Charsets.UTF_8))
                }
                val row = measure.row.put("path", label)
                    .put("fixtureDigest", fixture.fixtureDigest)
                    .put("verdictCount", classifications.size)
                    .put("verdictDigest", classificationDigest.toHex())
                    .put("rankedNames", JSONArray(result.rankedNames))
                    .put("tierSummary", result.tierSummary)
                    .put("protectedSummary", result.protectedSummary)
                println("[intent-scan-all-ui] $row")
                // Preserve all synthetic labels independently of the per-line logcat limit.
                row.put("allVerdicts", JSONObject(classifications.toSortedMap()))
                completeRows.appendText("$row\n")
                result
            } finally {
                finishActivity(activity)
            }
        }
        assertEquals(results.getValue("manual"), results.getValue("auto"))
    }

    fun compareFirstPublication(
        scrollTo: (Activity, Int) -> Unit,
        configure: (Boolean, Long) -> Unit,
        readResult: (String, Set<String>, Long) -> Map<String, String>
    ) {
        val fixture = stagePairedFixture(96)
        val nowMillis = System.currentTimeMillis()
        val rows = File(ctx.filesDir, "intent-first-publication.jsonl")
        rows.writeText("")
        for (order in listOf(listOf("base", "cand"), listOf("cand", "base"))) {
            val results = order.associateWith { variant ->
                clearVerdicts()
                configure(variant == "cand", nowMillis)
                val activity = launchActivity()
                try {
                    awaitAppReady()
                    openStagedCleanupCandidates()
                    val measure = measurePass("cold", "scan-all", 96, fixture.names, compareScanAll = true)
                    assertEquals("One engine invocation per decoded fixture", 96, measure.row.getInt("decodedCount"))
                    assertTrue("The first real checkbox must have a positive candidate count",
                        measure.row.getInt("firstSelectableCount") > 0)
                    val sample = "${order.joinToString("-")}-$variant"
                    val classifications = readResult(sample, fixture.names, nowMillis)
                    val result = completedResult(activity, fixture.names, classifications, scrollTo)
                    val row = measure.row.put("variant", variant)
                        .put("order", order.joinToString(","))
                        .put("decisionTimeMillis", nowMillis)
                        .put("fixtureDigest", fixture.fixtureDigest)
                        .put("allVerdicts", JSONObject(classifications.toSortedMap()))
                        .put("rankedNames", JSONArray(result.rankedNames))
                        .put("tierSummary", result.tierSummary)
                        .put("protectedSummary", result.protectedSummary)
                    rows.appendText("$row\n")
                    result
                } finally {
                    finishActivity(activity)
                }
            }
            assertEquals(results.getValue("base"), results.getValue("cand"))
        }
    }

    private data class CompletedResult(
        val rankedNames: List<String>,
        val tierSummary: String,
        val protectedSummary: String,
        val classifications: Map<String, String>
    )

    /**
     * Read the live button and its new state, not a cached Text child. In particular,
     * expanding the uncertain group can leave the old title attached to new rows in
     * UiAutomation. Never tap a second time or fall back to a stale screen coordinate.
     * Both callers run after the timed interval.
     */
    private fun clickAndRead(label: String, read: (Set<String>) -> String?): String? {
        ins.waitForIdleSync()
        if (android.os.Build.VERSION.SDK_INT >= 33) ins.uiAutomation.clearCache()
        val button = find(label)?.takeIf { it.isVisibleToUser && it.isEnabled && it.isClickable }
        if (button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) != true) return null
        val deadline = SystemClock.elapsedRealtime() + 5_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            ins.waitForIdleSync()
            if (android.os.Build.VERSION.SDK_INT >= 33) ins.uiAutomation.clearCache()
            read(screenTexts())?.let { return it }
            SystemClock.sleep(50)
        }
        return null
    }

    private fun completedResult(
        activity: Activity,
        names: Set<String>,
        classifications: Map<String, String>,
        scrollTo: (Activity, Int) -> Unit
    ): CompletedResult {
        val seenNames = mutableSetOf<String>()
        var tierSummary: String? = null
        var protectedSummary = ""
        val observedRows = mutableListOf<List<String>>()
        repeat(names.size + 2) { position ->
            scrollTo(activity, position)
            if (android.os.Build.VERSION.SDK_INT >= 33) ins.uiAutomation.clearCache()
            val action = screenTexts().firstOrNull { it.startsWith("查看待确认照片（") }
            if (action != null && find(action)?.isVisibleToUser == true) {
                clickAndRead(action) { labels -> labels.firstOrNull { it == "收起待确认照片" } }
                    ?: error("Could not expand pending rows at index $position")
            }
            val root = checkNotNull(ins.uiAutomation.rootInActiveWindow)
            val rowsInViewport = mutableListOf<Pair<Int, String>>()
            fun visit(node: AccessibilityNodeInfo?) {
                if (node == null) return
                val label = node.text?.toString().orEmpty()
                if (node.isVisibleToUser) {
                    if (label.startsWith("本轮：推荐") || label.startsWith("推荐清理 ")) tierSummary = label
                    if (label.startsWith("已排除 ")) protectedSummary = label
                }
                val name = node.contentDescription?.toString()
                val row = if (name in names) node.parent else null
                if (row?.isClickable == true && row.isVisibleToUser) {
                    val rowBounds = Rect().also(row::getBoundsInScreen)
                    val listBounds = row.parent?.let { Rect().also(it::getBoundsInScreen) }
                    if (listBounds != null && !listBounds.isEmpty) {
                        // LazyColumn may expose a clipped or recycled edge node while scrolling.
                        // Read the name and position only from a fully visible row and its own thumbnail.
                        val thumbnail = Rect().also(node::getBoundsInScreen)
                        if (rowBounds.top > listBounds.top && rowBounds.bottom < listBounds.bottom &&
                            !thumbnail.isEmpty && rowBounds.contains(thumbnail)
                        ) rowsInViewport += rowBounds.top to checkNotNull(name)
                    }
                }
                for (index in 0 until node.childCount) visit(node.getChild(index))
            }
            visit(root)
            val frame = rowsInViewport.sortedBy { it.first }.map { it.second }
            if (frame.isNotEmpty() && observedRows.lastOrNull() != frame) observedRows += frame
            seenNames += frame
            val tiers = tierSummary
            val expectedCount = tiers?.let { text ->
                Regex("\\d+").findAll(text).sumOf { it.value.toInt() }
            }
            // The footer can be exposed while the last thumbnail is still clipped. Keep
            // scrolling until every advertised row has been seen fully inside the viewport.
            if (tiers != null && expectedCount != null && seenNames.size >= expectedCount && protectedSummary.isNotEmpty()) {
                assertTrue("The fixture must exercise ranked candidates", expectedCount > 0)
                assertEquals("Every ranked candidate must be read from the list: $observedRows", expectedCount, seenNames.size)
                // 部分可见的行可能稍后才出现在无障碍树中。用同屏上下关系拼出顺序，
                // 只有每一步都能唯一确定下一行时才接受结果。
                val predecessors = seenNames.associateWith { mutableSetOf<String>() }.toMutableMap()
                for (observed in observedRows) {
                    for ((above, below) in observed.zipWithNext()) predecessors.getValue(below).add(above)
                }
                val rankedNames = mutableListOf<String>()
                while (predecessors.isNotEmpty()) {
                    val next = predecessors.filterValues { it.isEmpty() }.keys.singleOrNull()
                        ?: error("Ambiguous or inconsistent on-screen order: $observedRows")
                    rankedNames += next
                    predecessors.remove(next)
                    predecessors.values.forEach { it.remove(next) }
                }
                return CompletedResult(rankedNames, tiers, protectedSummary, classifications)
            }
            if (expectedCount != null && position >= expectedCount + 1) {
                error("Incomplete ranked list (${seenNames.size}/$expectedCount): $tiers $observedRows")
            }
        }
        error("Incomplete ranked list after scrolling: ${seenNames.size} rows, $tierSummary, $observedRows")
    }

    fun measurePaired(order: String?, candidateCount: Int?, setCapacity: (Int?) -> Unit) {
        val rows = File(ctx.filesDir, "intent-cache-page-rows.jsonl")
        var sample: Char? = null
        var capacity: Int? = null
        var step = "stage"
        fun writeRow(row: JSONObject) {
            row.put("sample", sample?.toString() ?: JSONObject.NULL)
                .put("cacheCapacity", capacity ?: JSONObject.NULL)
                .put("candidateCount", candidateCount ?: JSONObject.NULL)
            rows.appendText(row.toString() + "\n", Charsets.UTF_8)
            val short = JSONObject(row.toString())
            (short.remove("segments") as? JSONArray)?.let { short.put("segmentCount", it.length()) }
            printMetric(short)
        }
        try {
            rows.writeText("", Charsets.UTF_8)
            require(order != null && (order == "AB" || order == "BA")) { "intentCapacityOrder must be AB or BA" }
            require(candidateCount != null && (candidateCount == 96 || candidateCount == 410 || candidateCount == 1000)) {
                "intentCapacityCandidates must be 96, 410 or 1000"
            }
            val fixture = stagePairedFixture(candidateCount)
            for (label in order) {
                sample = label
                val limit = if (label == 'A') 400 else 1200
                capacity = limit
                step = "setup"
                clearVerdicts()
                setCapacity(limit)
                val activity = launchActivity()
                try {
                    awaitAppReady()
                    openStagedCleanupCandidates()
                    writeRow(JSONObject().put("phase", "setup").put("mode", "segmented")
                        .put("textAssist", false).put("entry", "staged-cleanup -> intent-batch")
                        .put("fixtureDigest", fixture.fixtureDigest))
                    var coldCacheAfter = 0
                    for (pass in listOf("cold", "warm")) {
                        step = pass
                        val measure = measurePass(pass, "segmented", candidateCount, fixture.names, limit)
                        val cache = checkNotNull(measure.cache)
                        check(cache.digest == fixture.expectedCandidateDigest) {
                            "Actual analyzer candidates differ from staged order or metadata: " +
                                "expected=${fixture.expectedCandidateDigest}, actual=${cache.digest}"
                        }
                        if (pass == "cold") {
                            coldCacheAfter = cache.after
                        } else {
                            check(cache.before == coldCacheAfter) {
                                "Warm reopen began with ${cache.before} entries after cold left $coldCacheAfter"
                            }
                        }
                        writeRow(measure.row.put("fixtureDigest", fixture.fixtureDigest))
                        if (pass == "cold") backToStagedCleanup()
                    }
                } finally {
                    finishActivity(activity)
                }
            }
        } catch (failure: Throwable) {
            val invalid = JSONObject()
                .put("phase", "invalid-entry").put("cacheState", step)
                .put("reason", (failure.message ?: failure.javaClass.simpleName).take(1600))
            try {
                writeRow(invalid)
            } catch (recordFailure: Exception) {
                failure.addSuppressed(recordFailure)
                printMetric(invalid)
            }
            throw failure
        } finally {
            setCapacity(null)
        }
    }

    fun finishActivity(activity: Activity) {
        ins.runOnMainSync { activity.finish() }
        val deadline = now() + 15_000L
        while (now() < deadline) {
            var destroyed = false
            ins.runOnMainSync {
                destroyed = ActivityLifecycleMonitorRegistry.getInstance()
                    .getLifecycleStageOf(activity) == Stage.DESTROYED
            }
            if (destroyed) return
            SystemClock.sleep(50)
        }
        error("Activity did not reach DESTROYED before changing cache capacity")
    }

    private data class MeasurementCache(val digest: String, val before: Int, val after: Int)

    private data class Measurement(val row: JSONObject, val cache: MeasurementCache?)

    private fun measurePass(
        pass: String,
        mode: String,
        candidateCount: Int,
        names: Set<String>,
        capacity: Int? = null,
        compareScanAll: Boolean = false
    ): Measurement {
        fun reject(reason: String, started: Long? = null): Nothing {
            if (capacity == null) recordInvalidEntry(pass, reason, started)
            val elapsed = started?.let { SystemClock.elapsedRealtime() - it }
            error("$reason (elapsedMs=$elapsed, screen=${screenTexts()})")
        }
        val target = awaitEntryTarget() ?: reject("entry-target-not-found")
        if (batchSnapshot(names)?.status != null) reject("result-visible-before-click")
        val tap = "input tap ${target.centerX()} ${target.centerY()}"
        val peakBefore = peakResidentKiB()
        val started = SystemClock.elapsedRealtime()
        // Dispatch once. A late action may have already started a cold analysis.
        try {
            shell(tap)
        } catch (failure: Exception) {
            reject("tap-dispatch-failed: ${failure.javaClass.simpleName}", started)
        }
        val deadline = started + if (capacity == null) 240_000L else 1_200_000L
        // These historical checks compare all ranked rows, so enter the list explicitly.
        // The card entry has its own first-actionable measurement.
        if (compareScanAll) {
            check(tapByBounds("整理选项")) { "Options menu missing after entering content cleanup" }
            check(tapByBounds("切换到列表浏览")) { "Ranked list unavailable" }
        }
        var firstCandidate: String? = null
        var firstReadyAt = 0L
        var firstSelectableCount: Int? = null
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
                    firstSelectableCount = snapshot.selectableCount
                }
                if (!snapshot.scanning && (mode == "legacy" || snapshot.complete)) {
                    finalStatus = snapshot.status
                    fullReadyAt = observedAt
                    break
                }
                val checked = snapshot.checked
                val nextButton = if (mode == "scan-all") snapshot.scanAllButton else snapshot.continueButton
                if (nextButton != null && checked != null &&
                    snapshot.total == candidateCount && checked in 1 until candidateCount &&
                    checked !in continueClicks
                ) {
                    continueClicks[checked] = SystemClock.elapsedRealtime() - started
                    if (compareScanAll) {
                        check(snapshot.scanAllButton != null && snapshot.continueButton != null) {
                            "Both continuation actions must be enabled at a checkpoint"
                        }
                    }
                    if (!nextButton.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        reject("continue-click-failed-at-$checked", started)
                    }
                }
            }
            SystemClock.sleep(50)
        }
        val result = firstCandidate ?: reject("no-actionable-fixture", started)
        val observedStatus = finalStatus ?: reject("scan-not-complete", started)
        val ocrStatus = if (observedStatus == "查看检查详情") {
            clickAndRead(observedStatus) { labels ->
                if ("收起检查详情" in labels) labels.firstOrNull { it.startsWith("本地识别 ") } else null
            } ?: reject("ocr-status-not-visible-in-details", started)
        } else observedStatus
        val attempts = Regex("本地识别 (\\d+) 张").find(ocrStatus)
            ?.groupValues?.get(1)?.toInt() ?: reject("invalid-ocr-status: $ocrStatus", started)
        val hits = Regex("复用缓存 (\\d+) 张").find(ocrStatus)?.groupValues?.get(1)?.toInt() ?: 0
        val peakAfter = peakResidentKiB()
        val logDeadline = SystemClock.elapsedRealtime() + 3_000L
        var segments = analysisSegments(started, SystemClock.elapsedRealtime())
        while (segments.sumOf { it.attempts + it.hits } < attempts + hits &&
            SystemClock.elapsedRealtime() < logDeadline
        ) {
            SystemClock.sleep(50)
            segments = analysisSegments(started, SystemClock.elapsedRealtime())
        }
        if ((!compareScanAll && segments.size != continueClicks.size + 1) ||
            segments.sumOf { it.attempts } != attempts || segments.sumOf { it.hits } != hits
        ) {
            reject("analysis-log-disagrees-with-ui: $segments", started)
        }
        if (!compareScanAll && mode == "segmented" &&
            (segments.map { it.checked } != continueClicks.keys.toList() + candidateCount ||
                segments.any { it.total != candidateCount })
        ) {
            reject("analysis-log-disagrees-with-checked-counts: $segments", started)
        }
        if (compareScanAll) {
            assertEquals(listOf(24, 48, 72, 96), segments.map { it.checked })
            assertTrue(segments.all { it.total == 96 && it.attempts == 24 && it.hits == 0 })
            assertEquals(
                if (mode == "scan-all") listOf(24) else listOf(24, 48, 72),
                continueClicks.keys.toList()
            )
            assertTrue("First actionable result must precede completion", firstReadyAt in started until fullReadyAt)
            assertTrue("Native OCR must run", segments.sumOf { it.recognitionNanos } > 0)
        }
        assertEquals(candidateCount, attempts + hits)
        if (pass == "cold") {
            assertEquals(0, hits)
            if (mode == "segmented") assertTrue("冷轮必须点击继续扫描", continueClicks.isNotEmpty())
        } else {
            assertTrue("暖轮必须复用缓存", hits > 0)
        }
        val row = JSONObject()
            .put("phase", "measure").put("cacheState", pass).put("mode", mode)
            .put("candidateCount", candidateCount).put("firstCandidate", result)
            .put("firstSelectableCount", firstSelectableCount)
            .put("textAssist", false)
            .put("pageElapsedMs", firstReadyAt - started)
            .put("fullScanMs", fullReadyAt - started)
            .put("analyzerMs", segments.sumOf { it.analyzerMs })
            .put("decodeMs", segments.sumOf { it.decodeNanos } / 1_000_000.0)
            .put("nativeRecognitionMs", segments.sumOf { it.recognitionNanos } / 1_000_000.0)
            .put("decodedCount", segments.sumOf { it.decoded })
            .put("ocrAttempts", attempts).put("cacheHits", hits)
            .put("totalClicks", continueClicks.size + 1 + if (compareScanAll) 2 else 0)
            .put("processPeakBeforeClickKiB", peakBefore)
            .put("processPeakAtCompletionKiB", peakAfter)
            .put("continueClicks", JSONArray(continueClicks.map { (checked, elapsed) ->
                JSONObject().put("checked", checked).put("elapsedMs", elapsed)
            }))
            .put("ocrStatus", ocrStatus)
        if (compareScanAll) row.put("segments", JSONArray(segments.map(AnalysisSegment::toJson)))
        val resultCache = if (capacity != null) {
            val cache = segments.map { it.cache ?: reject("missing-capacity-diagnostics", started) }
            val digest = cache.first().digest
            if (cache.any { it.capacity != capacity || it.assist || it.digest != digest }) {
                reject("analysis-log-disagrees-with-capacity-assist-or-candidates", started)
            }
            if (cache.zipWithNext().any { (previous, next) -> previous.after != next.before } ||
                cache.any { it.before !in 0..capacity || it.after !in 0..capacity ||
                    it.before + it.added - it.evicted != it.after }
            ) {
                reject("analysis-log-disagrees-with-cache-accounting: $cache", started)
            }
            if (pass == "cold" && cache.first().before != 0) {
                reject("cold-cache-was-not-empty: ${cache.first().before}", started)
            }
            if (pass == "warm" && (cache.first().before == 0 || hits > cache.first().before)) {
                reject("warm-cache-disagrees-with-hits: ${cache.first().before} entries, $hits hits", started)
            }
            val previousChecked = listOf(0) + segments.map { checkNotNull(it.checked) }.dropLast(1)
            if (segments.zip(previousChecked).any { (segment, before) ->
                    segment.checked != before + segment.attempts + segment.hits
                }
            ) {
                reject("segment-ocr-and-hits-disagree-with-checked-counts", started)
            }
            row.put("checkedCount", segments.last().checked)
                .put("candidateDigest", digest)
                .put("cachedBefore", cache.first().before).put("cachedAfter", cache.last().after)
                .put("cacheAdded", cache.sumOf { it.added }).put("cacheEvicted", cache.sumOf { it.evicted })
                .put("segments", JSONArray(segments.map(AnalysisSegment::toJson)))
            MeasurementCache(digest, cache.first().before, cache.last().after)
        } else {
            null
        }
        return Measurement(row, resultCache)
    }

    private fun backToStagedCleanup() {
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

    private fun printMetric(row: JSONObject) = println("[ocr-large-ui-benchmark] $row")
}
