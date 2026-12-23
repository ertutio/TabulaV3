package com.tabula.v3.ui.cleanup

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.intent.ExpiryState
import com.tabula.v3.data.intent.IntentAssistService
import com.tabula.v3.data.intent.IntentCandidate
import com.tabula.v3.data.intent.IntentCategory
import com.tabula.v3.data.intent.IntentOcrCache
import com.tabula.v3.data.intent.IntentRecommendation
import com.tabula.v3.data.intent.IntentReviewPersistence
import com.tabula.v3.data.intent.IntentReviewSessionStore
import com.tabula.v3.data.intent.IntentTesseractFactory
import com.tabula.v3.data.intent.IntentVerdict
import com.tabula.v3.data.intent.IntentVerdictCache
import com.tabula.v3.data.intent.OcrResult
import com.tabula.v3.data.intent.TextRecognizer
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.AppPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** No Activity, composable or UI driver is required to operate a scan session. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class IntentScanSessionTest {
    private val ctx: Context = RuntimeEnvironment.getApplication()
    private val prefs = AppPreferences(ctx)
    private val source = setOf("external_primary|dcim/test")
    private val engine = "test-local"
    private val original = (1L..3L).map { id ->
        ImageFile(id, Uri.parse("content://media/external_primary/images/media/$id"), "sample-$id",
            dateModified = 10, dateAdded = 20, width = 128, height = 128, size = 123,
            bucketDisplayName = "test", volumeName = "external_primary", relativePath = "DCIM/test/")
    }
    private var available = original
    private var current = true
    private var saving = false
    private val local = IntentVerdict(IntentCategory.EXPIRED_COUPON, IntentRecommendation.RECOMMEND,
        ExpiryState.EXPIRED, "已过期")
    private val checks = original.map { IntentCandidate(it, local, it.dateAdded) }
    private val db = IntentReviewSessionStore(ctx)
    private val runtime = IntentScanRuntime(
        IntentVerdictCache(ctx.getSharedPreferences("test", Context.MODE_PRIVATE)),
        IntentOcrCache(ctx), db, IntentReviewPersistence()
    )

    private suspend fun CoroutineScope.open(): IntentScanSession {
        prefs.hasStagedCleanupSourceChoice = true
        prefs.stagedCleanupSourceKeys = source
        IntentTesseractFactory.override(object : TextRecognizer {
            override val engineId = engine
            override val isAvailable = true
            override suspend fun recognize(bitmap: Bitmap): OcrResult = error("Unexpected OCR")
            override fun close() = Unit
        })
        val session = IntentScanSession(
            ctx, this, prefs, runtime, 7, { it == 7 && current }, { available }, { emptySet() },
            { it in available }, { true }, { false }, { saving }
        )
        session.open()
        session.intentBatchJob?.join()
        return session
    }

    @Test
    fun foregroundRefreshDoesNotRestoreAnEntirelyExpiredBatch() = runBlocking {
        assertTrue(db.activate(source))
        assertTrue(db.save(source, checks, emptyMap(), null, engine))
        val session = open()
        val stale = checks.map { it.copy(verdict = local.copy(
            expiry = ExpiryState.STILL_VALID, deadlineMillis = 100L)) }
        session.intentScan = session.intentScan!!.copy(checked = stale, nowMillis = 99L)
        stale.associateByTo(session.localIntentChecks) { cleanupIdentityKey(it.image) }
        session.beforeMediaRefresh()
        session.afterMediaRefresh(7) { error("Same source") }
        val refreshed = checkNotNull(session.intentScan)
        assertTrue(refreshed.checked.isEmpty())
        assertEquals(original.size, refreshed.images.size)
        assertTrue(refreshed.nowMillis > 100L)
    }

    @After
    fun close() {
        IntentTesseractFactory.shutdown()
        runtime.ocrCache.close()
        db.close()
    }

    @Test
    fun onlyOneSelectionSetSurvivesTogglingAndReopeningWithoutAnyOcr() = runBlocking {
        assertTrue(db.activate(source))
        assertTrue(db.save(source, checks, emptyMap(), null, engine))
        val first = open()
        assertEquals(3, first.intentRecoveredCount)
        assertTrue(first.select(checks.first(), toggle = false))
        assertTrue(first.select(checks[1], toggle = true))
        assertTrue(first.select(checks.first(), toggle = true))
        val cursor = cleanupIdentityKey(original.last())
        first.viewCard(cursor)
        first.leaveIntentBatch()
        assertTrue(first.intentBatchSelectedKeys.isEmpty())
        assertNull(first.intentScan)
        val second = open()
        assertEquals(setOf(cleanupIdentityKey(original[1])), second.intentBatchSelectedKeys)
        assertEquals(cursor, second.restoredIntentCardKey)
        assertEquals(checks, second.intentScan?.checked)
    }

    @Test
    fun revokedOrChangedPhotosCannotBePickedFromStaleCallbacks() = runBlocking {
        assertTrue(db.activate(source))
        assertTrue(db.save(source, checks, emptyMap(), null, engine))
        val session = open()
        current = false
        assertFalse(session.select(checks.first(), toggle = true))
        current = true
        saving = true
        assertFalse(session.select(checks.first(), toggle = true))
        saving = false
        assertTrue(session.select(checks.first(), toggle = true))
        assertTrue(session.select(checks[1], toggle = true))
        available = listOf(original[1], original[2].copy(size = 456))
        session.reconcilePublishedIntentScan()
        assertEquals(setOf(cleanupIdentityKey(original[1])), session.intentBatchSelectedKeys)
        assertEquals(listOf(checks[1]), session.intentScan?.checked)
        assertFalse(session.select(checks.first(), toggle = false))
        assertFalse(session.select(checks[2], toggle = false))
        assertTrue(session.intentSelectionNotice.orEmpty().contains("1 张"))
        session.background()
        runtime.persistence.exclusive { Unit }
        val restored = requireNotNull(db.restore(source, available, engine, System.currentTimeMillis()))
        assertEquals(setOf(cleanupIdentityKey(original[1])), restored.selections.keys)
    }

    @Test
    fun refreshAndSourceConfirmationCannotCarryAnOldPickToADifferentScope() = runBlocking {
        assertTrue(db.activate(source))
        assertTrue(db.save(source, checks, emptyMap(), null, engine))
        val session = open()
        assertTrue(session.select(checks.first(), toggle = false))
        session.beforeMediaRefresh()
        val generation = runtime.generation.get()
        session.beforeMediaRefresh()
        assertEquals(generation, runtime.generation.get())
        assertFalse(session.intentMediaReady())
        available = original.drop(1)
        session.afterMediaRefresh(7) { error("Same scope must resume without reopening") }
        assertTrue(session.intentMediaReady())
        assertTrue(session.intentBatchSelectedKeys.isEmpty())
        assertEquals(checks.drop(1), session.intentScan?.checked)
        session.changeSources(setOf("external_primary|dcim/other"))
        assertNull(session.intentScan)
        assertNull(session.intentReviewSource)
        assertNull(session.pausedIntentScan)
        assertFalse(session.select(checks.last(), toggle = true))
        runtime.persistence.exclusive { Unit }
    }

    @Test
    fun leavingBeforeAReplacementIsRecheckedCannotLoseItsOnlyVersionWarning() = runBlocking {
        assertTrue(db.activate(source))
        assertTrue(db.save(source, checks, original.associateBy(::cleanupIdentityKey), null, engine))
        val oldText = OcrResult.Success(listOf("合成测试资料"), 0.9f)
        for (image in original) {
            val fingerprint = IntentOcrCache.fingerprint(image)
            runtime.ocrCache.write(engine, fingerprint, oldText) { true }
            runtime.verdictCache.write(cleanupIdentityKey(image), local, fingerprint, engine, "assist-off")
        }
        val session = open()
        session.beforeMediaRefresh()
        available = listOf(original.first().copy(dateAdded = 41)) + original.drop(1)
        session.afterMediaRefresh(7) { error("Same source") }
        session.leaveIntentBatch()
        runtime.persistence.exclusive { Unit }
        val restored = checkNotNull(db.restore(source, available, engine, System.currentTimeMillis()))
        assertEquals(original.drop(1).map(::cleanupIdentityKey).toSet(), restored.selections.keys)
        val image = available.first()
        val fingerprint = IntentOcrCache.fingerprint(image)
        assertNull(runtime.ocrCache.read(engine, fingerprint))
        assertNull(runtime.verdictCache.read(cleanupIdentityKey(image), fingerprint, engine, "assist-off"))
        for (unmodified in available.drop(1)) {
            assertEquals(oldText, runtime.ocrCache.read(engine, IntentOcrCache.fingerprint(unmodified)))
        }
    }

    @Test
    fun changingServiceOrPausingUsesTheSameSelectionAndNeverGrantsANewProvider() = runBlocking {
        prefs.intentAssistService = IntentAssistService.DEEPSEEK
        assertTrue(db.activate(source))
        assertTrue(db.save(source, checks, emptyMap(), null, engine))
        val session = open()
        val review = session.review
        assertTrue(session.select(checks.first(), toggle = false))
        val chosen = setOf(cleanupIdentityKey(original.first()))
        review.acknowledge()
        assertTrue(review.toggle(true)) // No key, only the settings prompt is allowed.
        assertFalse(review.start(runtime.generation.get(), retry = false).first.allowed)
        assertTrue(review.select(IntentAssistService.OPENCODE_GO).orEmpty().contains("已关闭"))
        assertFalse(review.acknowledged)
        assertFalse(review.enabled)
        assertEquals(chosen, session.intentBatchSelectedKeys)
        val before = runtime.generation.get()
        assertNull(review.select(IntentAssistService.OPENCODE_GO))
        review.setPersistent(IntentAssistService.DEEPSEEK, true)
        review.detail(IntentAssistService.DEEPSEEK, true)
        assertEquals(before, runtime.generation.get())
        assertFalse(review.persistent)
        assertFalse(review.detailed)
        review.pause(fromHome = false)
        assertEquals(chosen, session.intentBatchSelectedKeys)
        assertEquals(checks, session.intentScan?.checked)
        runtime.persistence.exclusive { Unit }
        assertEquals(chosen, db.restore(source, original, engine, System.currentTimeMillis())?.selections?.keys)
    }

    @Test
    fun pauseImmediatelyAfterEarlyPublicationKeepsUnusedBudgetAndCounts() = runBlocking {
        assertTrue(db.activate(source))
        assertTrue(db.save(source, checks, emptyMap(), null, engine))
        val session = open()
        session.intentScan = checkNotNull(session.intentScan).copy(
            firstSegmentOcrRemaining = 16, ocrAttempts = 8, cacheHits = 1, elapsedMillis = 280
        )
        session.review.pause(fromHome = false)
        runtime.persistence.exclusive { Unit }
        val paused = checkNotNull(session.intentScan)
        assertEquals(16, paused.firstSegmentOcrRemaining)
        assertEquals(8, paused.ocrAttempts)
        assertEquals(1, paused.cacheHits)
        assertEquals(280L, paused.elapsedMillis)
        // A changed set does not carry a stale first-segment budget into a new scope.
        session.beforeMediaRefresh()
        available = original.dropLast(1)
        session.afterMediaRefresh(7) { error("Must stay in the same session") }
        assertNull(session.intentScan?.firstSegmentOcrRemaining)
    }

    @Test
    fun losingSeveralSelectionsShowsOneCountInsteadOfAListOfRevokedNames() = runBlocking {
        assertTrue(db.activate(source))
        assertTrue(db.save(source, checks, original.associateBy(::cleanupIdentityKey), null, engine))
        val session = open()
        session.beforeMediaRefresh()
        available = original.take(1)
        session.afterMediaRefresh(7) { error("Must stay in the same session") }
        runtime.persistence.exclusive { Unit }
        assertEquals("2 张已选照片已失效，已取消勾选", session.intentSelectionNotice)
        assertEquals(setOf(cleanupIdentityKey(original.first())), session.intentBatchSelectedKeys)
    }

    @Test
    fun reopeningWithNarrowerAccessForgetsOnlyInvalidPicksEvenBeforeANormalExit() = runBlocking {
        assertTrue(db.activate(source))
        val saved = original.take(2).associateBy(::cleanupIdentityKey)
        assertTrue(db.save(source, checks, saved, cleanupIdentityKey(original.first()), engine))
        // A read-only home ranking sees a subset. It cannot modify the batch.
        val visible = original.take(1)
        db.restore(source, visible, engine, System.currentTimeMillis())
        assertEquals(saved.keys, db.restore(source, original, engine, System.currentTimeMillis())?.selections?.keys)
        available = visible
        val session = open()
        val keep = setOf(cleanupIdentityKey(visible.first()))
        assertEquals(keep, session.intentBatchSelectedKeys)
        // No onStop or voluntary exit. Another process can immediately get wider access.
        val restored = requireNotNull(db.restore(source, original, engine, System.currentTimeMillis()))
        assertEquals(keep, restored.selections.keys)
        assertEquals(3, restored.checked.size)
        assertEquals(keep.single(), restored.cursor)
        assertEquals("1 张已选照片已失效，已取消勾选", session.intentSelectionNotice)
    }

    @Test
    fun partialAccessDropsOnlyRevokedPicksAndDoesNotRestoreThemOnRegrant() = runBlocking {
        assertTrue(db.activate(source))
        assertTrue(db.save(source, checks, emptyMap(), null, engine))
        val session = open()
        assertTrue(session.select(checks.first(), toggle = false))
        assertTrue(session.select(checks[1], toggle = false))
        session.beforeMediaRefresh()
        available = original.take(1)
        session.afterMediaRefresh(7) { error("Must stay in the same session") }
        runtime.persistence.exclusive { Unit }
        val stillSelected = setOf(cleanupIdentityKey(original.first()))
        assertEquals(stillSelected, session.intentBatchSelectedKeys)
        assertEquals("1 张已选照片已失效，已取消勾选：sample-2", session.intentSelectionNotice)
        assertTrue(session.intentScan?.pendingSelections.isNullOrEmpty())
        assertEquals(stillSelected, db.restore(source, original, engine, System.currentTimeMillis())?.selections?.keys)
        session.beforeMediaRefresh()
        available = original
        session.afterMediaRefresh(7) { error("Must stay in the same session") }
        assertEquals(stillSelected, session.intentBatchSelectedKeys)
    }
}
