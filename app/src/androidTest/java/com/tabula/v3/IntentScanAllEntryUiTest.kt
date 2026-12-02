package com.tabula.v3

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.intent.IntentAssistService
import com.tabula.v3.data.intent.IntentTesseractFactory
import com.tabula.v3.data.intent.IntentVerdictCache
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.repository.LocalImageRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IntentScanAllEntryUiTest {
    private val benchmark = IntentBatchPageBenchmark()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Before
    fun setUp() = benchmark.setUp()

    @After
    fun cleanUp() = benchmark.cleanUp()

    @Test
    fun comparesScanAllWithManualOn96Fixtures() {
        val preferences = AppPreferences(context)
        val originalService = preferences.intentAssistService
        preferences.intentAssistService = IntentAssistService.DEEPSEEK
        try {
            benchmark.compareScanAll { path, names ->
                captureScanAllEvidence(instrumentation, context, "scan-all-benchmark-$path-complete")
                readClassifications(names)
            }
        } finally {
            preferences.intentAssistService = originalService
        }
    }

    @Test
    fun comparesFirstPublicationOn96FixturesInBothOrders() {
        try {
            benchmark.compareFirstPublication(
                configure = { candidate, decisionTime ->
                    IntentTesseractFactory.shutdown()
                    MainActivity.intentEarlyPublicationForBenchmark = candidate
                    MainActivity.intentDecisionTimeForBenchmark = decisionTime
                },
                readResult = { sample, names, decisionTime ->
                    captureScanAllEvidence(instrumentation, context, "$sample-complete")
                    readClassifications(names, decisionTime)
                }
            )
        } finally {
            IntentTesseractFactory.shutdown()
            MainActivity.intentEarlyPublicationForBenchmark = null
            MainActivity.intentDecisionTimeForBenchmark = null
        }
    }

    private fun readClassifications(names: Set<String>, nowMillis: Long = System.currentTimeMillis()): Map<String, String> {
        val images = runBlocking { LocalImageRepository(context).loadAllData().allImages }
            .filter { it.displayName in names }
        check(images.size == names.size && images.mapTo(mutableSetOf()) { it.displayName } == names)
        val cache = IntentVerdictCache(
            context.getSharedPreferences("tabula_intent_verdicts", Context.MODE_PRIVATE)
        )
        val engine = IntentTesseractFactory.get(context).engineId
        return images.associate { image ->
            val fingerprint = IntentVerdictCache.mediaFingerprint(
                image.volumeName, image.id, image.size, image.dateModified
            )
            val verdict = checkNotNull(cache.read(cleanupIdentityKey(image), fingerprint, engine, "assist-off", nowMillis)) {
                "Missing verdict for ${image.displayName}"
            }
            image.displayName to "${verdict.category.name}|${verdict.recommendation.name}|${verdict.expiry.name}"
        }
    }
}
