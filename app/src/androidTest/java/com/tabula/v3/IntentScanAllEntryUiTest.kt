package com.tabula.v3

import android.app.Activity
import android.content.Context
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IntentScanAllEntryUiTest {
    // Use only the actual list's scroll action and only after timing has finished.
    // A Compose test rule would replace the app clock during the real-time OCR and startup.
    private fun scrollToRow(activity: Activity, index: Int) {
        var accepted = false
        instrumentation.runOnMainSync {
            fun containsFixture(node: SemanticsNode): Boolean =
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .any { it.startsWith("预览 bench-") } || node.children.any(::containsFixture)

            fun scroll(node: SemanticsNode): Boolean {
                val move = node.config.getOrNull(SemanticsActions.ScrollToIndex)?.action
                if (move != null && containsFixture(node)) return move(index)
                return node.children.any(::scroll)
            }

            fun visit(view: View): Boolean = when (view) {
                is RootForTest -> scroll(view.semanticsOwner.unmergedRootSemanticsNode)
                is ViewGroup -> (0 until view.childCount).any { visit(view.getChildAt(it)) }
                else -> false
            }
            accepted = visit(activity.window.decorView)
        }
        check(accepted) { "Candidate list did not accept index $index" }
        instrumentation.waitForIdleSync()
        SystemClock.sleep(160) // Let the new accessibility bounds reach UiAutomation.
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
