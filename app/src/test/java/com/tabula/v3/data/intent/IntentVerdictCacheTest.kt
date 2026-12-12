package com.tabula.v3.data.intent

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Base64
import com.tabula.v3.data.model.ImageFile
import java.io.File
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 缓存与 Key 存储的单测（#94）。
 *
 * 两条契约最关键：
 * 1. 缓存**只**存分类与脱敏理由（结构上就没有 OCR 原文的槽位）；
 * 2. 缓存按媒体内容 / 规则版本 / 引擎版本 / 辅助开关失效，且不跨这四者复用。
 *
 * Key 存储的契约：放在 noBackupFilesDir 的独立文件、不写日志、缺失或损坏只停用辅助。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class IntentVerdictCacheTest {

    private lateinit var context: Context
    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var cache: IntentVerdictCache
    private val now = 1_796_000_000_000L
    private val utc = TimeZone.getTimeZone("UTC")
    private val expiredCoupon = OcrResult.Success(
        listOf("满199减30", "活动已于 2026-11-10 23:59 结束"), 0.9f
    )
    // A 16 × 16 RGB PNG. The recognizer is fake, but the analyzer uses its normal decoder.
    private val imageBytes = Base64.decode(
        "iVBORw0KGgoAAAANSUhEUgAAABAAAAAQCAIAAACQkWg2AAAAEElEQVR4nGNgGAWjYBTAAAADEAABPywr7AAAAABJRU5ErkJggg==",
        Base64.DEFAULT
    )

    private val verdict = IntentVerdict(
        category = IntentCategory.EXPIRED_COUPON,
        recommendation = IntentRecommendation.RECOMMEND,
        expiry = ExpiryState.EXPIRED,
        reason = "图上写着截止 2026-11-10",
        signals = setOf(IntentSignal.COUPON, IntentSignal.EXPIRY_DATE),
        ocrConfidence = 0.88f,
        deadlineMillis = 1_794_000_000_000L
    )

    @Before
    fun setUp() {
        context = org.robolectric.RuntimeEnvironment.getApplication()
        prefs = context.getSharedPreferences("intent_cache_test", Context.MODE_PRIVATE)
        cache = IntentVerdictCache(prefs)
    }

    @Test
    fun writeThenReadReturnsTheSameVerdict() {
        cache.write("external_primary|1", verdict, "fp1", "engine-v1", "assist-off")
        val read = cache.read("external_primary|1", "fp1", "engine-v1", "assist-off")
        assertNotNull(read)
        assertEquals(IntentCategory.EXPIRED_COUPON, read!!.category)
        assertEquals(IntentRecommendation.RECOMMEND, read.recommendation)
        assertEquals(ExpiryState.EXPIRED, read.expiry)
        assertEquals("图上写着截止 2026-11-10", read.reason)
        assertEquals(setOf(IntentSignal.COUPON, IntentSignal.EXPIRY_DATE), read.signals)
    }

    @Test
    fun changedMediaContentInvalidates() {
        cache.write("external_primary|2", verdict, "fp1", "engine-v1", "assist-off")
        assertNull(cache.read("external_primary|2", "fp2", "engine-v1", "assist-off"))
    }

    @Test
    fun changedEngineInvalidates() {
        cache.write("external_primary|3", verdict, "fp1", "engine-v1", "assist-off")
        assertNull(cache.read("external_primary|3", "fp1", "engine-v2", "assist-off"))
    }

    @Test
    fun togglingAssistInvalidates() {
        cache.write("external_primary|4", verdict, "fp1", "engine-v1", "assist-off")
        assertNull(cache.read("external_primary|4", "fp1", "engine-v1", "assist-on"))
        assertNotNull(cache.read("external_primary|4", "fp1", "engine-v1", "assist-off"))
    }

    @Test
    fun invalidationRemovesEntry() {
        cache.write("external_primary|5", verdict, "fp1", "engine-v1", "assist-off")
        cache.invalidate("external_primary|5")
        assertNull(cache.read("external_primary|5", "fp1", "engine-v1", "assist-off"))
    }

    @Test
    fun cacheStoresNoOcrText() {
        cache.write("external_primary|6", verdict, "fp1", "engine-v1", "assist-off")
        val dumped = prefs.all.values.joinToString("\n")
        // 结构上没有原文槽位：这里再用「图上原文的敏感字面量」兜一层断言
        assertFalse(dumped.contains("验证码"))
        assertFalse(dumped.contains("123456"))
        assertFalse(dumped.contains("http"))
    }

    @Test
    fun ruleVersionBumpInvalidatesOldEntries() {
        cache.write("external_primary|7", verdict, "fp1", "engine-v1", "assist-off")
        // 直接写一条旧版本记录（模拟升级后读到旧的缓存）
        val raw = prefs.getString("intent_verdict_external_primary|7", null)!!
        val parts = raw.split('\u0001').toMutableList()
        parts[10] = "2" // Only the 4.0.10 (v3) eligibility change is safe to adapt.
        prefs.edit().putString("intent_verdict_external_primary|7", parts.joinToString("\u0001")).apply()
        assertNull(cache.read("external_primary|7", "fp1", "engine-v1", "assist-off"))
    }

    @Test
    fun v3ValidCouponIsRecheckedWithoutLosingOtherCachedEvidence() {
        val key = "external_primary|9"
        val deadline = now + 1000
        val old = verdict.copy(
            category = IntentCategory.EXPIRED_COUPON, expiry = ExpiryState.STILL_VALID,
            recommendation = IntentRecommendation.LOWER_PRIORITY, deadlineMillis = deadline
        )
        cache.write(key, old, "fp1", "engine-v1", "off")
        val raw = prefs.getString("intent_verdict_$key", null)!!.split('\u0001').toMutableList()
        raw[10] = "3"
        prefs.edit().putString("intent_verdict_$key", raw.joinToString("\u0001")).apply()
        assertEquals(IntentRecommendation.KEEP, cache.read(key, "fp1", "engine-v1", "off", now)?.recommendation)
        assertNull(cache.read(key, "fp1", "engine-v1", "off", deadline))
        assertNull(cache.read(key, "fp2", "engine-v1", "off", now))
    }

    @Test
    fun clearRemovesEverything() {
        cache.write("external_primary|8", verdict, "fp1", "engine-v1", "assist-off")
        assertTrue(cache.size() > 0)
        cache.clear()
        assertEquals(0, cache.size())
    }

    @Test
    fun mediaFingerprintChangesWithSizeAndModifiedTime() {
        val a = IntentVerdictCache.mediaFingerprint("external_primary", 1, 100, 200)
        val b = IntentVerdictCache.mediaFingerprint("external_primary", 1, 101, 200)
        val c = IntentVerdictCache.mediaFingerprint("external_primary", 1, 100, 201)
        assertFalse(a == b)
        assertFalse(a == c)
        assertEquals(a, IntentVerdictCache.mediaFingerprint("external_primary", 1, 100, 200))
    }

    @Test
    fun warmBatchReusesVerdictsBeyondRecommendationLimit() = runBlocking {
        val images = (1L..13L).map { photo(it) }
        val recognizer = TestRecognizer { expiredCoupon }
        val analyzer = IntentBatchAnalyzer(context, recognizer, cache)

        val cold = analyzer.analyze(images, batchLimit = 10, nowMillis = now, timeZone = utc)
        val warm = analyzer.analyze(images, batchLimit = 10, nowMillis = now, timeZone = utc)

        assertEquals((13L downTo 4L).toList(), cold.batch.recommended.map { it.image.id })
        assertEquals(13, cold.ocrAttemptCount)
        assertEquals(13, cache.size())
        assertEquals(cold.batch, warm.batch)
        assertEquals(13, warm.usedCacheCount)
        assertEquals(0, warm.ocrAttemptCount)
        assertEquals(13, recognizer.calls)
    }

    @Test
    fun couponExcludedByLimitEntersRecommendationsAfterItsDeadline() = runBlocking {
        val before = java.time.Instant.parse("2026-12-30T12:00:00Z").toEpochMilli()
        val after = java.time.Instant.parse("2027-01-01T12:00:00Z").toEpochMilli()
        val images = (1L..11L).map { photo(it) }
        val lastCoupon = OcrResult.Success(listOf("满199减30", "有效期至 2026-12-31"), 0.9f)
        val recognizer = TestRecognizer { call -> if (call <= 10) expiredCoupon else lastCoupon }
        val analyzer = IntentBatchAnalyzer(context, recognizer, cache)

        val initial = analyzer.analyze(images, batchLimit = 10, nowMillis = before, timeZone = utc)

        assertEquals((10L downTo 1L).toList(), initial.batch.recommended.map { it.image.id })
        assertTrue(initial.batch.lowerPriority.isEmpty())
        assertEquals(11, initial.ocrAttemptCount)
        assertEquals(11, cache.size())

        val afterDeadline = analyzer.analyze(images, batchLimit = 10, nowMillis = after, timeZone = utc)

        assertEquals("Only the coupon that just expired should be recognized again", 1, afterDeadline.ocrAttemptCount)
        assertEquals(10, afterDeadline.usedCacheCount)
        val newRecommendation = afterDeadline.batch.recommended.single { it.image.id == 11L }.verdict
        assertEquals(ExpiryState.EXPIRED, newRecommendation.expiry)
        assertEquals(IntentRecommendation.RECOMMEND, newRecommendation.recommendation)
        assertTrue(newRecommendation.reason.contains("2026-12-31"))
        assertFalse(newRecommendation.reason.contains("还没到"))

        val repeated = analyzer.analyze(images, batchLimit = 10, nowMillis = after, timeZone = utc)
        assertEquals(11, repeated.usedCacheCount)
        assertEquals(0, repeated.ocrAttemptCount)
        assertEquals(afterDeadline.batch, repeated.batch)
    }

    @Test
    fun newsExcludedByLimitEntersRecommendationsAfterSevenDays() = runBlocking {
        val dayMillis = 86_400_000L
        val images = (1L..10L).map { photo(it) } + photo(11, savedAtMillis = now - 6 * dayMillis)
        val recognizer = TestRecognizer {
            OcrResult.Success(listOf("即时快讯", "城市公交新增两条线路"), 0.9f)
        }
        val analyzer = IntentBatchAnalyzer(context, recognizer, cache)

        val initial = analyzer.analyze(images, batchLimit = 10, nowMillis = now, timeZone = utc)

        assertEquals((10L downTo 1L).toList(), initial.batch.recommended.map { it.image.id })
        assertTrue(initial.batch.lowerPriority.isEmpty())
        assertEquals(11, initial.ocrAttemptCount)
        assertEquals(11, cache.size())

        val sevenDays = now + dayMillis
        val afterRecheck = analyzer.analyze(images, batchLimit = 10, nowMillis = sevenDays, timeZone = utc)

        assertEquals("Only the news item that just reached seven days should be recognized again", 1, afterRecheck.ocrAttemptCount)
        assertEquals(10, afterRecheck.usedCacheCount)
        val recommendation = afterRecheck.batch.recommended.single { it.image.id == 11L }.verdict
        assertEquals(IntentCategory.STALE_NEWS, recommendation.category)
        assertEquals(IntentRecommendation.RECOMMEND, recommendation.recommendation)

        val repeated = analyzer.analyze(images, batchLimit = 10, nowMillis = sevenDays, timeZone = utc)
        assertEquals(11, repeated.usedCacheCount)
        assertEquals(0, repeated.ocrAttemptCount)
        assertEquals(afterRecheck.batch, repeated.batch)
    }

    @Test
    fun mixedBatchLeavesHitAndRetainedOverrideOutOfWrites() = runBlocking {
        val cached = photo(1)
        val retained = photo(2)
        val fresh = photo(3)
        val recognizer = TestRecognizer { expiredCoupon }
        val identity = IntentBatchBuilder.cleanupIdentity(cached)
        cache.write(identity, verdict, fingerprint(cached), recognizer.engineId, "assist-off")
        val key = "intent_verdict_$identity"
        val raw = "1\u0001" + prefs.getString(key, null)!!.substringAfter('\u0001')
        prefs.edit().putString(key, raw).apply()
        val analyzer = IntentBatchAnalyzer(context, recognizer, cache)

        val mixed = analyzer.analyze(
            listOf(cached, retained, fresh), batchLimit = 10, nowMillis = now, timeZone = utc,
            retainedIdentityKeys = setOf(identity, IntentBatchBuilder.cleanupIdentity(retained))
        )

        assertEquals(1, mixed.usedCacheCount)
        assertEquals(2, mixed.ocrAttemptCount)
        assertEquals(setOf(1L, 2L), mixed.batch.excluded.map { it.image.id }.toSet())
        assertEquals(raw, prefs.getString(key, null))
        assertNull(cache.read(IntentBatchBuilder.cleanupIdentity(retained), fingerprint(retained), recognizer.engineId, "assist-off"))
        assertEquals(2, cache.size())

        val afterUnretaining = analyzer.analyze(listOf(retained), batchLimit = 10, nowMillis = now, timeZone = utc)
        assertEquals(1, afterUnretaining.ocrAttemptCount)
        assertEquals(2L, afterUnretaining.batch.recommended.single().image.id)
    }

    @Test
    fun transientRecognitionFailureIsRetriedAndEmptyOutcomeIsReused() = runBlocking {
        val images = listOf(photo(1))
        val recognizer = TestRecognizer { call ->
            if (call == 1) OcrResult.Failed("transient") else OcrResult.Empty
        }
        val analyzer = IntentBatchAnalyzer(context, recognizer, cache)

        val failure = analyzer.analyze(images, batchLimit = 10, nowMillis = now, timeZone = utc)
        assertEquals(1, failure.batch.uncertain.size)
        assertEquals(0, cache.size())
        val retry = analyzer.analyze(images, batchLimit = 10, nowMillis = now, timeZone = utc)
        val warm = analyzer.analyze(images, batchLimit = 10, nowMillis = now, timeZone = utc)

        assertEquals(1, retry.ocrAttemptCount)
        assertEquals(1, cache.size())
        assertEquals(1, warm.usedCacheCount)
        assertEquals(0, warm.ocrAttemptCount)
        assertEquals(2, recognizer.calls)
    }

    @Test
    fun defaultCacheReusesLegacyEntriesAndGrowsWithoutMigration() {
        val legacyCache = IntentVerdictCache(prefs, maxEntries = 400)
        val legacy = (1..400).map { IntentVerdictCache.Write("photo-$it", verdict, "fp-$it") }
        legacyCache.writeBatch(legacy, "engine-v1", "assist-off")

        val upgraded = IntentVerdictCache(prefs)
        val additional = (401..1_200).map { IntentVerdictCache.Write("photo-$it", verdict, "fp-$it") }
        upgraded.writeBatch(additional, "engine-v1", "assist-off")
        assertEquals(1_200, upgraded.size())
        for (entry in legacy) {
            assertNotNull(upgraded.read(entry.identityKey, entry.mediaFingerprint, "engine-v1", "assist-off", now))
        }
        assertNull(upgraded.read("photo-1", "changed-fingerprint", "engine-v1", "assist-off", now))
    }

    @Test
    fun batchEvictionCapsVerdictsAndKeepsUnrelatedPreferences() {
        prefs.edit().putString("unrelated", "kept").apply()
        cache.write("old", verdict, "old-fp", "engine-v1", "assist-off")
        val writes = (1..1_205).map { IntentVerdictCache.Write("new-$it", verdict, "fp-$it") }

        cache.writeBatch(writes, "engine-v1", "assist-off")

        assertEquals(1_200, cache.size())
        assertEquals("kept", prefs.getString("unrelated", null))
        assertNull(cache.read("old", "old-fp", "engine-v1", "assist-off"))
        assertNull(cache.read("new-5", "fp-5", "engine-v1", "assist-off"))
        assertNotNull(cache.read("new-6", "fp-6", "engine-v1", "assist-off"))
        assertNotNull(cache.read("new-1205", "fp-1205", "engine-v1", "assist-off"))
    }

    /**
     * 第 1,201 条写入后的淘汰结果必须**落盘可复现**：重开一个新实例读同一份
     * preferences，保留集合应当与写入时完全一致，而不是只在内存里看起来对。
     *
     * 这条补的是 #121 复核里发现的缺口：原有测试只断言写入后同实例的
     * `size()` 与首尾命中，没有验证「重开后保留的到底是哪 1,200 条」。
     */
    @Test
    fun evictionSurvivesReopenWithTheSameRetainedSet() {
        val first = IntentVerdictCache(prefs)
        val writes = (1..1_201).map { IntentVerdictCache.Write("photo-$it", verdict, "fp-$it") }
        first.writeBatch(writes, "engine-v1", "assist-off")
        assertEquals(1_200, first.size())

        val retainedBeforeReopen = first.retainedIdentityKeys()
        // 写入顺序即时间序：淘汰最旧的 1 条，保留 photo-2..photo-1201。
        assertEquals(1_200, retainedBeforeReopen.size)
        assertFalse("photo-1", retainedBeforeReopen.contains("photo-1"))
        assertTrue("photo-2", retainedBeforeReopen.contains("photo-2"))
        assertTrue("photo-1201", retainedBeforeReopen.contains("photo-1201"))

        // 新实例、同一份 preferences：模拟进程重启后的冷读。
        val reopened = IntentVerdictCache(prefs)
        assertEquals(1_200, reopened.size())
        assertEquals("重开后保留集合必须与写入时一致", retainedBeforeReopen, reopened.retainedIdentityKeys())

        assertNull(reopened.read("photo-1", "fp-1", "engine-v1", "assist-off", now))
        assertNotNull(reopened.read("photo-2", "fp-2", "engine-v1", "assist-off", now))
        assertNotNull(reopened.read("photo-1201", "fp-1201", "engine-v1", "assist-off", now))
    }

    @Test
    fun supersededBatchDoesNotPublishComputedVerdicts() = runBlocking {
        val generation = AtomicInteger()
        val recognizer = TestRecognizer { expiredCoupon }
        val analyzer = IntentBatchAnalyzer(context, recognizer, cache, batchGeneration = generation::get)

        val result = analyzer.analyze(listOf(photo(1)), batchLimit = 10, nowMillis = now, timeZone = utc) { progress ->
            if (progress == IntentBatchProgress.Organizing) {
                synchronized(cache) { generation.incrementAndGet() }
            }
        }

        assertEquals(1, recognizer.calls)
        assertTrue(result.stale)
        assertEquals(0, cache.size())
    }

    @Test
    fun cancelledPublicationNeitherReplacesNorEvictsVerdicts() {
        val small = IntentVerdictCache(prefs, maxEntries = 1)
        small.write("old", verdict, "old-fp", "engine-v1", "assist-off")
        val writes = listOf(IntentVerdictCache.Write("new", verdict, "new-fp"))

        assertThrows(CancellationException::class.java) {
            small.writeBatch(writes, "engine-v1", "assist-off") { throw CancellationException() }
        }

        assertEquals(1, small.size())
        assertEquals(verdict, small.read("old", "old-fp", "engine-v1", "assist-off"))
        assertNull(small.read("new", "new-fp", "engine-v1", "assist-off"))
    }

    @Test
    fun preparedEvictionIsRecomputedAfterAnotherCacheInstanceWrites() {
        val original = IntentVerdictCache(prefs, maxEntries = 2)
        val concurrent = IntentVerdictCache(prefs, maxEntries = 2)
        val writes = listOf(IntentVerdictCache.Write("incoming", verdict, "incoming-fp"))
        original.write("a-old", verdict, "old-fp", "engine-v1", "assist-off")
        val prepared = original.prepareWriteBatch(writes, "engine-v1", "assist-off")

        concurrent.write("b-concurrent", verdict, "concurrent-fp", "engine-v1", "assist-off")
        assertFalse(original.applyPreparedWrite(prepared))
        assertEquals(setOf("a-old", "b-concurrent"), original.retainedIdentityKeys())

        val refreshed = original.prepareWriteBatch(writes, "engine-v1", "assist-off")
        assertTrue(original.applyPreparedWrite(refreshed))
        assertEquals(setOf("b-concurrent", "incoming"), concurrent.retainedIdentityKeys())
    }

    @Test
    fun supersededPreparedCheckpointCannotEvictOrPublish() = runBlocking {
        val small = IntentVerdictCache(prefs, maxEntries = 1)
        small.write("old", verdict, "old-fp", "engine-v1", "assist-off")
        val generation = AtomicInteger()
        val analyzer = IntentBatchAnalyzer(context, TestRecognizer { expiredCoupon }, small, batchGeneration = generation::get)
        var publicationReached = false
        var published = false

        val result = analyzer.analyze(
            listOf(photo(1)),
            batchLimit = 10,
            nowMillis = now,
            timeZone = utc,
            onCompleteResult = { _, commit ->
                publicationReached = true
                synchronized(small) { generation.incrementAndGet() }
                commit { published = true }
            }
        )

        assertTrue(publicationReached)
        assertTrue(result.stale)
        assertFalse(published)
        assertEquals(setOf("old"), small.retainedIdentityKeys())
    }

    @Test
    fun providersReuseLocalOcrAndPublishBeforeRemoteRefinement() = runBlocking {
        val image = photo(88)
        val firstCache = IntentOcrCache(context)
        val recognizer = TestRecognizer {
            OcrResult.Success(listOf("今天讨论界面布局"), 0.9f)
        }
        var localPublished = false
        var remoteCalls = 0
        val remote = object : TextAssist {
            override val isEnabled = true
            override suspend fun classify(snippet: IntentTextSanitizer.SanitizedSnippet): AssistSuggestion {
                assertTrue(localPublished)
                assertTrue(snippet.sendable)
                remoteCalls++
                val recommendation = if (remoteCalls == 1) IntentRecommendation.KEEP else IntentRecommendation.UNCERTAIN
                return AssistSuggestion(recommendation, "")
            }
        }
        IntentBatchAnalyzer(context, recognizer, cache, ocrCache = firstCache)
            .analyze(listOf(image), 10, now)
        firstCache.close()

        val reopened = IntentOcrCache(context)
        for (provider in listOf("assist", "assist-opencode-go")) {
            localPublished = false
            val result = IntentBatchAnalyzer(
                context, recognizer, cache, remote, assistCachePrefix = provider, ocrCache = reopened
            ).analyze(
                images = listOf(image),
                batchLimit = 10,
                nowMillis = now,
                allowTextAssist = true,
                publishLocalBeforeAssist = 8,
                onPartialResult = { partial, commit ->
                    if (!localPublished) {
                        assertEquals(IntentRecommendation.UNCERTAIN, partial.checkedCandidates.single().verdict.recommendation)
                    }
                    commit { localPublished = true }
                }
            )
            assertEquals(0, result.ocrAttemptCount)
            val expected = if (provider == "assist") IntentRecommendation.KEEP else IntentRecommendation.UNCERTAIN
            assertEquals(expected, result.checkedCandidates.single().verdict.recommendation)
        }
        assertEquals(1, recognizer.calls)
        assertEquals(2, remoteCalls)

        val edited = image.copy(dateModified = now + 1000)
        IntentBatchAnalyzer(context, recognizer, cache, ocrCache = reopened).analyze(listOf(edited), 10, now)
        assertEquals(2, recognizer.calls)
        reopened.close()
    }

    @Test
    fun rawOcrCacheIsBoundedAndDiscardsInaccessibleOrSupersededEntries() {
        val store = IntentOcrCache(context, capacity = 2)
        val originals = (101L..103L).map { photo(it) }
        val keys = originals.map { IntentOcrCache.fingerprint(it) }
        for (key in keys) store.write("engine", key, expiredCoupon) { true }
        assertNull(store.read("engine", keys[0]))
        assertEquals(expiredCoupon, store.read("engine", keys[1]))
        assertNull(store.read("other-engine", keys[1]))
        store.write("engine", keys[0], OcrResult.Empty) { false }
        assertNull(store.read("engine", keys[0]))
        store.write("engine", keys[0], OcrResult.Failed("fixture")) { true }
        assertNull(store.read("engine", keys[0]))

        store.retainAccessible(listOf(originals[1], originals[2].copy(dateModified = now + 1000)))
        assertEquals(expiredCoupon, store.read("engine", keys[1]))
        assertNull(store.read("engine", keys[2]))
        store.clear()
        store.close()

        val reopened = IntentOcrCache(context)
        assertNull(reopened.read("engine", keys[1]))
        reopened.close()
    }

    @Test
    fun canceledOpenCodeScanResumesPastValidLocalChecks() = runBlocking {
        val images = (201L..204L).map { photo(it) }
        val firstTwoDone = CompletableDeferred<Unit>()
        val local = mutableListOf<IntentCandidate>()
        val recognizer = TestRecognizer {
            OcrResult.Success(listOf("今天讨论界面布局"), 0.9f)
        }
        val remote = object : TextAssist {
            override val isEnabled = true
            override suspend fun classify(snippet: IntentTextSanitizer.SanitizedSnippet): AssistSuggestion =
                error("Remote refinement should not start before all local OCR has finished")
        }
        val scanning = launch {
            IntentBatchAnalyzer(context, recognizer, cache, remote, assistCachePrefix = "assist-opencode-go")
                .analyze(
                    images, 10, now, allowTextAssist = true,
                    onLocalChecked = {
                        local += it
                        if (local.size == 2) {
                            firstTwoDone.complete(Unit)
                            awaitCancellation()
                        }
                    }
                )
        }
        withTimeout(10_000) { firstTwoDone.await() }
        scanning.cancelAndJoin()

        // A media refresh edited one of the two already checked photos.
        val edited = images[1].copy(dateModified = now + 1000)
        val fresh = listOf(images[0], edited) + images.drop(2)
        val resumed = resumeLocalIntentChecks(local, fresh, now + 1000)
        assertEquals(listOf(images[0]), resumed.map { it.image })
        val next = IntentBatchAnalyzer(context, recognizer, cache)
            .analyze(fresh, 10, now + 1000, previouslyChecked = resumed)
        assertEquals(3, next.ocrAttemptCount)
        assertEquals(fresh, next.checkedCandidates.map { it.image })
        assertEquals(5, recognizer.calls)
        assertEquals(0, next.assistRequestCount)
        assertTrue(resumeLocalIntentChecks(local, emptyList(), now).isEmpty())
    }

    @Test
    fun reauthorizingOpenCodeKeepsCheckedPrefixAndRefinesOnlyUncertainRows() = runBlocking {
        val images = (301L..303L).map { photo(it) }
        val store = IntentOcrCache(context)
        try {
            val recognizer = TestRecognizer { call ->
                if (call == 1) expiredCoupon else OcrResult.Success(listOf("今天讨论界面布局"), 0.9f)
            }
            val local = IntentBatchAnalyzer(context, recognizer, cache, ocrCache = store)
                .analyze(images.take(2), 10, now)
            val checked = resumeLocalIntentChecks(local.checkedCandidates, images, now)
            assertEquals(listOf(IntentRecommendation.RECOMMEND, IntentRecommendation.UNCERTAIN),
                checked.map { it.verdict.recommendation })
            val remoteStarted = CompletableDeferred<Unit>()
            val releaseRemote = CompletableDeferred<Unit>()
            val remote = object : TextAssist {
                override val isEnabled = true
                override suspend fun classify(snippet: IntentTextSanitizer.SanitizedSnippet): AssistSuggestion {
                    assertTrue(snippet.sendable)
                    remoteStarted.complete(Unit)
                    releaseRemote.await()
                    return AssistSuggestion(IntentRecommendation.KEEP, "保护")
                }
            }
            val progress = mutableListOf<Int>()
            val analyzer = IntentBatchAnalyzer(
                context, recognizer, cache, remote, assistCachePrefix = "assist-opencode-go", ocrCache = store
            )
            val assisted = async {
                analyzer.analyze(
                    images, 10, now, allowTextAssist = true, previouslyChecked = checked,
                    onProgress = { if (it is IntentBatchProgress.Checking) progress += it.checked }
                )
            }
            withTimeout(10_000) { remoteStarted.await() }
            assertFalse(assisted.isCompleted)
            assertEquals(2, progress.first())
            assertTrue(progress.all { it >= 2 })
            releaseRemote.complete(Unit)
            val result = assisted.await()
            assertEquals(1, result.ocrAttemptCount)
            assertEquals(2, result.assistRequestCount)
            assertEquals(listOf(IntentRecommendation.RECOMMEND, IntentRecommendation.KEEP, IntentRecommendation.KEEP),
                result.checkedCandidates.map { it.verdict.recommendation })

            val repeated = analyzer.analyze(images, 10, now, allowTextAssist = true, previouslyChecked = checked)
            assertEquals(0, repeated.ocrAttemptCount)
            assertEquals(0, repeated.assistRequestCount)
            assertEquals(3, recognizer.calls)
        } finally {
            store.close()
        }
    }

    @Test
    fun upgradeAndReopenResumeOnlyUnfinishedServiceWork() = runBlocking {
        val images = (411L..413L).map { photo(it) }
        val engine = TestRecognizer { error("The installed OCR cache should cover every photo") }
        val existingRaw = OcrResult.Success(listOf("今天讨论界面布局"), 0.9f)
        val servicePrefix = "assist-opencode-go"
        val firstKey = images.first().let(IntentBatchBuilder::cleanupIdentity)
        val savedVerdict = verdict.copy(
            category = IntentCategory.PROTECTED,
            recommendation = IntentRecommendation.KEEP,
            expiry = ExpiryState.UNKNOWN,
            assistantUsed = true
        )
        cache.write(firstKey, savedVerdict, IntentOcrCache.fingerprint(images.first()), engine.engineId, "$servicePrefix-on")
        // 4.0.6 stored local and assisted verdicts in the same SharedPreferences slot.
        val newKey = "intent_assisted_$servicePrefix-on:$firstKey"
        prefs.edit().putString("intent_verdict_$firstKey", prefs.getString(newKey, null))
            .remove(newKey).commit()
        IntentOcrCache(context).use { store ->
            images.forEach { store.write(engine.engineId, IntentOcrCache.fingerprint(it), existingRaw) { true } }
        }
        IntentOcrCache(context).use { store ->
            val local = IntentBatchAnalyzer(context, engine, IntentVerdictCache(prefs), ocrCache = store)
                .analyze(images, 10, now)
            assertTrue(local.checkedCandidates.none { it.verdict.assistantUsed })
            assertEquals(0, local.ocrAttemptCount)
        }

        val waiting = CompletableDeferred<Unit>()
        val counts = mutableListOf<Pair<Int, Int>>()
        var calls = 0
        val interruptedService = object : TextAssist {
            override val isEnabled = true
            override suspend fun classify(snippet: IntentTextSanitizer.SanitizedSnippet): AssistSuggestion {
                if (++calls == 1) return AssistSuggestion(IntentRecommendation.UNCERTAIN, "")
                waiting.complete(Unit)
                awaitCancellation()
            }
        }
        IntentOcrCache(context).use { store ->
            val analyzer = IntentBatchAnalyzer(
                context, engine, IntentVerdictCache(prefs), interruptedService,
                assistCachePrefix = servicePrefix, ocrCache = store
            )
            val job = launch {
                analyzer.analyze(images, 10, now, allowTextAssist = true, onProgress = { progress ->
                    if (progress is IntentBatchProgress.ReviewingText) counts += progress.completed to progress.total
                })
            }
            withTimeout(10_000) { waiting.await() }
            job.cancelAndJoin()
        }
        assertEquals(listOf(1 to 3, 2 to 3), counts)
        assertEquals(2, calls)

        IntentOcrCache(context).use { reopened ->
            val service = object : TextAssist {
                override val isEnabled = true
                override suspend fun classify(snippet: IntentTextSanitizer.SanitizedSnippet): AssistSuggestion =
                    AssistSuggestion(IntentRecommendation.LOWER_PRIORITY, "低优先级")
            }
            val analyzer = IntentBatchAnalyzer(
                context, engine, IntentVerdictCache(prefs), service,
                assistCachePrefix = servicePrefix, ocrCache = reopened
            )
            val restored = analyzer.analyze(images, 10, now, allowTextAssist = true)
            assertEquals(0, restored.ocrAttemptCount)
            assertEquals(0, restored.assistRequestCount)
            val resumed = analyzer.analyze(images, 10, now, allowTextAssist = true, retryInterruptedReview = true)
            assertEquals(0, resumed.ocrAttemptCount)
            assertEquals(1, resumed.assistRequestCount)
            assertEquals(
                listOf(IntentRecommendation.KEEP, IntentRecommendation.UNCERTAIN, IntentRecommendation.LOWER_PRIORITY),
                resumed.checkedCandidates.map { it.verdict.recommendation }
            )
        }
    }

    @Test
    fun reopenedSessionReusesCompletedReviewsAndRetriesOnlyInterruptedRequests() = runBlocking {
        val photos = (801L..803L).map { photo(it) }
        val sourceKeys = setOf("screenshots")
        val provider = "assist-opencode-go"
        val recognizer = TestRecognizer { OcrResult.Success(listOf("今天讨论界面布局"), 0.9f) }
        IntentOcrCache(context).use { raw ->
            val initial = IntentBatchAnalyzer(context, recognizer, cache, ocrCache = raw).analyze(photos, 10, now)
            assertTrue(initial.checkedCandidates.all { it.verdict.recommendation == IntentRecommendation.UNCERTAIN })
            val before = IntentReviewSessionStore(context)
            before.clear()
            assertTrue(before.activate(sourceKeys))
            before.save(sourceKeys, initial.checkedCandidates, emptyMap(), null, recognizer.engineId)
            val retained = initial.checkedCandidates.first().verdict.copy(
                category = IntentCategory.PROTECTED,
                recommendation = IntentRecommendation.KEEP,
                assistantUsed = true
            )
            assertTrue(before.writeReview(sourceKeys, photos[0], recognizer.engineId, provider, retained) { true })
            assertTrue(before.writeReview(sourceKeys, photos[1], recognizer.engineId, provider, null) { true })
            assertTrue(before.writeReview(
                sourceKeys, photos[2], recognizer.engineId, provider, retained.copy(recheckAtMillis = now)
            ) { true })
            before.close()

            val reopened = IntentReviewSessionStore(context)
            try {
                val saved = requireNotNull(reopened.restore(sourceKeys, photos, recognizer.engineId, now))
                var sends = 0
                val remote = object : TextAssist {
                    override val isEnabled = true
                    override suspend fun classify(snippet: IntentTextSanitizer.SanitizedSnippet): AssistSuggestion {
                        sends++
                        return AssistSuggestion(IntentRecommendation.KEEP, "保护")
                    }
                }
                val analyzer = IntentBatchAnalyzer(
                    context, recognizer, cache, remote, assistCachePrefix = provider, ocrCache = raw
                )
                val off = analyzer.analyze(photos, 10, now, previouslyChecked = saved.checked,
                    reviewSession = reopened, reviewSource = sourceKeys)
                assertEquals(0, off.ocrAttemptCount)
                assertEquals(0, sends)
                val allowed = analyzer.analyze(photos, 10, now, allowTextAssist = true,
                    previouslyChecked = saved.checked, reviewSession = reopened, reviewSource = sourceKeys)
                assertEquals(0, allowed.ocrAttemptCount)
                assertEquals(0, sends)
                assertEquals(listOf(IntentRecommendation.KEEP, IntentRecommendation.UNCERTAIN, IntentRecommendation.UNCERTAIN),
                    allowed.checkedCandidates.map { it.verdict.recommendation })

                raw.clear()
                val neverSent = photo(804L)
                val neverSentCheck = IntentBatchAnalyzer(context, recognizer, cache, ocrCache = raw)
                    .analyze(listOf(neverSent), 10, now).checkedCandidates.single()
                val retried = analyzer.analyze(photos + neverSent, 10, now, allowTextAssist = true,
                    previouslyChecked = saved.checked + neverSentCheck, retryInterruptedReview = true,
                    reviewSession = reopened, reviewSource = sourceKeys)
                assertEquals(1, retried.ocrAttemptCount)
                assertEquals(1, sends)
                assertEquals(listOf(
                    IntentRecommendation.KEEP, IntentRecommendation.KEEP,
                    IntentRecommendation.UNCERTAIN, IntentRecommendation.UNCERTAIN
                ), retried.checkedCandidates.map { it.verdict.recommendation })
                assertNull(reopened.readReview(sourceKeys, neverSent, recognizer.engineId, provider, now))
            } finally {
                reopened.clear()
                reopened.close()
            }
        }
    }

    @Test
    fun aReplacedRowCannotSendThePreviousPhotosCachedTextToAnotherService() = runBlocking {
        val original = photo(947)
        val replacement = original.copy(dateAdded = now)
        val identity = IntentBatchBuilder.cleanupIdentity(original)
        val source = setOf("external_primary|dcim/screenshots")
        val store = IntentReviewSessionStore(context)
        val raw = IntentOcrCache(context)
        val recognizer = TestRecognizer { call ->
            if (call == 1) OcrResult.Success(listOf("今天讨论界面布局"), 0.9f) else expiredCoupon
        }
        var sends = 0
        val assistant = object : TextAssist {
            override val isEnabled = true
            override suspend fun classify(snippet: IntentTextSanitizer.SanitizedSnippet): AssistSuggestion {
                sends++
                return AssistSuggestion(IntentRecommendation.KEEP, "")
            }
        }
        try {
            assertTrue(store.activate(source))
            val first = IntentBatchAnalyzer(context, recognizer, cache, ocrCache = raw)
                .analyze(listOf(original), 10, now)
            assertEquals(IntentRecommendation.UNCERTAIN, first.checkedCandidates.single().verdict.recommendation)
            assertTrue(store.save(source, first.checkedCandidates, mapOf(identity to original), identity, recognizer.engineId))
            val loaded = checkNotNull(store.restore(source, listOf(replacement), recognizer.engineId, now))
            assertEquals(setOf(identity), loaded.changedMediaKeys)
            assertTrue(loaded.checked.isEmpty() && loaded.selections.isEmpty())
            assertEquals(fingerprint(original), fingerprint(replacement))
            val again = IntentBatchAnalyzer(
                context, recognizer, cache, assistant, assistCachePrefix = "assist-opencode-go", ocrCache = raw
            ).analyze(
                listOf(replacement), 10, now, allowTextAssist = true, reviewSource = source,
                reviewSession = store, changedMediaKeys = loaded.changedMediaKeys
            )
            assertEquals("The previous picture cannot supply a review request", 0, sends)
            assertEquals(1, again.ocrAttemptCount)
            assertEquals(IntentRecommendation.RECOMMEND, again.checkedCandidates.single().verdict.recommendation)
            assertEquals(expiredCoupon, raw.read(recognizer.engineId, fingerprint(replacement)))
            val next = IntentBatchAnalyzer(context, recognizer, cache, ocrCache = raw)
                .analyze(listOf(replacement), 10, now)
            assertEquals(0, next.ocrAttemptCount)
            assertEquals(2, recognizer.calls)
        } finally {
            store.close()
            raw.close()
        }
    }

    @Test
    fun aFailedRecheckCannotResurrectAnEarlierImageOrInvalidateItsCrossVolumePeer() = runBlocking {
        val original = photo(948)
        val peer = original.copy(volumeName = "sd-card")
        val replacement = original.copy(dateAdded = now)
        val identity = IntentBatchBuilder.cleanupIdentity(replacement)
        val peerKey = IntentBatchBuilder.cleanupIdentity(peer)
        val recognizer = TestRecognizer { OcrResult.Failed("transient") }
        val raw = IntentOcrCache(context)
        try {
            for (image in listOf(original, peer)) {
                raw.write(recognizer.engineId, fingerprint(image), expiredCoupon) { true }
                cache.write(IntentBatchBuilder.cleanupIdentity(image), verdict.copy(assistantUsed = true),
                    fingerprint(image), recognizer.engineId, "assist-on")
            }
            val analysis = IntentBatchAnalyzer(context, recognizer, cache, ocrCache = raw)
                .analyze(listOf(replacement), 10, now, changedMediaKeys = setOf(identity))
            assertEquals(1, analysis.ocrAttemptCount)
            assertNull(raw.read(recognizer.engineId, fingerprint(replacement)))
            assertNull(cache.read(identity, fingerprint(replacement), recognizer.engineId, "assist-on", now))
            assertEquals(expiredCoupon, raw.read(recognizer.engineId, fingerprint(peer)))
            assertTrue(cache.read(peerKey, fingerprint(peer), recognizer.engineId, "assist-on", now)!!.assistantUsed)
        } finally {
            raw.close()
        }
    }

    @Test
    fun changedSavedTimeBypassesLegacyVerdictAndDecodeFailureIsNotCheckpointed() = runBlocking {
        val original = photo(901L)
        val edited = original.copy(dateAdded = original.dateAdded + 86_400_000L)
        val unreadable = photo(902L)
        val recognizer = TestRecognizer { call ->
            if (call == 1) OcrResult.Success(listOf("今天讨论界面布局"), 0.9f)
            else OcrResult.Failed("transient")
        }
        cache.write(IntentBatchBuilder.cleanupIdentity(original), verdict, fingerprint(original), recognizer.engineId, "off")
        val checked = mutableListOf<IntentCandidate>()
        val result = IntentBatchAnalyzer(context, recognizer, cache).analyze(
            listOf(edited, unreadable), 10, now,
            changedMediaKeys = setOf(IntentBatchBuilder.cleanupIdentity(edited)),
            onLocalChecked = { checked += it }
        )
        assertEquals(2, result.ocrAttemptCount)
        assertEquals(listOf(edited), checked.map { it.image })
        assertEquals(IntentRecommendation.UNCERTAIN, checked.single().verdict.recommendation)
    }

    @Test
    fun fastScreeningDefersOnlyCacheMissesAndSupplementKeepsSelectedCandidates() = runBlocking {
        val cached = photo(1501)
        val deferred = photo(1502)
        val longScreenshot = photo(1503).copy(height = 80)
        val checked = photo(1504)
        val retained = photo(1505)
        val images = listOf(cached, deferred, longScreenshot, checked, retained)
        val recognizer = TestRecognizer { expiredCoupon }
        cache.write("external_primary|1501", verdict, fingerprint(cached), recognizer.engineId, "assist-off")
        val analyzer = IntentBatchAnalyzer(context, recognizer, cache)
        val screened = mutableListOf<Long>()
        val first = analyzer.analyze(
            images, 10, now, maxOcrAttempts = 1, retainedIdentityKeys = setOf("external_primary|1505"),
            deferWithoutOcr = { image ->
                screened += image.id
                true
            }
        )
        assertEquals(listOf(1502L), screened)
        assertEquals(listOf(cached, longScreenshot), first.checkedCandidates.map { it.image })
        assertEquals(setOf("external_primary|1502"), first.deferredImageKeys)
        assertEquals(1, first.ocrAttemptCount)
        val continued = analyzer.analyze(
            images, 10, now, previouslyChecked = first.checkedCandidates,
            previouslyDeferred = first.deferredImageKeys, retainedIdentityKeys = setOf("external_primary|1505"),
            deferWithoutOcr = { false }
        )
        assertEquals(listOf(cached, longScreenshot, checked, retained), continued.checkedCandidates.map { it.image })
        assertEquals(first.deferredImageKeys, continued.deferredImageKeys)
        assertEquals(2, continued.ocrAttemptCount)
        assertTrue(continued.checkedCandidates.last().verdict.recommendation == IntentRecommendation.KEEP)
        val prefix = continued.checkedCandidates
        val supplemental = analyzer.analyze(prefix.map { it.image } + deferred, 10, now, previouslyChecked = prefix)
        assertEquals(1, supplemental.ocrAttemptCount)
        assertTrue(supplemental.deferredImageKeys.isEmpty())
        assertEquals(prefix, supplemental.checkedCandidates.dropLast(1))
        assertEquals(deferred, supplemental.checkedCandidates.last().image)
        assertEquals(4, recognizer.calls)
    }

    @Test
    fun fastScreeningAndTextAssistShareABatchWithoutSendingDeferredOrProtectedPhotos() = runBlocking {
        val first = photo(1511)
        val unread = photo(1512)
        val reviewable = photo(1513)
        val protected = photo(1514)
        val recognizer = TestRecognizer { index ->
            when (index) {
                1 -> expiredCoupon
                2 -> OcrResult.Success(listOf("今天讨论界面布局"), 0.9f)
                3 -> OcrResult.Success(listOf("我的订单", "已付款", "订单编号 2026110100000331"), 0.9f)
                else -> OcrResult.Success(listOf("晚间直播讨论安排"), 0.9f)
            }
        }
        val sent = mutableListOf<List<String>>()
        val assistant = object : TextAssist {
            override val isEnabled = true
            override suspend fun classify(snippet: IntentTextSanitizer.SanitizedSnippet): AssistSuggestion {
                sent += snippet.lines
                return AssistSuggestion(IntentRecommendation.KEEP, "")
            }
        }
        val localCache = IntentOcrCache(context)
        try {
            val analyzer = IntentBatchAnalyzer(context, recognizer, cache, assistant, ocrCache = localCache)
            val screened = mutableListOf<Long>()
            var publishedFirst = false
            val scan = analyzer.analyze(
                images = listOf(first, unread, reviewable, protected), batchLimit = 10, nowMillis = now,
                allowTextAssist = true, publishLocalBeforeAssist = 1,
                deferWithoutOcr = { image ->
                    assertTrue("首张可选候选应早于任何预筛", publishedFirst)
                    screened += image.id
                    image == unread
                },
                onPartialResult = { partial, commit ->
                    if (!publishedFirst) {
                        assertEquals(listOf(first), partial.checkedCandidates.map { it.image })
                        assertTrue(partial.checkedCandidates.single().verdict.recommendation.isCleanable)
                    }
                    commit { publishedFirst = true }
                }
            )
            assertEquals(listOf(1512L, 1513L, 1514L), screened)
            assertEquals(setOf("external_primary|1512"), scan.deferredImageKeys)
            assertEquals(3, scan.ocrAttemptCount)
            assertEquals(listOf(listOf("今天讨论界面布局")), sent)
            assertEquals(IntentRecommendation.KEEP, scan.checkedCandidates.last().verdict.recommendation)

            val resumed = analyzer.analyze(
                images = listOf(first, unread, reviewable, protected), batchLimit = 10, nowMillis = now,
                allowTextAssist = true, previouslyChecked = scan.checkedCandidates,
                previouslyDeferred = scan.deferredImageKeys
            )
            assertEquals(0, resumed.ocrAttemptCount)
            assertEquals(0, resumed.assistRequestCount)
            assertEquals(scan.deferredImageKeys, resumed.deferredImageKeys)

            val supplement = analyzer.analyze(
                images = scan.checkedCandidates.map { it.image } + unread, batchLimit = 10, nowMillis = now,
                allowTextAssist = true, previouslyChecked = scan.checkedCandidates
            )
            assertEquals(1, supplement.ocrAttemptCount)
            assertTrue(supplement.deferredImageKeys.isEmpty())
            assertEquals(listOf(listOf("今天讨论界面布局"), listOf("晚间直播讨论安排")), sent)
        } finally {
            localCache.close()
        }
    }

    private fun photo(id: Long, savedAtMillis: Long = now - 10L * 86_400_000L): ImageFile {
        val file = File(context.cacheDir, "intent-cache-$id.png")
        file.writeBytes(imageBytes)
        return ImageFile(
            id = id,
            uri = Uri.fromFile(file),
            displayName = file.name,
            dateModified = now,
            size = file.length(),
            width = 16,
            height = 16,
            bucketDisplayName = "Screenshots",
            volumeName = "external_primary",
            relativePath = "DCIM/Screenshots/",
            dateAdded = savedAtMillis
        )
    }

    private fun fingerprint(image: ImageFile) = IntentVerdictCache.mediaFingerprint(
        image.volumeName, image.id, image.size, image.dateModified
    )

    private class TestRecognizer(private val result: (Int) -> OcrResult) : TextRecognizer {
        override val isAvailable = true
        override val engineId = "test-cache-v1"
        var calls = 0
            private set

        override suspend fun recognize(bitmap: Bitmap): OcrResult = result(++calls)
        override fun close() = Unit
    }
}

