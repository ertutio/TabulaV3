package com.tabula.v3

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.cache.ImageHashCache
import com.tabula.v3.data.cache.toHashKey
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.RecommendationEngine
import com.tabula.v3.data.repository.SimilarGroup
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Cold and warm recommendations run against the same engine. The restart enters through MainActivity
 * in a second instrumentation process after the host force-stops the app, keeping its on-disk cache.
 */
@RunWith(AndroidJUnit4::class)
class SimilarGroupBaselineDeviceTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val ui = PartialSelectionUi
    private val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val names = (1..PHOTO_COUNT).map { "similar-baseline-%02d.jpg".format(it) }

    @Before
    fun requireIsolatedEmulator() {
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(InstrumentationRegistry.getArguments().getString("allowSyntheticMediaProbe") == "true")
    }

    @Test
    fun coldWarmAndEditedInput() = runBlocking {
        val repository = LocalImageRepository(ctx)
        assertTrue("Fresh emulator gallery required", repository.loadAllData().allImages.isEmpty())
        val fixtureUris = names.map(::insertPhoto)
        fixtureUris.forEach(::awaitReadable)
        val initial = awaitRows(repository)
        val editedBefore = initial.single { it.displayName == names.last() }
        val engine = RecommendationEngine.getInstance(ctx)
        val cache = ImageHashCache.getInstance(ctx)
        assertTrue(cachedHashes(cache, initial).isEmpty())
        AppPreferences(ctx).apply {
            recommendMode = RecommendMode.SIMILAR
            hasCompletedOnboarding = true
            hasAcknowledgedDisclaimer = true
        }

        val cold = measure("cold", rebuilds = 1, pairs = PAIR_COUNT, cached = 0, computes = PHOTO_COUNT) {
            engine.getNextSimilarGroup(initial)
        }
        assertMembers(cold, initial)
        val hashesBefore = cachedHashes(cache, initial)
        assertEquals(PHOTO_COUNT, hashesBefore.values.count { it.isSuccess })

        val warm = measure("warm", rebuilds = 0, pairs = 0, cached = 0, computes = 0) {
            engine.getNextSimilarGroup(initial.reversed())
        }
        assertMembers(warm, initial)
        assertEquals(cold?.id, warm?.id)

        // MediaStore timestamps have one-second resolution. Advance beyond the row's old version.
        val nextSecond = editedBefore.dateModified / 1000 * 1000 + 1000
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (System.currentTimeMillis() < nextSecond && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(25)
        }
        check(System.currentTimeMillis() >= nextSecond)
        val editedUri = fixtureUris.last()
        setPending(editedUri, true)
        writePhoto(editedUri, reverseGradient = true)
        setPending(editedUri, false)
        awaitReadable(editedUri)
        val updated = awaitRows(repository, editedAfter = editedBefore.dateModified)
        val editedAfter = updated.single { it.displayName == names.last() }
        assertEquals(editedBefore.toHashKey(), editedAfter.toHashKey())
        assertTrue(editedAfter.dateModified > editedBefore.dateModified)
        assertEquals(initial.dropLast(1), updated.dropLast(1))
        val hashesAfterEdit = cachedHashes(cache, updated)
        assertEquals(hashesBefore - editedBefore.toHashKey(), hashesAfterEdit)

        val edited = measure("edited", rebuilds = 1, pairs = PAIR_COUNT, cached = PHOTO_COUNT - 1, computes = 1) {
            engine.getNextSimilarGroup(updated)
        }
        assertMembers(edited, updated.dropLast(1))
        val updatedHashes = cachedHashes(cache, updated)
        assertEquals(PHOTO_COUNT, updatedHashes.values.count { it.isSuccess })
        val oldHash = hashesBefore.getValue(editedBefore.toHashKey()).hash
        assertTrue(updatedHashes.getValue(editedAfter.toHashKey()).hash != oldHash)
        // The next host stage keeps these fixtures and the cache intact for a real process restart.
    }

    @Test
    fun restartedDeckUsesPersistedHashes(): Unit = runBlocking {
        val rows = awaitRows(LocalImageRepository(ctx))
        try {
            val prefs = AppPreferences(ctx)
            assertEquals(RecommendMode.SIMILAR, prefs.recommendMode)
            assertTrue(prefs.hasCompletedOnboarding)
            assertTrue(prefs.hasAcknowledgedDisclaimer)
            assertEquals(PHOTO_COUNT, cachedHashes(ImageHashCache.getInstance(ctx), rows).values.count { it.isSuccess })
            val activity = measure("restart-deck", rebuilds = 1, pairs = PAIR_COUNT, cached = PHOTO_COUNT, computes = 0) {
                ins.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    .also { ui.waitFor("去选片") }
            }
            try {
                ui.tap("去选片")
                ui.waitFor("连拍选片")
                ui.waitFor("11 张 ·")
            } finally {
                ins.runOnMainSync { activity.finish() }
            }
        } finally {
            rows.forEach { ctx.contentResolver.delete(it.uri, null, null) }
        }
    }

    private fun insertPhoto(name: String): Uri {
        val uri = requireNotNull(ctx.contentResolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/SimilarGroupBaseline/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        writePhoto(uri, reverseGradient = false)
        setPending(uri, false)
        return uri
    }

    private fun setPending(uri: Uri, pending: Boolean) {
        assertEquals(1, ctx.contentResolver.update(uri, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, if (pending) 1 else 0)
        }, null, null))
    }

    private fun writePhoto(uri: Uri, reverseGradient: Boolean) {
        val bitmap = Bitmap.createBitmap(144, 144, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            val paint = Paint()
            for (column in 0..8) {
                val gray = 20 + (if (reverseGradient) 8 - column else column) * 25
                paint.color = Color.rgb(gray, gray, gray)
                canvas.drawRect(column * 16f, 0f, (column + 1) * 16f, 144f, paint)
            }
            requireNotNull(ctx.contentResolver.openOutputStream(uri, "wt")).use { stream ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, stream))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun awaitReadable(uri: Uri) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val decodeReady = runCatching {
                ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
                options.outWidth == 144 && options.outHeight == 144
            }.getOrDefault(false)
            if (decodeReady) return
            SystemClock.sleep(150)
        }
        error("Fixture could not be decoded: $uri")
    }

    private suspend fun awaitRows(repository: LocalImageRepository, editedAfter: Long = -1): List<ImageFile> {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline) {
            val rows = repository.loadAllData().allImages.sortedBy { it.displayName }
            if (rows.map { it.displayName } == names && rows.last().dateModified > editedAfter) return rows
            SystemClock.sleep(150)
        }
        error("Expected exactly $PHOTO_COUNT fixture rows with the current content version")
    }

    private fun cachedHashes(cache: ImageHashCache, rows: List<ImageFile>) =
        cache.getHashesBatch(rows.map { it.toHashKey() }, rows.associate { it.toHashKey() to it.dateModified })

    private fun assertMembers(group: SimilarGroup?, expected: List<ImageFile>) {
        assertEquals(expected.map { it.toHashKey() }.toSet(), group?.images?.map { it.toHashKey() }?.toSet())
    }

    private suspend fun <T> measure(
        stage: String,
        rebuilds: Int,
        pairs: Int,
        cached: Int,
        computes: Int,
        action: suspend () -> T
    ): T {
        val begin = "measure $stage begin"
        val end = "measure $stage end"
        Log.i(TAG, begin)
        val started = SystemClock.elapsedRealtimeNanos()
        val result = action()
        val elapsedMs = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000
        Log.i(TAG, end)
        val pid = Process.myPid()
        val messages = ui.shell("logcat -d --pid=$pid -v brief -s $TAG RecommendationEngine SimilarGroupDetector")
            .lineSequence().mapNotNull { it.substringAfter(": ", "").trim().takeIf(String::isNotEmpty) }
            .toList()
        val startIndex = messages.indexOfLast { it == begin }
        val endIndex = messages.indexOfLast { it == end }
        check(startIndex >= 0 && endIndex > startIndex) { "Missing log markers for $stage: $messages" }
        val span = messages.subList(startIndex + 1, endIndex)
        val candidateBatches = span.mapNotNull { CANDIDATES.matchEntire(it)?.destructured }
        val comparedPairs = candidateBatches.sumOf { (pairCount, _) -> pairCount.toInt() }
        val candidates = candidateBatches.sumOf { (_, imageCount) -> imageCount.toInt() }
        val requests = span.mapNotNull { COMPUTES.matchEntire(it)?.groupValues?.get(1)?.toInt() }
        val rebuildStarts = span.count { it == "Detecting similar groups..." }
        val completed = span.count { GROUPS.matchEntire(it) != null }
        assertEquals("$stage rebuild count", rebuilds, rebuildStarts)
        assertEquals("$stage completed rebuild count (detector and engine log each)", rebuilds * 2, completed)
        assertEquals("$stage candidate report count", rebuilds, candidateBatches.size)
        assertEquals("$stage hash report count", rebuilds, requests.size)
        assertEquals("$stage candidate pair comparisons", pairs, comparedPairs)
        assertEquals("$stage hash computations requested", computes, requests.sum())
        assertEquals("$stage version-matching hash cache hits", cached, candidates - requests.sum())
        Log.i(TAG, "result stage=$stage pid=$pid input=$PHOTO_COUNT rebuilds=$rebuildStarts pairs=$comparedPairs " +
            "hashCandidates=$candidates hashHits=${candidates - requests.sum()} hashComputes=${requests.sum()} elapsedMs=$elapsedMs")
        return result
    }

    companion object {
        private const val TAG = "SimilarGroupBaseline"
        private const val PHOTO_COUNT = 12
        private const val PAIR_COUNT = PHOTO_COUNT * (PHOTO_COUNT - 1) / 2
        private val CANDIDATES = Regex("Found (\\d+) candidate pairs, (\\d+) unique images")
        private val COMPUTES = Regex("Need to compute hash for (\\d+) images")
        private val GROUPS = Regex("Detected \\d+ similar groups")
    }
}
