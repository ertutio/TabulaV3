package com.tabula.v3.data.intent

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.util.Base64
import com.tabula.v3.data.model.ImageFile
import java.io.File
import java.security.MessageDigest
import java.time.Duration
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.robolectric.shadows.ShadowSystemClock

internal class IntentVerdictCacheReopenFixture(
    private val metricsPrefix: String = "intent-cache-reopen",
    private val fixedWriteOrder: Boolean = false
) {
    // ---------------- 固定输入 ----------------

    /** 判定时间（写死）：2026-11-30 前后，晚于夹具里的 2026-11-10 截止时间。 */
    private val now = 1_796_000_000_000L

    /** 内容指纹里的修改时间（写死）：所有夹具共用，只有显式改动才变。 */
    val fixedDateModified = now - 3_600_000L

    /** 夹具存入时间（写死）：10 天前。 */
    private val fixedSavedAt = now - 10L * 86_400_000L

    private val utc: TimeZone = TimeZone.getTimeZone("UTC")
    private val volume = "external_primary"

    /** 与 [IntentBatchAnalyzer] 的默认 `assistCachePrefix` + 关闭态拼出来的标签。 */
    private val assistTag = "assist-off"

    private lateinit var context: Context
    private lateinit var fixturePng: File

    /** 假识别器给所有图的统一文本：明确到期的优惠 → 判定稳定、不会自然失效。 */
    val expiredCoupon = OcrResult.Success(
        listOf("满199减30", "活动已于 2026-11-10 23:59 结束"), 0.9f
    )

    private val imageBytes = Base64.decode(
        "iVBORw0KGgoAAAANSUhEUgAAABAAAAAQCAIAAACQkWg2AAAAEElEQVR4nGNgGAWjYBTAAAADEAABPywr7AAAAABJRU5ErkJggg==",
        Base64.DEFAULT
    )

    fun setUp() {
        if (fixedWriteOrder) check(SystemClock.setCurrentTimeMillis(now))
        context = org.robolectric.RuntimeEnvironment.getApplication()
        fixturePng = File(context.cacheDir, "reopen-fixture.png").apply {
            parentFile?.mkdirs()
            writeBytes(imageBytes)
        }
    }

    // ================= 夹具与测量脚手架 =================

    fun photo(
        id: Long,
        sizeDelta: Long = 0L,
        dateModified: Long = fixedDateModified,
        savedAtMillis: Long = fixedSavedAt
    ) = ImageFile(
        id = id,
        uri = Uri.fromFile(fixturePng),
        displayName = "shot-$id.png",
        dateModified = dateModified,
        size = fixturePng.length() + sizeDelta,
        width = 16,
        height = 16,
        bucketDisplayName = "Screenshots",
        volumeName = volume,
        relativePath = "DCIM/Screenshots/",
        dateAdded = savedAtMillis
    )

    private fun fingerprintOf(image: ImageFile) = IntentVerdictCache.mediaFingerprint(
        image.volumeName, image.id, image.size, image.dateModified
    )

    /** 一轮的测量结果。`missIdentities` 是「需要重新识别的张数」对应的身份集合。 */
    data class RoundAudit(
        val label: String,
        val candidates: Int,
        val hits: Int,
        val misses: Int,
        val capacityMisses: Int,
        val coldMisses: Int,
        val staleMisses: Int,
        /** 本轮**开始前**缓存里的身份（上一轮留下的）。 */
        val retainedBefore: Set<String>,
        val retainedAfter: Set<String>,
        val evictedNow: Set<String>,
        val missIdentities: Set<String>
    )

    /**
     * 一套隔离环境：独立的偏好文件名 + 独立的识别器 + 独立的 analyzer。
     *
     * @param fresh true 表示开跑前清空偏好文件；「进程重启」场景传 false，
     *              复用上一次留下的同一份文件（这才是重启该有的状态）。
     */
    inner class Env(
        prefsName: String,
        fresh: Boolean = true,
        private val capacity: Int = IntentVerdictCache.MAX_ENTRIES
    ) {
        val prefs: SharedPreferences =
            context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).let { p ->
                if (fresh) p.edit().clear().commit()
                p
            }
        val cache = IntentVerdictCache(prefs, capacity)
        var recognizerOverride: ((Int) -> OcrResult)? = null
        val recognizer: CountingRecognizer = CountingRecognizer { call ->
            (recognizerOverride ?: { expiredCoupon })(call)
        }
        val analyzer = IntentBatchAnalyzer(context, recognizer, cache)

        /** 曾经写过缓存的身份键（用于把「被挤掉」和「从没写过」分开）。 */
        private val everWritten = mutableSetOf<String>()

        suspend fun audit(label: String, images: List<ImageFile>, nowMillis: Long = now): RoundAudit {
            val retainedBefore = cache.retainedIdentityKeys()
            val identities = images.map { IntentBatchBuilder.cleanupIdentity(it) }
            // read 无副作用：轮前逐张算一次，作为「命中/未命中」的独立口径。
            val preHit = images.mapIndexed { i, image ->
                cache.read(identities[i], fingerprintOf(image), recognizer.engineId, assistTag, nowMillis) != null
            }
            val hits = preHit.count { it }
            val missIdentities = identities.filterIndexed { i, _ -> !preHit[i] }.toSet()
            val stale = missIdentities.filter { it in retainedBefore }
            val absent = missIdentities.filter { it !in retainedBefore }
            val capacityMisses = absent.filter { it in everWritten }
            val cold = absent.filter { it !in everWritten }

            if (fixedWriteOrder) {
                // Keep production's write-age ordering deterministic across capacity runs.
                ShadowSystemClock.advanceBy(Duration.ofMillis(1))
            }
            val callsBefore = recognizer.calls
            val analysis = analyzer.analyze(
                images = images,
                batchLimit = 10,
                nowMillis = nowMillis,
                timeZone = utc,
                allowTextAssist = false
            )
            val ocrCalls = recognizer.calls - callsBefore

            // 三处计数必须一致：逐张预读 / analyzer 自己的计数 / 假识别器实际调用次数。
            assertEquals("[$label] 命中数与逐张预读不符", hits, analysis.usedCacheCount)
            assertEquals("[$label] 未命中数与逐张预读不符", missIdentities.size, analysis.ocrAttemptCount)
            assertEquals("[$label] 识别调用次数与未命中数不符", missIdentities.size, ocrCalls)
            assertEquals("[$label] 候选必须被完全覆盖", images.size, analysis.usedCacheCount + analysis.ocrAttemptCount)

            val retainedAfter = cache.retainedIdentityKeys()
            val evictedNow = retainedBefore - retainedAfter
            everWritten += identities

            val audit = RoundAudit(
                label = label,
                candidates = images.size,
                hits = hits,
                misses = missIdentities.size,
                capacityMisses = capacityMisses.size,
                coldMisses = cold.size,
                staleMisses = stale.size,
                retainedBefore = retainedBefore,
                retainedAfter = retainedAfter,
                evictedNow = evictedNow,
                missIdentities = missIdentities
            )
            val metrics = JSONObject()
                .put("round", label)
                .put("candidates", audit.candidates)
                .put("hits", audit.hits)
                .put("reRecognize", audit.misses)
                .put("ofWhichCapacityEviction", audit.capacityMisses)
                .put("ofWhichInvalidated", audit.staleMisses)
                .put("ofWhichCold", audit.coldMisses)
                .put("cacheCapacity", capacity)
                .put("cacheEntriesAfter", audit.retainedAfter.size)
                .put("evictedThisRound", audit.evictedNow.size)
                .put("retainedDigest", digest(audit.retainedAfter))
                .put("evictedSample", JSONArray(audit.evictedNow.sorted().take(10).map { it.substringAfter('|') }))
                .put("reRecognizeSample", JSONArray(audit.missIdentities.sorted().take(10).map { it.substringAfter('|') }))
            if (fixedWriteOrder) {
                val encodedBytes = prefs.all.entries.sumOf { (key, value) ->
                    key.toByteArray(Charsets.UTF_8).size + (value as String).toByteArray(Charsets.UTF_8).size
                }
                metrics.put("encodedBytes", encodedBytes)
                    .put("excludedWritesThisRound", (missIdentities - retainedAfter).size)
            }
            println("[$metricsPrefix] $metrics")
            return audit
        }

        private fun digest(identities: Set<String>): String {
            val md = MessageDigest.getInstance("SHA-256")
            val bytes = md.digest(identities.sorted().joinToString(",").toByteArray(Charsets.UTF_8))
            return bytes.take(8).joinToString("") { "%02x".format(it) }
        }
    }

    class CountingRecognizer(private val result: (Int) -> OcrResult) : TextRecognizer {
        override val isAvailable = true
        override val engineId = "test-reopen-v1"
        var calls = 0
            private set

        override suspend fun recognize(bitmap: Bitmap): OcrResult = result(++calls)
        override fun close() = Unit
    }
}
