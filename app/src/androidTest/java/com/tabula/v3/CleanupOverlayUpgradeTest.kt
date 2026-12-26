package com.tabula.v3

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.intent.AssistSuggestion
import com.tabula.v3.data.intent.IntentAssistService
import com.tabula.v3.data.intent.IntentBatchAnalyzer
import com.tabula.v3.data.intent.IntentOcrCache
import com.tabula.v3.data.intent.IntentRecommendation
import com.tabula.v3.data.intent.IntentReviewSessionStore
import com.tabula.v3.data.intent.IntentTesseractFactory
import com.tabula.v3.data.intent.IntentTextSanitizer
import com.tabula.v3.data.intent.IntentVerdictCache
import com.tabula.v3.data.intent.OcrResult
import com.tabula.v3.data.intent.TextAssist
import com.tabula.v3.data.intent.TextRecognizer
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.relay.RelayMark
import com.tabula.v3.data.relay.RelayMarkState
import com.tabula.v3.data.relay.ShareRelayStore
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.RecycleBinManager
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Compiled against both app versions. Only the seed call running under the selected tag writes
 * the initial state. The control and candidate run in fresh processes after adb install -r.
 * Real MediaStore, bitmap decode, classifier, stores and analyzer. No network or real key.
 */
@RunWith(AndroidJUnit4::class)
class CleanupOverlayUpgradeTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val preferences = AppPreferences(context)
    private val gallery = LocalImageRepository(context)
    private val store = IntentReviewSessionStore(context)
    private val bin = RecycleBinManager(context)
    private val ocr = IntentOcrCache.get(context)
    private val source = setOf("external_primary|dcim/tabulaoverlay")
    private val go = "assist-opencode-go"
    private val direct = "assist"
    private val from430 = InstrumentationRegistry.getArguments().getString("from430") == "true"
    private val from420 = from430 || InstrumentationRegistry.getArguments().getString("from420") == "true"
    private val from410 = from420 || InstrumentationRegistry.getArguments().getString("from410") == "true"
    private val seedCode = if (from430) 26 else if (from420) 25 else if (from410) 24 else 23
    private val shares = ShareRelayStore.getInstance(context)
    private fun shared(image: ImageFile) = listOf(
        RelayMark(cleanupIdentityKey(image), image.uri.toString(), image.displayName, 123L, RelayMarkState.CONFIRMED),
        RelayMark(null, "content://overlay/unresolved", "unknown.jpg", 124L, RelayMarkState.PENDING_REVIEW)
    )
    private val engine = IntentTesseractFactory.get(context).engineId
    private val verdicts = IntentVerdictCache(context.getSharedPreferences("tabula_intent_verdicts", Context.MODE_PRIVATE))
    private var recognitions = 0
    private var requests = 0

    private val recognizer = object : TextRecognizer {
        override val isAvailable = true
        override val engineId = engine
        override suspend fun recognize(bitmap: Bitmap): OcrResult {
            recognitions++
            val lines = if (recognitions == 7) listOf("满199减30", "有效期至 2099-12-31")
                else listOf("周末散步随手拍下的湖畔风景照片")
            return OcrResult.Success(lines, 0.99f)
        }
        override fun close() = Unit
    }

    private val assistant = object : TextAssist {
        override val isEnabled = true
        override suspend fun classify(snippet: IntentTextSanitizer.SanitizedSnippet): AssistSuggestion {
            requests++
            return AssistSuggestion(IntentRecommendation.LOWER_PRIORITY, "临时备忘")
        }
    }

    @Before
    fun isolatedEmulatorOnly() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("cleanupOverlay") == "true")
        check(BuildConfig.DEBUG && context.packageName in setOf("com.tabula.v3.recyclebin.test", "com.tabula.v3.freeze45"))
        check(PartialSelectionUi.shell("getprop ro.kernel.qemu").trim() == "1")
    }

    // Count only this test's generated identities. Never export OCR text, image bytes or credentials.
    private suspend fun record(stage: String, state: IntentReviewSessionStore.Saved) {
        val fixtures = fixtures().mapTo(mutableSetOf(), ::cleanupIdentityKey)
        val allowed = fixtures.takeIf { it.size == 52 } ?: error("Unexpected overlay fixtures")
        fun key(value: String): String = value.also { check(it in allowed) }
        fun keys(values: Collection<String>) = JSONArray(values.map(::key).sorted())
        val rows = state.checked.map { candidate ->
            JSONObject().put("id", key(cleanupIdentityKey(candidate.image)))
                .put("classification", candidate.verdict.recommendation.name)
        }
        val reviews = JSONObject()
        for (provider in listOf(go, direct)) {
            val counts = state.reviewCounts.getValue(provider)
            reviews.put(provider, JSONObject()
                .put("completed", keys(state.completedReviews[provider].orEmpty().keys))
                .put("unfinished", counts.unfinished))
        }
        val result = JSONObject().put("stage", stage).put("checked", JSONArray(rows))
            .put("selected", keys(state.selections.keys)).put("cursor", key(checkNotNull(state.cursor)))
            .put("retained", keys(preferences.stagedCleanupRetainedIdentityKeys))
            .put("recycled", keys(bin.loadRecycleBin().map(::cleanupIdentityKey)))
            .put("reviews", reviews).put("recognitions", recognitions).put("requests", requests)
        File(context.filesDir, "overlay-$stage.json").writeText(result.toString())
    }

    private suspend fun fixtures() = gallery.getAllImages().filter {
        it.relativePath.equals("DCIM/TabulaOverlay/", ignoreCase = true)
    }.sortedBy { it.displayName }

    private fun insertPhotos() {
        val resolver = context.contentResolver
        val bitmap = Bitmap.createBitmap(160, 240, Bitmap.Config.ARGB_8888)
        try {
            repeat(52) { index ->
                bitmap.eraseColor(0xff102030.toInt() + index)
                val uri = requireNotNull(resolver.insert(
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, "overlay-" + index.toString().padStart(2, '0') + ".png")
                        put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/TabulaOverlay/")
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                ))
                requireNotNull(resolver.openOutputStream(uri)).use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
                check(resolver.update(uri, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null) == 1)
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun seed() = runBlocking {
        assertEquals(seedCode, BuildConfig.VERSION_CODE)
        check(fixtures().isEmpty() && bin.loadRecycleBin().isEmpty())
        if (from430) {
            preferences.hasCompletedOnboarding = true
            preferences.hasAcknowledgedDisclaimer = true
            preferences.liquidGlassLabEnabled = InstrumentationRegistry.getArguments().getString("enabled") == "true"
        }
        insertPhotos()
        val photos = fixtures()
        assertEquals(52, photos.size)
        preferences.pinAlbum("TabulaOverlay")
        check(shares.merge(shared(photos[7])) is ShareRelayStore.WriteResult.Ok)
        preferences.stagedCleanupSourceKeys = source
        preferences.hasStagedCleanupSourceChoice = true
        preferences.stagedCleanupRetainedIdentityKeys = setOf(cleanupIdentityKey(photos[50]))
        preferences.intentAssistService = IntentAssistService.OPENCODE_GO
        preferences.setPersistentIntentAssistPermission(IntentAssistService.OPENCODE_GO, true)
        preferences.preferHomeIntentRanking = true
        preferences.continueIntentOnHome = false
        bin.addToRecycleBin(photos[51])
        check(store.activate(source))
        val analysis = IntentBatchAnalyzer(context, recognizer, verdicts, ocrCache = ocr).analyze(
            photos.take(50), 10, System.currentTimeMillis(), maxOcrAttempts = 48
        )
        assertEquals(48, recognitions)
        assertEquals(48, analysis.checkedCandidates.size)
        val local = analysis.checkedCandidates.first().verdict
        assertEquals(IntentRecommendation.UNCERTAIN, local.recommendation)
        store.save(
            source, analysis.checkedCandidates,
            listOf(photos[4], photos[if (from410) 9 else 6], photos[11]).associateBy(::cleanupIdentityKey),
            cleanupIdentityKey(photos[15]), engine
        )
        val completed = local.copy(
            recommendation = IntentRecommendation.LOWER_PRIORITY, assistantUsed = true, reason = "临时备忘"
        )
        check(store.writeReview(source, photos[0], engine, go, null) { true })
        check(store.writeReview(source, photos[0], engine, go, completed) { true })
        check(store.writeReview(source, photos[1], engine, go, null) { true })
        check(store.writeReview(source, photos[1], engine, direct, completed) { true })
        record("seed", verifySaved(photos))
        println("overlay seed checked=48 chosen=3 retained=1 recycled=1 completed=2 pending=1")
    }

    private suspend fun verifySaved(photos: List<ImageFile>, upgraded: Boolean = false): IntentReviewSessionStore.Saved {
        assertEquals(52, photos.size)
        assertEquals(setOf("TabulaOverlay"), preferences.pinnedAlbumNames)
        assertEquals(shared(photos[7]), shares.load())
        assertTrue(preferences.hasStagedCleanupSourceChoice)
        assertEquals(source, preferences.stagedCleanupSourceKeys)
        assertEquals(setOf(cleanupIdentityKey(photos[50])), preferences.stagedCleanupRetainedIdentityKeys)
        assertEquals(IntentAssistService.OPENCODE_GO, preferences.intentAssistService)
        assertTrue(preferences.hasPersistentIntentAssistPermission(IntentAssistService.OPENCODE_GO))
        assertFalse(preferences.hasPersistentIntentAssistPermission(IntentAssistService.DEEPSEEK))
        assertTrue(preferences.preferHomeIntentRanking)
        assertFalse(preferences.continueIntentOnHome)
        assertEquals(cleanupIdentityKey(photos[51]), cleanupIdentityKey(bin.loadRecycleBin().single()))
        val saved = requireNotNull(store.restore(source, photos.take(50), engine, System.currentTimeMillis(), go))
        assertEquals(photos.take(48).map(::cleanupIdentityKey), saved.checked.map { cleanupIdentityKey(it.image) })
        val chosen = when {
            from410 -> setOf(photos[4], photos[9], photos[11])
            upgraded -> setOf(photos[4], photos[11])
            else -> setOf(photos[4], photos[6], photos[11])
        }
        assertEquals(chosen.map(::cleanupIdentityKey).toSet(), saved.selections.keys)
        assertEquals(
            if (from410 || upgraded) IntentRecommendation.KEEP else IntentRecommendation.LOWER_PRIORITY,
            saved.checked[6].verdict.recommendation
        )
        assertEquals(cleanupIdentityKey(photos[15]), saved.cursor)
        assertEquals(IntentReviewSessionStore.ReviewCounts(1, 1), saved.reviewCounts[go])
        assertEquals(IntentReviewSessionStore.ReviewCounts(1, 0), saved.reviewCounts[direct])
        assertEquals(setOf(cleanupIdentityKey(photos[0])), saved.completedReviews[go]?.keys)
        assertEquals(setOf(cleanupIdentityKey(photos[1])), saved.completedReviews[direct]?.keys)
        photos.take(48).forEach {
            assertTrue(ocr.read(engine, IntentOcrCache.fingerprint(it)) is OcrResult.Success)
        }
        return saved
    }

    @Test
    fun control() = runBlocking {
        assertEquals(seedCode, BuildConfig.VERSION_CODE)
        record("control", verifySaved(fixtures()))
        println("overlay control checked=48 chosen=3 retained=1 recycled=1 completed=2 pending=1")
    }

    @Test
    fun resume() = runBlocking {
        assertEquals(27, BuildConfig.VERSION_CODE)
        val photos = fixtures()
        val saved = verifySaved(photos, upgraded = true)
        record("upgraded", saved)
        val analyzer = IntentBatchAnalyzer(
            context, recognizer, verdicts, assistant, assistCachePrefix = go, ocrCache = ocr
        )
        val now = System.currentTimeMillis()
        val resumed = analyzer.analyze(
            photos.take(50), 10, now, previouslyChecked = saved.checked, reviewSession = store, reviewSource = source
        )
        assertEquals(50, resumed.checkedCandidates.size)
        assertEquals(2, resumed.ocrAttemptCount)
        assertEquals(2, recognitions)
        assertEquals(0, requests)
        store.save(source, resumed.checkedCandidates, saved.selections, saved.cursor, engine)
        suspend fun review(retry: Boolean) = analyzer.analyze(
            photos.take(2), 10, now, allowTextAssist = true, previouslyChecked = saved.checked.take(2),
            retryInterruptedReview = retry, reviewSession = store, reviewSource = source
        )
        assertEquals(0, review(false).assistRequestCount)
        assertEquals(0, requests)
        assertEquals(1, review(true).assistRequestCount)
        assertEquals(0, review(false).assistRequestCount)
        assertEquals(1, requests)
        assertEquals(2, recognitions)
        // Read the completed checkpoint through an independent database handle.
        val reopened = IntentReviewSessionStore(context)
        try {
            val final = checkNotNull(reopened.restore(source, photos.take(50), engine, now, go))
            assertEquals(photos.take(50).map(::cleanupIdentityKey), final.checked.map { cleanupIdentityKey(it.image) })
            assertEquals(saved.selections.keys, final.selections.keys)
            assertEquals(saved.cursor, final.cursor)
            assertEquals(IntentReviewSessionStore.ReviewCounts(2, 0), final.reviewCounts[go])
            assertEquals(IntentReviewSessionStore.ReviewCounts(1, 0), final.reviewCounts[direct])
            record("resume", final)
        } finally {
            reopened.close()
        }
        println("overlay resume checked=50 extraOcr=2 automaticRequests=0 explicitRetries=1 repeatedRequests=0")
    }
}
