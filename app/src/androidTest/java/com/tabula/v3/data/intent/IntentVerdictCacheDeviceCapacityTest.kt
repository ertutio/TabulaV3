package com.tabula.v3.data.intent

import android.content.Context
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Run each method in a separate instrumentation invocation with the same capacity and sample. */
@RunWith(AndroidJUnit4::class)
class IntentVerdictCacheDeviceCapacityTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun seedAndMeasureWrite() {
        val sample = benchmarkSample()
        assertTrue("Could not reset the sample preferences", context.deleteSharedPreferences(sample.name))
        val prefs = context.getSharedPreferences(sample.name, Context.MODE_PRIVATE)
        assertTrue("The sample must start with empty preferences", prefs.all.isEmpty())
        val cache = IntentVerdictCache(prefs, sample.capacity)
        val writes = (1..sample.capacity).map(::fixture)

        val started = SystemClock.elapsedRealtimeNanos()
        cache.writeBatch(writes, ENGINE, ASSIST)
        val applyReturned = SystemClock.elapsedRealtimeNanos()
        // A synchronous edit on the same preferences waits behind the pending apply(). With
        // no mutations of its own, this barrier adds no entries to the file being measured.
        val committed = prefs.edit().commit()
        val finished = SystemClock.elapsedRealtimeNanos()

        assertTrue("The disk write barrier failed", committed)
        val bytes = sampleFileBytes(sample)
        val retained = cache.size()
        assertEquals(sample.capacity, retained)
        assertEquals(VERDICT, read(cache, writes.last()))
        report("write", sample, bytes, finished - started, retained, applyReturned - started)
    }

    @Test
    fun measureColdRead() {
        val sample = benchmarkSample()
        val firstRead = fixture(sample.capacity)

        // The test has not opened this preferences file in the new instrumentation process.
        // Include the asynchronous load started by getSharedPreferences and the first decode.
        val started = SystemClock.elapsedRealtimeNanos()
        val prefs = context.getSharedPreferences(sample.name, Context.MODE_PRIVATE)
        val cache = IntentVerdictCache(prefs, sample.capacity)
        val verdict = read(cache, firstRead)
        val finished = SystemClock.elapsedRealtimeNanos()

        assertEquals("A new process must read the persisted verdict", VERDICT, verdict)
        val bytes = sampleFileBytes(sample)
        val retained = cache.size()
        assertEquals(sample.capacity, retained)
        for (id in 1 until sample.capacity) {
            assertEquals("Persisted verdict $id", VERDICT, read(cache, fixture(id)))
        }
        report("read", sample, bytes, finished - started, retained)
    }

    private fun benchmarkSample(): Sample {
        val arguments = InstrumentationRegistry.getArguments()
        val requestedCapacity = arguments.getString("capacity")
        val requestedSample = arguments.getString("sample")
        assumeTrue("Supply capacity and sample to run this benchmark", requestedCapacity != null || requestedSample != null)
        val capacity = requireNotNull(requestedCapacity?.toIntOrNull()) { "Missing or invalid capacity" }
        val sample = requireNotNull(requestedSample?.toIntOrNull()) { "Missing or invalid sample" }
        require(capacity in listOf(400, 800, 1200)) { "Capacity must be 400, 800, or 1200" }
        require(sample > 0) { "Sample must be positive" }
        return Sample(capacity, sample)
    }

    private fun sampleFileBytes(sample: Sample): Long {
        val file = File(context.dataDir, "shared_prefs/${sample.name}.xml")
        val bytes = file.length()
        assertTrue("The preferences file must exist and be nonempty", bytes > 0)
        return bytes
    }

    private fun fixture(id: Int): IntentVerdictCache.Write {
        return IntentVerdictCache.Write(
            identityKey = "external_primary|${1_000_000 + id}",
            verdict = VERDICT,
            mediaFingerprint = IntentVerdictCache.mediaFingerprint(
                volumeName = "external_primary",
                id = 1_000_000L + id,
                size = 240_000L + id,
                dateModified = 1_795_900_000L
            )
        )
    }

    private fun read(cache: IntentVerdictCache, fixture: IntentVerdictCache.Write): IntentVerdict? =
        cache.read(fixture.identityKey, fixture.mediaFingerprint, ENGINE, ASSIST, FIXED_NOW)

    private fun report(
        phase: String,
        sample: Sample,
        bytes: Long,
        duration: Long,
        retained: Int,
        applyReturn: Long? = null
    ) {
        val line = "TABULA_CACHE_SAMPLE phase=$phase capacity=${sample.capacity} " +
            "sample=${sample.id} pid=${Process.myPid()} bytes=$bytes duration_ns=$duration retained=$retained" +
            (applyReturn?.let { " apply_return_ns=$it" } ?: "")
        instrumentation.sendStatus(2, Bundle().apply { putString("stream", "$line\n") })
    }

    private data class Sample(val capacity: Int, val id: Int) {
        val name = "intent_verdict_device_capacity_${capacity}_$id"
    }

    private companion object {
        const val FIXED_NOW = 1_796_000_000_000L
        const val ENGINE = "tesseract-zh-en"
        const val ASSIST = "assist-off"

        val VERDICT = IntentVerdict(
            category = IntentCategory.EXPIRED_COUPON,
            recommendation = IntentRecommendation.RECOMMEND,
            expiry = ExpiryState.EXPIRED,
            reason = "合成优惠券已截止，建议清理",
            signals = setOf(IntentSignal.COUPON, IntentSignal.EXPIRY_DATE),
            ocrConfidence = 0.88f,
            deadlineMillis = 1_794_000_000_000L
        )
    }
}