/**
 * Key 存储的单测：文件位置、重填/更换/删除、损坏与缺失都只影响辅助。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class IntentAssistKeyStoreTest {

    private lateinit var context: Context
    private lateinit var store: IntentAssistKeyStore

    @Before
    fun setUp() {
        context = org.robolectric.RuntimeEnvironment.getApplication()
        store = IntentAssistKeyStore(context)
        store.delete()
    }

    @Test
    fun keyFileLivesInNoBackupDir() {
        val file = java.io.File(context.noBackupFilesDir, IntentAssistKeyStore.FILE_NAME)
        assertEquals(file.absolutePath, java.io.File(context.noBackupFilesDir, "intent-assist.key").absolutePath)
        store.write("sk-test-0001")
        assertTrue(file.exists())
    }

    @Test
    fun writeReadReplaceDelete() {
        assertFalse(store.hasKey())
        assertTrue(store.write("sk-first"))
        assertEquals("sk-first", store.read())
        assertTrue(store.write("sk-second"))
        assertEquals("sk-second", store.read())
        assertTrue(store.delete())
        assertNull(store.read())
        assertFalse(store.hasKey())
    }

    @Test
    fun blankKeyIsRejected() {
        assertFalse(store.write("   "))
        assertNull(store.read())
    }

    @Test
    fun corruptFileMeansNoKeyNotACrash() {
        val file = java.io.File(context.noBackupFilesDir, IntentAssistKeyStore.FILE_NAME)
        file.parentFile?.mkdirs()
        file.writeText("")
        assertNull(store.read())
        assertEquals("文件损坏或为空", store.describeState())
    }

    @Test
    fun deleteOnMissingFileIsIdempotent() {
        assertTrue(store.delete())
        assertTrue(store.delete())
    }
}
