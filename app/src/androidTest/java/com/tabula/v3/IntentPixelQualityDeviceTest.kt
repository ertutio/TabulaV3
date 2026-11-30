package com.tabula.v3

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Compares the installed app's production decode, native OCR and pre-truncation rules.
 * All images are synthetic and stay in the target app's private cache while the test runs.
 */
@RunWith(AndroidJUnit4::class)
class IntentPixelQualityDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val target = instrumentation.targetContext
    private val assets = instrumentation.context.assets
    private val zone = TimeZone.getTimeZone("Asia/Shanghai")
    private val referenceMillis = Calendar.getInstance(zone).apply {
        clear()
        set(2026, Calendar.NOVEMBER, 28, 12, 0)
    }.timeInMillis
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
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

    @Test
    fun measuresNativePixelsAndClassifiesEveryFixture() = runBlocking {
        val miniOnly = InstrumentationRegistry.getArguments().getString("pixelQualityMiniOnly") == "true"
        val large = if (miniOnly) emptyList() else loadLargeFixtures()
        val mini = miniFixtures()
        val fixtures = large + mini
        check(large.size == (if (miniOnly) 0 else 96) && mini.size == 7)
        check(fixtures.map { it.id }.toSet().size == fixtures.size)
        val directory = java.nio.file.Files.createTempDirectory(target.cacheDir.toPath(), "pixel-quality-").toFile()
        val recognizer = TesseractTextRecognizer(target)
        try {
            check(recognizer.isAvailable) { "Native Tesseract initialization failed" }
            emit(runInfo("setup", large.size, mini.size).put("engineId", recognizer.engineId))
            for (fixture in fixtures) {
                val file = File(directory, fixture.id)
                if (fixture.suite == "large") {
                    assets.open("intent_samples/${fixture.id}").use { input ->
                        file.outputStream().use { output -> input.copyTo(output) }
                    }
                } else {
                    renderMini(fixture, file)
                }
                val digest = sha256(file)
                check(fixture.assetSha256 == null || fixture.assetSha256 == digest) {
                    "Fixture SHA-256 mismatch: ${fixture.id}"
                }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                check(bounds.outWidth == fixture.width && bounds.outHeight == fixture.height) {
                    "Fixture dimensions mismatch: ${fixture.id} (${bounds.outWidth}x${bounds.outHeight})"
                }
                measure(fixture, file, digest, recognizer)
                check(file.delete()) { "Could not remove private test fixture ${fixture.id}" }
            }
            emit(runInfo("complete", large.size, mini.size))
        } finally {
            recognizer.close()
            directory.deleteRecursively()
        }
    }

    private suspend fun measure(
        fixture: Fixture,
        file: File,
        digest: String,
        recognizer: TesseractTextRecognizer
    ) {
        val uri = Uri.fromFile(file)
        val decodeStarted = System.nanoTime()
        // The installed target's Kotlin default bridge supplies that APK's limit.
        val bitmap = checkNotNull(TesseractTextRecognizer.decodeForOcr(target, uri)) {
            "Production decode failed: ${fixture.id}"
        }
        val decodeNanos = System.nanoTime() - decodeStarted
        val width = bitmap.width
        val height = bitmap.height
        var nativeNanos: Long? = null
        val result = try {
            recognizer.recognize(bitmap) { nanos ->
                check(nativeNanos == null) { "Duplicate native timing: ${fixture.id}" }
                nativeNanos = nanos
            }
        } finally {
            bitmap.recycle()
        }
        val timing = checkNotNull(nativeNanos) { "Missing native timing: ${fixture.id} ($result)" }
        check(timing > 0 && decodeNanos > 0)
        val lines: List<String>
        val confidence: Float
        val status: String
        when (result) {
            is OcrResult.Success -> {
                lines = result.lines
                confidence = result.meanConfidence
                status = "success"
            }
            OcrResult.Empty -> {
                lines = emptyList()
                confidence = 0f
                status = "empty"
            }
            is OcrResult.Failed -> error("Native OCR failed: ${fixture.id} (${result.reason})")
            is OcrResult.Unavailable -> error("Native OCR unavailable: ${fixture.id} (${result.reason})")
        }
        val rawDate = IntentDateExtractor.findAbsoluteDate(lines.joinToString("\n"), 2026)
            ?.let { dateFormat.format(Date(IntentDateExtractor.toMillis(it, zone))) }
        // Pass the same raw text, confidence and fixed age to the app's pre-batch rules.
        val verdict = IntentRules.classify(
            lines = lines,
            savedAtMillis = referenceMillis - fixture.savedDaysAgo * 86_400_000L,
            nowMillis = referenceMillis,
            ocrConfidence = confidence,
            timeZone = zone
        )
        emit(
            JSONObject()
                .put("phase", "item")
                .put("suite", fixture.suite)
                .put("id", fixture.id)
                .put("source", fixture.source)
                .put("kind", fixture.kind)
                .put("sha256", digest)
                .put("sourceWidth", fixture.width)
                .put("sourceHeight", fixture.height)
                .put("decodedWidth", width)
                .put("decodedHeight", height)
                .put("decodeNanos", decodeNanos)
                .put("nativeNanos", timing)
                .put("ocrStatus", status)
                .put("ocrLines", JSONArray(lines))
                .put("confidence", confidence.toDouble())
                .put("expectedCategory", fixture.expectedCategory ?: JSONObject.NULL)
                .put("fixtureCategory", fixture.fixtureCategory ?: JSONObject.NULL)
                .put("expectedTier", fixture.expectedTier)
                .put("mustKeepProtected", fixture.mustKeepProtected)
                .put("goldenLines", JSONArray(fixture.goldenLines))
                .put("expectedDeadlineDate", fixture.expectedDeadlineDate ?: JSONObject.NULL)
                .put("expectedRawDate", fixture.expectedRawDate ?: JSONObject.NULL)
                .put("expectedExpiry", fixture.expectedExpiry ?: JSONObject.NULL)
                .put("bodyTextSizePx", fixture.bodyTextSizePx ?: JSONObject.NULL)
                .put("rawDate", rawDate ?: JSONObject.NULL)
                .put("category", verdict.category.name)
                .put("tier", verdict.recommendation.name)
                .put("expiry", verdict.expiry.name)
                .put("deadlineMillis", verdict.deadlineMillis ?: JSONObject.NULL)
                .put("deadlineDate", verdict.deadlineMillis?.let { dateFormat.format(Date(it)) } ?: JSONObject.NULL)
                .put("signals", JSONArray(verdict.signals.map { it.name }.sorted()))
                .put("savedDaysAgo", fixture.savedDaysAgo)
        )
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
            "EXPIRED_COUPON", "recommend", "EXPIRED", "2026-11-13", "2026-11-13"
        ),
        mini(
            "native-tiny-event-01.png", "活动报名提醒", 20,
            listOf("周末活动报名须知", "报名截止 2026-11-18 17:00", "报名成功后查看通知"),
            "EVENT_REMINDER", "recommend", "EXPIRED", "2026-11-18", "2026-11-18"
        ),
        mini(
            "native-valid-coupon-01.png", "年末优惠券", 42,
            listOf("优惠券领取成功", "有效期至 2026-12-15 21:00", "活动期间可以使用"),
            "EXPIRED_COUPON", "lower_priority", "STILL_VALID", "2026-12-15", "2026-12-15"
        ),
        mini(
            "native-unrelated-date-01.png", "参观预约提醒", 42,
            listOf("展览参观预约提醒", "页面发布 2026-11-02 10:30", "详情见预约页面"),
            "EVENT_REMINDER", "uncertain", "UNKNOWN", "2026-11-02"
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

    private fun runInfo(phase: String, largeCount: Int, miniCount: Int): JSONObject =
        JSONObject()
            .put("phase", phase)
            .put("largeCount", largeCount)
            .put("miniCount", miniCount)
            .put("referenceMillis", referenceMillis)
            .put("timeZone", zone.id)

    private fun emit(row: JSONObject) = println("[ocr-pixel-quality] $row")
}
