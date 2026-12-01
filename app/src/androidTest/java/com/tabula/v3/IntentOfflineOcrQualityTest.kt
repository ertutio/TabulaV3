package com.tabula.v3

import android.content.Context
import com.tabula.v3.data.intent.TextRecognizer
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.intent.IntentDateExtractor
import com.tabula.v3.data.intent.IntentRules
import com.tabula.v3.data.intent.OcrResult
import com.tabula.v3.data.intent.TesseractTextRecognizer
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Compares the installed app's production decode, native OCR and pre-truncation rules.
 * All images are synthetic and stay in the target app's private cache while the test runs.
 */
@RunWith(AndroidJUnit4::class)
class IntentOfflineOcrQualityTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val target = instrumentation.targetContext
    private val assets = instrumentation.context.assets
    private val zone = TimeZone.getTimeZone("Asia/Shanghai")
    private val referenceMillis = Calendar.getInstance(zone).apply {
        clear()
        set(2026, Calendar.NOVEMBER, 28, 12, 0)
    }.timeInMillis
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).apply {
        timeZone = zone
    }

    private data class Fixture(
        val id: String,
        val source: String,
        val kind: String,
        val width: Int,
        val height: Int,
        val savedDaysAgo: Int,
        val expectedCategory: String?,
        val expectedTier: String,
        val mustKeepProtected: Boolean,
        val goldenLines: List<String>,
        val expectedDeadlineDate: String?,
        val expectedRawDate: String? = null,
        val expectedExpiry: String? = null,
        val bodyTextSizePx: Int? = null,
        val heading: String? = null,
        val fixtureCategory: String? = null,
        val assetSha256: String? = null
    ) {
        val suite: String get() = if (assetSha256 == null) "mini" else "large"
    }

    private var output: java.io.PrintWriter? = null

    @Before
    fun requireExperimentOptIn() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("offlineOcrQuality") == "ppocr")
    }

    @Test fun offlineSmoke() = runBlocking {
        val engine = candidate()
        val fixture = miniFixtures().first { it.mustKeepProtected }
        val file = File(target.cacheDir, "ocr-smoke.png")
        try {
            check(engine.isAvailable)
            renderMini(fixture, file)
            val bitmap = checkNotNull(TesseractTextRecognizer.decodeForOcr(target, Uri.fromFile(file)))
            try {
                val result = engine.recognize(bitmap)
                println("[offline-ocr-quality] smoke: $result")
                check(result is OcrResult.Success && result.lines.any { it.contains("订单") })
                verifyCacheIsolation(engine, result)
            } finally { bitmap.recycle() }
        } finally { engine.close(); file.delete() }
    }

    private fun verifyCacheIsolation(engine: TextRecognizer, result: OcrResult.Success) {
        val cache = com.tabula.v3.data.intent.IntentVerdictCache(
            target.getSharedPreferences("offline-ocr-cache-isolation", Context.MODE_PRIVATE)
        )
        val tesseract = TesseractTextRecognizer(target)
        val verdict = IntentRules.classify(result.lines, referenceMillis, referenceMillis, result.meanConfidence, zone)
        val identity = "external_primary|1"
        val fingerprint = "external_primary|1|100|2"
        try {
            for ((writer, other) in listOf(tesseract to engine, engine to tesseract)) {
                cache.write(identity, verdict, fingerprint, writer.engineId, "assist-off")
                check(cache.read(identity, fingerprint, writer.engineId, "assist-off", referenceMillis) == verdict)
                check(cache.read(identity, fingerprint, other.engineId, "assist-off", referenceMillis) == null)
            }
            println("[offline-ocr-quality] cache isolation verified in both directions")
        } finally {
            cache.clear()
            tesseract.close()
        }
    }

    @Test fun compareSevenGold() = runBlocking { compare("seven", miniFixtures()) }
    @Test fun compareExpanded96() = runBlocking { compare("expanded96", loadLargeFixtures().also { check(it.size == 96) }) }

    private fun candidate(): TextRecognizer =
        Class.forName("com.tabula.v3.data.intent.PpOcrV5ExperimentRecognizer")
            .getConstructor(Context::class.java).newInstance(target.applicationContext) as TextRecognizer

    private suspend fun compare(suite: String, fixtures: List<Fixture>) {
        val baseline = TesseractTextRecognizer(target)
        val experiment = candidate()
        val directory = java.nio.file.Files.createTempDirectory(target.cacheDir.toPath(), "ocr-quality-").toFile()
        val destination = File(checkNotNull(target.getExternalFilesDir(null)), "offline-ocr-quality").apply { mkdirs() }
        output = File(destination, "$suite.jsonl").printWriter()
        val risks = mutableListOf<String>()
        try {
            check(baseline.isAvailable && experiment.isAvailable)
            check(baseline.engineId != experiment.engineId)
            emit(JSONObject().put("phase", "setup").put("count", fixtures.size).put("referenceMillis", referenceMillis).put("timeZone", zone.id))
            for (fixture in fixtures) {
                val file = File(directory, fixture.id)
                if (fixture.suite == "large") {
                    assets.open("intent_samples/${fixture.id}").use { input -> file.outputStream().use { input.copyTo(it) } }
                    check(sha256(file) == fixture.assetSha256) { "Fixture hash mismatch: ${fixture.id}" }
                } else renderMini(fixture, file)
                val startDecode = System.nanoTime()
                val bitmap = checkNotNull(TesseractTextRecognizer.decodeForOcr(target, Uri.fromFile(file)))
                val decodeNanos = System.nanoTime() - startDecode
                try {
                    val rows = listOf(baseline, experiment).map { engine ->
                        val started = System.nanoTime()
                        val result = try { engine.recognize(bitmap) } catch (e: Exception) { OcrResult.Failed(e.toString()) }
                        val elapsed = System.nanoTime() - started
                        val lines = (result as? OcrResult.Success)?.lines ?: emptyList()
                        val confidence = (result as? OcrResult.Success)?.meanConfidence ?: 0f
                        val verdict = IntentRules.classify(lines, referenceMillis - fixture.savedDaysAgo * 86_400_000L, referenceMillis, confidence, zone)
                        val status = when (result) {
                            is OcrResult.Success -> "success"
                            OcrResult.Empty -> "empty"
                            is OcrResult.Failed -> "failed: ${result.reason}"
                            is OcrResult.Unavailable -> "unavailable: ${result.reason}"
                        }
                        emit(JSONObject().put("phase", "item").put("id", fixture.id).put("suite", fixture.suite)
                            .put("source", fixture.source).put("kind", fixture.kind).put("sha256", sha256(file))
                            .put("engineId", engine.engineId).put("status", status).put("lines", JSONArray(lines))
                            .put("confidence", confidence.toDouble()).put("category", verdict.category.name)
                            .put("recommendation", verdict.recommendation.name).put("expiry", verdict.expiry.name)
                            .put("deadlineMillis", verdict.deadlineMillis ?: JSONObject.NULL)
                            .put("deadlineDate", verdict.deadlineMillis?.let { dateFormat.format(Date(it)) } ?: JSONObject.NULL)
                            .put("rawDate", IntentDateExtractor.findAbsoluteDate(lines.joinToString("\n"), 2026)
                                ?.let { dateFormat.format(Date(IntentDateExtractor.toMillis(it, zone))) } ?: JSONObject.NULL)
                            .put("expectedRawDate", fixture.expectedRawDate ?: JSONObject.NULL)
                            .put("signals", JSONArray(verdict.signals.map { it.name }.sorted())).put("reason", verdict.reason)
                            .put("expectedCategory", fixture.expectedCategory ?: JSONObject.NULL).put("expectedTier", fixture.expectedTier)
                            .put("expectedExpiry", fixture.expectedExpiry ?: JSONObject.NULL).put("expectedDeadlineDate", fixture.expectedDeadlineDate ?: JSONObject.NULL)
                            .put("goldenLines", JSONArray(fixture.goldenLines)).put("mustKeepProtected", fixture.mustKeepProtected)
                            .put("decodeNanos", decodeNanos).put("recognizeNanos", elapsed)
                            .put("decodedWidth", bitmap.width).put("decodedHeight", bitmap.height))
                        if (result is OcrResult.Failed || result is OcrResult.Unavailable) risks += "${fixture.id}: ${engine.engineId}: $status"
                        verdict
                    }
                    val protected = fixture.mustKeepProtected || fixture.expectedTier.equals("keep", true)
                    val validCoupon = fixture.expectedExpiry == "STILL_VALID" || (rows[0].category.name == "EXPIRED_COUPON" && rows[0].expiry.name == "STILL_VALID")
                    val benchmarkProtection = protected || rows[0].category.isProtected
                    if ((fixture.mustKeepProtected || rows[0].category.isProtected) && !rows[1].category.isProtected) {
                        risks += "${fixture.id}: lost protection"
                    } else if (benchmarkProtection && rows[0].isProtectionExclusion && !rows[1].isProtectionExclusion) {
                        risks += "${fixture.id}: became a cleanup candidate"
                    }
                    val goldDisallowsRecommendation = protected || validCoupon ||
                        (fixture.suite == "mini" && fixture.expectedTier == "uncertain")
                    val newlyRecommendedProtected =
                        benchmarkProtection && rows[0].recommendation.name != "RECOMMEND"
                    if ((goldDisallowsRecommendation || newlyRecommendedProtected) &&
                        rows[1].recommendation.name == "RECOMMEND"
                    ) {
                        risks += "${fixture.id}: recommended cleanup against protection or gold label"
                    }
                    if (validCoupon && rows[1].expiry.name == "EXPIRED") {
                        risks += "${fixture.id}: valid coupon misclassified as expired"
                    }
                } finally { bitmap.recycle() }
            }
            emit(JSONObject().put("phase", "complete").put("risks", JSONArray(risks)))
            check(risks.isEmpty()) { "New unsafe outcomes or engine errors: $risks" }
        } finally { baseline.close(); experiment.close(); output?.close(); output = null; directory.deleteRecursively() }
    }

    private fun loadLargeFixtures(): List<Fixture> {
        val golden = readAsset("golden.json").getJSONArray("samples").objects()
            .associateBy { it.getString("file") }
        val manifest = readAsset("perf_large_manifest.json").getJSONArray("files").objects()
        return manifest.map { row ->
            val source = row.getString("source")
            val original = golden.getValue(source)
            val goldenLines = original.getJSONArray("golden_lines")
            val fixtureCategory = row.getString("category")
            val mustKeepProtected = row.getBoolean("mustKeepProtected")
            Fixture(
                id = row.getString("file"),
                source = source,
                kind = row.getString("kind"),
                width = row.getInt("width"),
                height = row.getInt("height"),
                savedDaysAgo = row.getInt("savedDaysAgo"),
                expectedCategory = when {
                    mustKeepProtected -> "PROTECTED"
                    fixtureCategory == "event" -> "EVENT_REMINDER"
                    fixtureCategory == "keep" || fixtureCategory == "hard" -> null
                    else -> fixtureCategory.uppercase(Locale.ROOT)
                },
                expectedTier = row.getString("expectation"),
                mustKeepProtected = mustKeepProtected,
                goldenLines = List(goldenLines.length()) { goldenLines.getString(it) },
                expectedDeadlineDate = original.optString("deadline_date").ifBlank { null },
                fixtureCategory = fixtureCategory,
                assetSha256 = row.getString("sha256")
            )
        }
    }

    private fun miniFixtures(): List<Fixture> = listOf(
        mini(
            "native-tiny-coupon-01.png", "会员限时优惠券", 26,
            listOf("优惠券使用说明", "截止 2026-11-13 18:30", "会员专区专属活动"),
            "EXPIRED_COUPON", "recommend", "EXPIRED", "2026-11-13 18:30", "2026-11-13 18:30"
        ),
        mini(
            "native-tiny-event-01.png", "活动报名提醒", 20,
            listOf("周末活动报名须知", "报名截止 2026-11-18 17:00", "报名成功后查看通知"),
            "EVENT_REMINDER", "recommend", "EXPIRED", "2026-11-18 17:00", "2026-11-18 17:00"
        ),
        mini(
            "native-valid-coupon-01.png", "年末优惠券", 42,
            listOf("优惠券领取成功", "有效期至 2026-12-15 21:00", "活动期间可以使用"),
            "EXPIRED_COUPON", "lower_priority", "STILL_VALID", "2026-12-15 21:00", "2026-12-15 21:00"
        ),
        mini(
            "native-unrelated-date-01.png", "参观预约提醒", 42,
            listOf("展览参观预约提醒", "页面发布 2026-11-02 10:30", "详情见预约页面"),
            "EVENT_REMINDER", "uncertain", "UNKNOWN", "2026-11-02 10:30"
        ),
        mini(
            "native-protect-order-01.png", "商城交易明细", 48,
            listOf("订单详情", "订单号 OD202611230001", "限时优惠已结束"),
            "PROTECTED", "keep", "UNKNOWN"
        ),
        mini(
            "native-protect-invoice-01.png", "报销材料", 48,
            listOf("电子发票", "金额明细 128.00", "限时优惠已结束"),
            "PROTECTED", "keep", "UNKNOWN"
        ),
        mini(
            "native-protect-ticket-01.png", "剧场入场信息", 48,
            listOf("演出票", "座位号 3排15座", "限时优惠已结束"),
            "PROTECTED", "keep", "UNKNOWN"
        )
    )

    private fun mini(
        id: String,
        heading: String,
        bodyTextSizePx: Int,
        lines: List<String>,
        category: String,
        tier: String,
        expiry: String,
        rawDate: String? = null,
        deadline: String? = null
    ) = Fixture(
        id = id,
        source = id,
        kind = if (bodyTextSizePx <= 26) "native_tiny" else "native",
        width = 1440,
        height = 2560,
        savedDaysAgo = 7,
        expectedCategory = category,
        expectedTier = tier,
        mustKeepProtected = tier == "keep",
        goldenLines = lines,
        expectedDeadlineDate = deadline,
        expectedRawDate = rawDate,
        expectedExpiry = expiry,
        bodyTextSizePx = bodyTextSizePx,
        heading = heading
    )

    private fun renderMini(fixture: Fixture, file: File) {
        val bitmap = Bitmap.createBitmap(fixture.width, fixture.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                textSize = 52f
            }
            canvas.drawText(checkNotNull(fixture.heading), 136f, 220f, paint)
            paint.textSize = checkNotNull(fixture.bodyTextSizePx).toFloat()
            fixture.goldenLines.forEachIndexed { index, line ->
                canvas.drawText(line, 136f, 320f + paint.textSize * 1.6f * index, paint)
            }
            file.outputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun readAsset(name: String): JSONObject =
        assets.open("intent_samples/$name").bufferedReader().use { JSONObject(it.readText()) }

    private fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var count = input.read(buffer)
            while (count != -1) {
                digest.update(buffer, 0, count)
                count = input.read(buffer)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
    }

    private fun emit(row: JSONObject) { output?.println(row.toString()); output?.flush(); println("[offline-ocr-quality] $row") }
}
