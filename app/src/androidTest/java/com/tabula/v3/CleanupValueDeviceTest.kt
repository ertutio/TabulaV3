package com.tabula.v3

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.cleanup.StagedCleanupRules
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.intent.AssistTransport
import com.tabula.v3.data.intent.DeepSeekTextAssist
import com.tabula.v3.data.intent.IntentAssistService
import com.tabula.v3.data.intent.IntentBatchBuilder
import com.tabula.v3.data.intent.IntentReviewSessionStore
import com.tabula.v3.data.intent.IntentTesseractFactory
import com.tabula.v3.data.intent.TesseractTextRecognizer
import com.tabula.v3.data.intent.TextRecognizer
import com.tabula.v3.data.intent.applyRecoveredIntentReviews
import com.tabula.v3.data.intent.reviewCachePrefix
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.ui.screens.IntentCardOrder
import com.tabula.v3.ui.screens.IntentCardPool
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Same 50 labeled files in one disposable emulator. No real account, API call or deletion. */
@RunWith(AndroidJUnit4::class)
class CleanupValueDeviceTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val ui = PartialSelectionUi
    private val prefs = AppPreferences(ctx)
    private val benchmark = IntentBatchPageBenchmark()
    private val provider = IntentAssistService.DEEPSEEK
    private val output = File(ctx.filesDir, "cleanup-value.jsonl")
    private val calls = AtomicInteger()
    private val labels by lazy {
        val data = ins.context.assets.open("intent_samples/golden.json").bufferedReader().use { it.readText() }
        val rows = JSONObject(data).getJSONArray("samples")
        (0 until rows.length()).associate { i ->
            val row = rows.getJSONObject(i)
            row.getString("file") to row.getString("expectation")
        }
    }

    @Test
    fun compareTimeLocalAndTextOnTheSamePhotos() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("cleanupValue") == "true")
        check(BuildConfig.DEBUG && ctx.packageName == "com.tabula.v3.recyclebin.test")
        check(ui.shell("getprop ro.kernel.qemu").trim() == "1")
        check(!provider.keyStore(ctx).hasKey())
        check(labels.size == 50)
        val original = prefs.intentAssistService
        val consent = prefs.hasPersistentIntentAssistPermission(provider)
        DeepSeekTextAssist.overrideTransportForDebugTest(object : AssistTransport {
            override fun post(
                url: String, body: String, authHeader: String, timeoutMillis: Int, headers: Map<String, String>
            ): String {
                calls.incrementAndGet()
                return """{"choices":[{"message":{"content":"NONE"}}]}"""
            }
        })
        try {
            benchmark.setUp()
            prefs.intentAssistService = provider
            check(provider.keyStore(ctx).write("fixture-only-no-network"))
            output.writeText("")
            val names = benchmark.stageLabeledFixtures(labels.keys)
            val library = runBlocking { LocalImageRepository(ctx).loadAllData().allImages }
                .filter { it.displayName in names }
            val time = System.currentTimeMillis()
            val photos = StagedCleanupRules.select(
                library, library.mapNotNull(StagedCleanupRules::stagedSourceKeyOf).distinct(), nowMillis = time
            ).allCandidateImages
            assertEquals(50, photos.size)
            val timeOrder = photos.map { it.displayName }
            val identities = photos.associateBy(::cleanupIdentityKey)
            val days = photos.map { it.dateAdded / 86_400_000L }.distinct().size
            val bin = RecycleBinManager.getInstance(ctx)
            val before = runBlocking { bin.loadRecycleBin() }
            MainActivity.intentDecisionTimeForBenchmark = time
            listOf(false, true, true, false, false, true).forEachIndexed { pass, assisted ->
                resetSyntheticScan(ctx)
                benchmark.clearVerdicts()
                prefs.setPersistentIntentAssistPermission(provider, assisted)
                calls.set(0)
                val attempts = AtomicInteger()
                val engine = TesseractTextRecognizer(ctx)
                IntentTesseractFactory.override(object : TextRecognizer by engine {
                    override suspend fun recognize(bitmap: Bitmap) =
                        engine.recognize(bitmap).also { attempts.incrementAndGet() }
                })
                val activity = benchmark.launchActivity()
                val store = IntentReviewSessionStore(ctx)
                try {
                    ui.waitFor("回收站", 60000)
                    ui.tap("设置")
                    val entry = ui.waitFor("暂存清理")
                    val start = SystemClock.elapsedRealtime()
                    ui.clickNode(entry, "open-time")
                    ui.waitFor("换来源")
                    ui.await("interactive thumbnail", {
                        val items = mutableListOf<AccessibilityNodeInfo>()
                        ui.findAll(ins.uiAutomation.rootInActiveWindow, "bench-", items)
                        items.any { item ->
                            generateSequence(item) { it.parent }.take(4).any { it.isClickable && it.isEnabled }
                        }
                    })
                    val gridMs = SystemClock.elapsedRealtime() - start
                    val content = ui.waitFor("按内容")
                    val open = SystemClock.elapsedRealtime()
                    ui.clickNode(content, "open-cards")
                    ui.await("first actionable photo", {
                        val node = ui.find(ins.uiAutomation.rootInActiveWindow, "当前候选 bench-")
                        node?.actionList?.any { it.label?.toString() == "加入待清" } == true
                    }, 120000)
                    val firstMs = SystemClock.elapsedRealtime() - open
                    val firstVisible = ui.waitFor("当前候选 bench-").contentDescription.toString()
                    ui.await("complete page", {
                        val root = ins.uiAutomation.rootInActiveWindow
                        ui.find(root, "本地检查完成") != null && ui.find(root, "停止") == null &&
                            (!assisted || ui.find(root, "已复核") != null)
                    }, 300000)
                    val current = ui.waitFor("当前候选 bench-")
                    assertEquals(firstVisible, current.contentDescription.toString())
                    val firstName = firstVisible.removePrefix("当前候选 ")
                    val cursor = cleanupIdentityKey(photos.single { it.displayName == firstName })
                    fun saved() = runBlocking {
                        store.restore(prefs.stagedCleanupSourceKeys, photos, engine.engineId, time, provider.reviewCachePrefix())
                    }
                    ui.await("50 stored checks", { saved()?.checked?.size == photos.size })
                    val snapshot = checkNotNull(saved())
                    val reviews = snapshot.completedReviews[provider.reviewCachePrefix()].orEmpty()
                    assertEquals(50, attempts.get())
                    assertEquals(assisted, calls.get() > 0)
                    assertEquals(calls.get(), reviews.size)
                    val checked = applyRecoveredIntentReviews(snapshot.checked, reviews)
                    val visible = IntentBatchBuilder.assembleCandidates(checked, 10)
                    val pool = IntentCardPool(visible.ordered + visible.uncertain + checked)
                    // The user waits on the first actionable card until publishing finishes.
                    // The initial card is already visible. A resume cursor would instead jump to
                    // a position in a newly ranked pool, which is a different interaction.
                    val cards = pool.publish(IntentCardOrder(listOf(cursor)), null)
                        .keys.map { identities.getValue(it).displayName }
                    assertEquals(firstName, cards.first())
                    check(current.text.toString().startsWith("1 / ${cards.size} "))
                    val cardResult = score(cards)
                    val inspected = verifyCardPath(cards)
                    assertEquals(cardResult.optInt("viewedFor10", cards.size), inspected)
                    cardResult.put("observedActions", inspected)
                    val timeResult = score(timeOrder)
                    if (pass == 5) {
                        ui.tap("按时间")
                        ui.waitFor("换来源")
                        timeResult.put("observedScrolls", selectTenInGrid(timeOrder))
                    }
                    val row = JSONObject().put("pass", pass + 1).put("mode", if (assisted) "stub-NONE" else "local")
                        .put("dateBuckets", days).put("ocr", attempts.get()).put("simulatedRequests", calls.get())
                        .put("gridMs", gridMs).put("cardMs", firstMs)
                        .put("time", timeResult).put("cards", cardResult)
                    output.appendText("$row\n")
                    assertEquals(before, runBlocking { bin.loadRecycleBin() })
                } catch (error: Throwable) {
                    ui.dumpTree("value-pass-${pass + 1}")
                    ui.saveScreenshot("value-pass-${pass + 1}")
                    throw error
                } finally {
                    store.close()
                    benchmark.finishActivity(activity)
                }
            }
        } finally {
            MainActivity.intentDecisionTimeForBenchmark = null
            prefs.setPersistentIntentAssistPermission(provider, consent)
            provider.keyStore(ctx).delete()
            prefs.intentAssistService = original
            DeepSeekTextAssist.overrideTransportForDebugTest(null)
            IntentTesseractFactory.shutdown()
            benchmark.cleanUp()
        }
    }

    private fun isTarget(file: String) =
        labels.getValue(file.drop("bench-0000-".length)) in setOf("recommend", "lower_priority")

    private fun verifyCardPath(order: List<String>): Int {
        var picked = 0
        for ((index, photo) in order.withIndex()) {
            ui.await("expected card ${index + 1}", {
                if (android.os.Build.VERSION.SDK_INT >= 33) ins.uiAutomation.clearCache()
                ui.find(ins.uiAutomation.rootInActiveWindow, "当前候选 $photo") != null
            })
            val current = ui.waitFor("当前候选 $photo")
            check(current.text.toString().startsWith("${index + 1} / ${order.size} "))
            if (isTarget(photo)) {
                val mark = current.actionList.single { it.label?.toString() == "加入待清" }
                check(current.performAction(mark.id))
                picked++
                ui.waitFor("待清单 · $picked 张")
                if (picked == 10) return index + 1
            } else {
                // Left advances a card with the default shuffle gesture on the Pixel 6 AVD.
                ui.shell("input swipe 840 1250 160 1250 320")
            }
        }
        return order.size
    }

    /** One explicit pass through the same deterministic grid, excluding the final commit action. */
    private fun selectTenInGrid(timeOrder: List<String>): Int {
        var scrolls = 0
        timeOrder.filter(::isTarget).take(10).forEachIndexed { index, name ->
            fun freshRoot(): AccessibilityNodeInfo? {
                if (android.os.Build.VERSION.SDK_INT >= 33) ins.uiAutomation.clearCache()
                return ins.uiAutomation.rootInActiveWindow
            }
            fun target(root: AccessibilityNodeInfo? = freshRoot()): AccessibilityNodeInfo? {
                val possible = mutableListOf<AccessibilityNodeInfo>()
                ui.findAll(root, name, possible)
                return possible.firstOrNull {
                    val bounds = android.graphics.Rect().also(it::getBoundsInScreen)
                    it.contentDescription?.toString() == name && it.parent?.isClickable == true &&
                        bounds.height() >= bounds.width() / 2
                }
            }
            while (target() == null && scrolls < 30) {
                ui.shell("input swipe 540 1650 540 1210 600")
                SystemClock.sleep(450)
                scrolls++
            }
            ui.clickNode(checkNotNull(target()) { "Grid did not show $name" }, "time-pick-${index + 1}")
            ui.await("selected grid photo ${index + 1}", {
                // Compose sends the row and bottom-bar events separately. Read both
                // from a fresh tree and never retry the toggle itself.
                val root = freshRoot()
                ui.find(root, "移入回收站（${index + 1} 张）") != null &&
                    ui.find(target(root)?.parent, "已选中") != null
            })
        }
        return scrolls
    }

    private fun score(order: List<String>): JSONObject {
        val labelsInOrder = order.map { labels.getValue(it.drop("bench-0000-".length)) }
        val top = labelsInOrder.take(10)
        val targets = setOf("recommend", "lower_priority")
        val tenth = labelsInOrder.indices.filter { labelsInOrder[it] in targets }.getOrNull(9)
        return JSONObject().put("count", order.size).put("top10", JSONArray(order.take(10)))
            .put("clean", top.count { it in targets }).put("keep", top.count { it == "keep" })
            .put("uncertain", top.count { it == "uncertain" })
            .put("viewedFor10", tenth?.plus(1) ?: JSONObject.NULL)
            .put("order", JSONArray(order))
    }
}
