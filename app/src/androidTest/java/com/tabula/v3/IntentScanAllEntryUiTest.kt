package com.tabula.v3

import android.content.Context
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.intent.IntentAssistService
import com.tabula.v3.data.intent.IntentOcrCache
import com.tabula.v3.data.intent.IntentReviewSessionStore
import com.tabula.v3.data.intent.IntentTesseractFactory
import com.tabula.v3.data.intent.IntentVerdictCache
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.repository.LocalImageRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IntentScanAllEntryUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    /** Move exactly one row at a time AFTER the timed scan. Swipes can skip several rows. */
    private fun scrollToRow(index: Int) {
        compose.onNode(
            hasScrollToIndexAction() and hasAnyDescendant(hasContentDescription("预览 bench-", substring = true)),
            useUnmergedTree = true
        ).performScrollToIndex(index)
        compose.waitForIdle()
    }

    private val benchmark = IntentBatchPageBenchmark()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Before
    fun setUp() {
        check(BuildConfig.DEBUG && context.packageName == "com.tabula.v3.recyclebin.test")
        check(PartialSelectionUi.shell("getprop ro.kernel.qemu").trim() == "1")
        MainActivity.manualIntentSegmentsForDebugTest = true
        benchmark.setUp()
    }

    @After
    fun cleanUp() {
        MainActivity.manualIntentSegmentsForDebugTest = false
        benchmark.cleanUp()
    }

    private fun prepareColdPass() = resetSyntheticScan(context)

    @Test
    fun comparesScanAllWithManualOn96Fixtures() {
        val preferences = AppPreferences(context)
        val originalService = preferences.intentAssistService
        preferences.intentAssistService = IntentAssistService.DEEPSEEK
        try {
            benchmark.compareScanAll(::prepareColdPass, ::scrollToRow) { path, names ->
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
                scrollTo = ::scrollToRow,
                configure = { candidate, decisionTime ->
                    prepareColdPass()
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

// Only synthetic, disposable emulator runs use a cold store. Upgrade verification never calls this.
internal fun resetSyntheticScan(context: Context) {
    check(BuildConfig.DEBUG && context.packageName == "com.tabula.v3.recyclebin.test")
    check(PartialSelectionUi.shell("getprop ro.kernel.qemu").trim() == "1")
    IntentTesseractFactory.shutdown()
    IntentOcrCache.get(context).clear()
    val store = IntentReviewSessionStore(context)
    try {
        runBlocking { store.clear() }
    } finally {
        store.close()
    }
}
