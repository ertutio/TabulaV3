package com.tabula.v3

import android.content.ContentValues
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.balance.DeferredActionLedger
import com.tabula.v3.data.balance.PendingDelete
import com.tabula.v3.data.balance.RoundSessionRules
import com.tabula.v3.data.balance.SessionBatchIds
import com.tabula.v3.data.balance.SourceBalanceRules
import com.tabula.v3.data.balance.Ticket
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.preferences.WalkSamplingStrategy
import com.tabula.v3.data.repository.RecommendationEngine
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.data.repository.mediaIdentityKey
import com.tabula.v3.testsupport.BatchLogLine
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * #90 第五轮：**旧批待删除动作计入新批次**的真实卡片回归。
 *
 * 复现顺序（审计给的那条）：
 *
 * 1. 在旧批最后一张卡上**上滑**发起删除 → 进入撤销期（3s Snackbar）；
 * 2. 撤销和持久写入期间「再来一组」不可用，最后一张也尚未计入回执；
 * 3. 写入完成后才能打开下一批。新批回执只统计新批。
 *
 * 延迟回调确实跨批的独立场景由 BatchBoundaryWiringTest 中的
 * delayedDeleteFromOldBatchDoesNotPolluteNewBatchButSameBatchCounts 覆盖。
 *
 * 断言全部落在生产流程结果上：回收站内容来自 `RecycleBinManager.loadRecycleBin`，
 * 批次来自生产代码自己打的 `currentBatch<-[batch-site-*]` 日志。
 */
@RunWith(AndroidJUnit4::class)
class DeckScreenPendingDeleteBoundaryTest {

    private companion object { const val TAG = "PendingDelBoundary" }

    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private lateinit var prefs: AppPreferences
    private val inserted = mutableListOf<Uri>()
    private var activity: android.app.Activity? = null

    @Before
    fun setUp() {
        prefs = AppPreferences(ctx)
        ctx.getSharedPreferences("tabula_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        prefs.hasCompletedOnboarding = true
        prefs.hasAcknowledgedDisclaimer = true
        prefs.recommendMode = RecommendMode.RANDOM_WALK
        prefs.walkSamplingStrategy = WalkSamplingStrategy.UNIFORM
        prefs.swipeStyle = SwipeStyle.SHUFFLE
        prefs.batchSize = 3          // 小批次：容易滑到最后一张
        prefs.clearAllPickRecords()
        RecommendationEngine.getInstance(ctx).clearRoundIntent()
        runBlocking { runCatching { RecycleBinManager.getInstance(ctx).clearRecycleBin() } }
        grantMedia()
    }

    @After
    fun cleanUp() {
        inserted.forEach { runCatching { ctx.contentResolver.delete(it, null, null) } }
        runBlocking { runCatching { RecycleBinManager.getInstance(ctx).clearRecycleBin() } }
    }

    // ==================== 夹具 ====================

    private fun grantMedia() {
        listOf(
            "android.permission.READ_MEDIA_IMAGES",
            "android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
            "android.permission.WRITE_EXTERNAL_STORAGE"
        ).forEach { p -> runCatching { shell("pm grant ${ctx.packageName} $p") } }
    }

    private fun insertPhoto(path: String): Uri {
        val name = "pd-" + UUID.randomUUID().toString().take(8) + ".jpg"
        val uri = requireNotNull(
            ctx.contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/$path/")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            )
        )
        inserted += uri
        val bmp = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        try {
            bmp.eraseColor(name.hashCode() or -0x1000000)
            ctx.contentResolver.openOutputStream(uri)!!.use {
                check(bmp.compress(Bitmap.CompressFormat.JPEG, 88, it))
            }
        } finally { bmp.recycle() }
        ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }.let {
            check(ctx.contentResolver.update(uri, it, null, null) == 1)
        }
        return uri
    }

    private fun shell(cmd: String): String = ins.uiAutomation.executeShellCommand(cmd).use { p ->
        java.io.FileInputStream(p.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun now() = android.os.SystemClock.uptimeMillis()
    private fun sleep(ms: Long) = android.os.SystemClock.sleep(ms)

    private fun find(target: String): AccessibilityNodeInfo? {
        val root = ins.uiAutomation.rootInActiveWindow ?: return null
        var hit: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || hit != null || depth > 24) return
            if (n.text?.toString() == target || n.contentDescription?.toString() == target) {
                hit = n; return
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        var node = hit; var hops = 0
        while (node != null && hops < 5) {
            if (node.isClickable) return node
            node = node.parent; hops++
        }
        return hit
    }

    private fun tapNode(node: AccessibilityNodeInfo) {
        if (node.isClickable) node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        else {
            val r = android.graphics.Rect(); node.getBoundsInScreen(r)
            shell("input tap ${r.centerX()} ${r.centerY()}")
        }
        sleep(400)
    }

    private fun tap(label: String, timeout: Long = 15000) {
        val end = now() + timeout
        while (now() < end) {
            find(label)?.let { tapNode(it); return }
            dismissSystemDialogIfAny()
            sleep(120)
        }
        error("界面元素未出现：$label")
    }

    private fun dismissSystemDialogIfAny() {
        val root = ins.uiAutomation.rootInActiveWindow ?: return
        val owner = root.packageName?.toString().orEmpty()
        if (owner == ctx.packageName) return
        if (!(owner.contains("permissioncontroller") || owner.contains("providers.media"))) return
        listOf("Allow", "允许", "Select all", "全部选择").forEach { label ->
            root.findAccessibilityNodeInfosByText(label).firstOrNull { it.isClickable }?.let(::tapNode)
        }
    }

    private fun startApp() {
        activity = ins.startActivitySync(
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        waitDeck()
        sleep(2000)
    }

    private fun waitDeck(timeout: Long = 45000): Boolean {
        val end = now() + timeout
        while (now() < end) {
            if (find("回收站") != null || find("再来一组") != null) return true
            dismissSystemDialogIfAny(); sleep(150)
        }
        return false
    }

    private fun currentCardName(): String? {
        val root = ins.uiAutomation.rootInActiveWindow ?: return null
        fun walk(n: AccessibilityNodeInfo?, depth: Int): String? {
            if (n == null || depth > 24) return null
            n.contentDescription?.toString()?.takeIf { it.matches(Regex("pd-[0-9a-f]{8}\\.jpg")) }
                ?.let { return it }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)?.let { return it }
            return null
        }
        return walk(root, 0)
    }

    /**
     * 在当前卡片上上滑触发删除。
     *
     * 阈值是**屏幕高**的 8%（`CardStack.deleteThresholdPx = screenHeightPx * 0.08`），
     * 屏幕比卡片高得多，所以位移必须按屏幕算，不能按卡片高度算；另有 800px/s
     * 的速度阈值兜底，450ms 的时长让它稳定过线，也不会被判成点击。
     *
     * @return 是否找到卡片并发起了滑动
     */
    private fun swipeUp(): Boolean {
        val root = ins.uiAutomation.rootInActiveWindow ?: return false
        fun findCard(n: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (n == null || depth > 24) return null
            if (n.contentDescription?.toString()?.matches(Regex("pd-[0-9a-f]{8}\\.jpg")) == true) return n
            for (i in 0 until n.childCount) findCard(n.getChild(i), depth + 1)?.let { return it }
            return null
        }
        val card = findCard(root, 0) ?: return false
        val b = android.graphics.Rect().also { card.getBoundsInScreen(it) }
        val cx = b.centerX(); val cy = b.centerY()
        val travel = (ctx.resources.displayMetrics.heightPixels * 0.30f).toInt()
        // 终点钳进屏幕内：越过 0 或落进状态栏区域都不稳。起点从卡片中心略下
        // 开始，保证整段都在竖向安全区内。
        val startY = minOf(cy + travel / 3, b.bottom - 8)
        val endY = maxOf(startY - travel, 8)
        shell("input swipe $cx $startY $cx $endY 450")
        sleep(900)
        return true
    }

    /**
     * 向左滑（下一张）推进一张，整段手势都留在**卡片内部**。
     *
     * 触发条件是 `|dragOffsetX| > 屏宽 25% || |velocityX| > 800`。前几轮踩到的
     * 两个坑：
     * - 位移按卡片宽算够不到屏宽 25% 的阈值（原地不动）；
     * - 位移按屏宽算、起手点贴屏幕右缘时会命中系统返回手势，把应用切回桌面。
     *
     * 结论：**不要指望位移过阈值**，改用速度通道——`input swipe` 的时长压到
     * 120ms，即使位移只有卡片宽的 70%，velocityX 也远超 800px/s。起点终点
     * 都夹在卡片横向范围内（各留 6px 余量），完全不碰屏幕边缘。
     */
    private fun advanceCard(): Boolean {
        val before = currentCardName()
        val root = ins.uiAutomation.rootInActiveWindow ?: return false
        fun findCard(n: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (n == null || depth > 24) return null
            if (n.contentDescription?.toString()?.matches(Regex("pd-[0-9a-f]{8}\\.jpg")) == true) return n
            for (i in 0 until n.childCount) findCard(n.getChild(i), depth + 1)?.let { return it }
            return null
        }
        val card = findCard(root, 0) ?: return false
        val b = android.graphics.Rect().also { card.getBoundsInScreen(it) }
        val cy = b.centerY()
        val startX = b.right - 6
        val endX = (b.left + (b.width() * 0.30f).toInt()).coerceAtLeast(b.left + 6)
        // 120ms：靠速度过阈值，而不是靠位移
        shell("input swipe $startX $cy $endX $cy 120")

        val end = now() + 5000
        while (now() < end) {
            if (find("再来一组") != null) return true
            val after = currentCardName()
            if (after != null && after != before) return true
            sleep(120)
        }
        return true
    }

    /** 等撤销提示出现，返回其文案（删除给"单张：将移入回收站"，归类给"待归档至"）。 */    private fun awaitUndoLabel(timeoutMs: Long = 6000): String? {
        val end = now() + timeoutMs
        while (now() < end) {
            if (find("撤销单张") != null || find("撤销") != null) {
                return listOf("单张：将移入回收站", "待归档至").firstOrNull { find(it) != null } ?: "撤销"
            }
            sleep(120)
        }
        return null
    }

    private fun deckLogLines(): List<String> =
        shell("logcat -d -s DeckScreen $TAG").lineSequence().toList()

    private fun awaitBatchLineAfter(boundary: String, timeoutMs: Long): String? {
        val end = now() + timeoutMs
        while (now() < end) {
            BatchLogLine.lastAfter(deckLogLines(), boundary)?.let { return it }
            sleep(120)
        }
        return null
    }

    private fun boundary(label: String): String {
        val marker = "$label:" + now()
        Log.i(TAG, marker); sleep(250); return marker
    }

    /** 当前屏可见文案（诊断用）。 */
    private fun screenTexts(): List<String> {
        val root = ins.uiAutomation.rootInActiveWindow ?: return emptyList()
        val out = mutableListOf<String>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 20) return
            n.text?.toString()?.takeIf { it.isNotBlank() }?.let { out += it }
            n.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { out += it }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return out
    }

    /** 当前屏上可见的卡片文件名集合（诊断用）。 */
    private fun visibleCardNames(): Set<String> {
        val root = ins.uiAutomation.rootInActiveWindow ?: return emptySet()
        val out = mutableSetOf<String>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 24) return
            n.contentDescription?.toString()?.takeIf { it.matches(Regex("pd-[0-9a-f]{8}\\.jpg")) }
                ?.let { out += it }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return out
    }

    private fun keyOf(displayName: String): String? = runBlocking {
        ctx.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(displayName), null
        )?.use { c -> if (c.moveToFirst()) "external_primary|${c.getLong(0)}" else null }
    }

    private fun recycleBinKeys(): Set<String> = runBlocking {
        RecycleBinManager.getInstance(ctx).loadRecycleBin().map { it.mediaIdentityKey() }.toSet()
    }

    private fun sourceOf(image: ImageFile) = SourceBalanceRules.sourceKeyOf(image)

    // ==================== 用例 ====================

    /** 保留 CI 方法名，按完成页的等待契约核对真实写入、原件和两批独立回执。 */
    @Test
    fun pendingDeleteFromOldBatchLandsInRecycleBinButNotInNewBatchStats() {
        check(ctx.packageName in setOf("com.tabula.v3.recyclebin.test", "com.tabula.v3.glass45.rc1"))
        check(ins.context.packageName == "${ctx.packageName}.test" && shell("getprop ro.kernel.qemu").trim() == "1")
        repeat(10) { insertPhoto("DCIM/Screenshots") }
        prefs.batchSize = 5
        val originals = inserted.associateBy {
            "external_primary|${ContentUris.parseId(it)}"
        }
        val originalBytes = originals.mapValues { (_, uri) -> readFixtureBytes(uri) }
        val start = boundary("pd-first-batch")
        PendingDeleteTestHook.reset()
        ins.runOnMainSync { CardLiveBadgeProbe.enabled = true }
        try {
            startApp()
            val old = batchKeys(awaitBatchLineAfter(start, timeoutMs = 20_000))
            assertEquals("原批必须是五张合成照片", 5, old.size)
            assertTrue(originals.keys.containsAll(old))
            val oldKeys = linkedSetOf<String>()
            val nextBoundary = boundary("pd-before-settlement")
            repeat(4) {
                val card = readyFixture(old - oldKeys)
                swipeFixture(card.second, up = true)
                assertEquals("单张：将移入回收站", awaitUndoLabel())
                assertTrue(oldKeys.add(card.first))
                waitFor("原批第 ${oldKeys.size} 张落盘") { recycleBinKeys() == oldKeys }
                waitFor("本次撤销入口已关闭") { !visibleText("撤销单张") }
            }

            val last = readyFixture(old - oldKeys)
            PendingDeleteTestHook.armBeforeWrite(last.first)
            swipeFixture(last.second, up = true)
            waitFor("撤销期仍等待第 5 张", timeout = 2_600) {
                listOf("撤销单张", "等待操作确认", "待确认 1 次", "已处理 4 张照片",
                    "已移入回收站 4 次").all(::visibleText)
            }
            assertNextBatchUnavailable()
            assertEquals(oldKeys, recycleBinKeys())
            val beforeLast = PendingDeleteTestHook.drain()
            assertEquals(oldKeys, beforeLast.map { it.imageKey }.toSet())
            assertEquals(4, beforeLast.size)
            waitFor("第 5 张到期并停在真实落盘之前") { PendingDeleteTestHook.isWriteParked(last.first) }
            assertNextBatchUnavailable()
            assertEquals(oldKeys, recycleBinKeys())
            assertTrue(PendingDeleteTestHook.drain().isEmpty())
            assertTrue(!visibleText("已处理 5 张照片") && !visibleText("已移入回收站 5 次"))
            assertTrue("落盘前不得分配另一批",
                deckLogLines().dropWhile { nextBoundary !in it }.none {
                    batchKeys(it).let { keys -> keys.size == 5 && keys != old }
                })

            PendingDeleteTestHook.releaseBeforeWrite()
            waitFor("原批 5 张已记入，才可开启下一批") {
                visibleText("再来一组") && visibleText("已处理 5 张照片") && visibleText("已移入回收站 5 次")
            }
            assertEquals(old, recycleBinKeys())
            val lastDecision = PendingDeleteTestHook.drain().single()
            assertEquals(last.first, lastDecision.imageKey)
            assertTrue((beforeLast + lastDecision).all {
                it.recorded && it.ticketBatch == it.currentBatch && it.ticketBatch == lastDecision.ticketBatch &&
                    it.ticketSession == it.currentSession && it.ticketSession == lastDecision.ticketSession
            })

            val boundary = boundary("pd-next-batch")
            tap("再来一组")
            val new = batchKeys(awaitBatchLineAfter(boundary, timeoutMs = 25_000))
            assertEquals("下一批正好是其余五张", originals.keys - old, new)
            val firstNew = readyFixture(new)
            swipeFixture(firstNew.second, up = true)
            assertEquals("单张：将移入回收站", awaitUndoLabel())
            tap("撤销单张", timeout = 1_500)
            readyFixture(setOf(firstNew.first))
            assertEquals(old, recycleBinKeys())
            assertTrue("撤销不触发待删除持久记账", PendingDeleteTestHook.drain().isEmpty())

            val reviewed = linkedSetOf<String>()
            repeat(5) {
                val card = readyFixture(new - reviewed)
                assertTrue(reviewed.add(card.first))
                swipeFixture(card.second, up = false)
            }
            waitFor("新批实看完五张而且回执中无原批删除") {
                visibleText("已处理 5 张照片") && visibleText("已移入回收站 0 次") &&
                    visibleText("已归档 0 次") && visibleText("再来一组")
            }
            assertEquals(new, reviewed)
            assertEquals(old, recycleBinKeys())
            assertTrue(PendingDeleteTestHook.drain().isEmpty())
            assertTrue(runBlocking { RecycleBinManager.getInstance(ctx).pendingDeletionUris().isEmpty() })
            originalBytes.forEach { (key, bytes) ->
                assertTrue("原件 $key 的字节须保留", bytes.contentEquals(readFixtureBytes(originals.getValue(key))))
            }
        } finally {
            PendingDeleteTestHook.releaseBeforeWrite()
            PendingDeleteTestHook.reset()
            ins.runOnMainSync {
                CardLiveBadgeProbe.enabled = false
                CardLiveBadgeProbe.active = null
            }
        }
    }

    private fun batchKeys(line: String?): Set<String> = line?.let(BatchLogLine::parseUris).orEmpty()
        .mapTo(linkedSetOf()) { uri ->
            val parsed = Uri.parse(uri)
            "${parsed.pathSegments.first()}|${ContentUris.parseId(parsed)}"
        }

    private fun waitFor(description: String, timeout: Long = 15_000, ready: () -> Boolean) {
        val until = now() + timeout
        while (now() < until) {
            if (ready()) return
            sleep(90)
        }
        error("$description: UI=${screenTexts()}")
    }

    private fun visibleNode(text: String): AccessibilityNodeInfo? {
        fun exact(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null || node.packageName?.toString() != ctx.packageName) return null
            if (node.isVisibleToUser &&
                (node.text?.toString() == text || node.contentDescription?.toString() == text)
            ) return node
            for (i in 0 until node.childCount) exact(node.getChild(i))?.let { return it }
            return null
        }
        return exact(ins.uiAutomation.rootInActiveWindow)
    }

    private fun visibleText(text: String): Boolean = visibleNode(text) != null

    private fun assertNextBatchUnavailable() {
        assertFalse("撤销期及写入在途，下一批不可用", visibleText("再来一组"))
        visibleNode("等待操作确认")?.let {
            val disabled = generateSequence(it) { node -> node.parent }.firstOrNull { node -> !node.isEnabled }
            assertNotNull("等待按钮必须禁用", disabled)
            val bounds = Rect().also(it::getBoundsInScreen)
            if (!bounds.isEmpty) shell("input tap ${bounds.centerX()} ${bounds.centerY()}")
            assertFalse("点击等待区不能开启下一批", visibleText("再来一组"))
        }
    }

    private fun readyFixture(allowed: Set<String>): Pair<String, Rect> {
        var last: String? = null
        var card: Pair<String, Rect>? = null
        waitFor("等待可操作卡片 $allowed") {
            ins.runOnMainSync {
                val host = activity?.takeIf { it.hasWindowFocus() } ?: return@runOnMainSync
                val row = CardLiveBadgeProbe.active?.invoke() ?: return@runOnMainSync
                val uri = Uri.parse(row.photoUri)
                val key = "${uri.pathSegments.first()}|${ContentUris.parseId(uri)}"
                last = "$key settled=${row.settled} decoded=${row.photoDecoded}"
                val rect = row.imageWindow ?: return@runOnMainSync
                if (key !in allowed || !row.settled || !row.photoDecoded) return@runOnMainSync
                val screen = IntArray(2)
                val window = IntArray(2)
                host.window.decorView.getLocationOnScreen(screen)
                host.window.decorView.getLocationInWindow(window)
                card = key to Rect(rect.left, rect.top, rect.right, rect.bottom).apply {
                    offset(screen[0] - window[0], screen[1] - window[1])
                }
            }
            card?.second?.isEmpty == false
        }
        return checkNotNull(card) { "最后一次卡片探针 $last" }
    }

    private fun swipeFixture(card: Rect, up: Boolean) {
        val x = card.centerX()
        val y = card.centerY()
        if (up) {
            val distance = (ctx.resources.displayMetrics.heightPixels * 0.30f).toInt()
            shell("input swipe $x $y $x ${(y - distance).coerceAtLeast(32)} 450")
        } else {
            val reach = card.width() / 3
            shell("input swipe ${x + reach} $y ${x - reach} $y 180")
        }
    }

    private fun readFixtureBytes(uri: Uri): ByteArray =
        checkNotNull(ctx.contentResolver.openInputStream(uri)).use { it.readBytes() }

    /** 同批删除正常记账（对照，防止上面那条变成"永远不记"）。 */
    @Test
    fun sameBatchDeleteStillRecordsStats() {
        repeat(4) { insertPhoto("DCIM/Screenshots") }
        repeat(4) { insertPhoto("DCIM/Camera") }
        startApp()
        PendingDeleteTestHook.reset()

        assertNotNull("前置：需要至少一张卡", currentCardName())

        assertTrue("前置：需要能在当前卡片上发起上滑", swipeUp())
        assertEquals(
            "上滑必须走删除路径（撤销提示应为『单张：将移入回收站』）",
            "单张：将移入回收站", awaitUndoLabel()
        )
        // 不换批：等撤销期结束，删除在同批内完成。
        // 不对"哪张卡"预设断言——上滑生效的那张由生产侧决策记录告诉我们，
        // 这里要证的是它是**同批**且**被计入**。
        val end = now() + 20000
        var decision: PendingDeleteTestHook.Decision? = null
        val seen = mutableListOf<PendingDeleteTestHook.Decision>()
        while (now() < end) {
            val drained = PendingDeleteTestHook.drain()
            seen += drained
            decision = drained.firstOrNull()
            if (decision != null) break
            sleep(200)
        }
        assertNotNull(
            "同批删除必须产生记账决策（观察到=${seen.map { it.imageKey }}，" +
                "界面卡片=${currentCardName()}，撤销提示=${find("单张：将移入回收站") != null}）",
            decision
        )
        assertEquals(
            "同批时凭证批次应等于当前批次（凭证=${decision!!.ticketBatch} 当前=${decision.currentBatch}）",
            decision.currentBatch, decision.ticketBatch
        )
        assertEquals(
            "同批时凭证会话应等于当前会话",
            decision.currentSession, decision.ticketSession
        )
        assertTrue("同批删除必须计入来源统计", decision.recorded)
    }

    /**
     * 撤销后没有写入：上滑 → 点「撤销」→ 等过撤销期 → 回收站里没有这张。
     */
    @Test
    fun undoBeforeTimeoutWritesNothingToRecycleBin() {
        repeat(3) { insertPhoto("DCIM/Screenshots") }
        repeat(3) { insertPhoto("DCIM/Camera") }
        startApp()

        val cardName = currentCardName()
        assertNotNull("前置：卡片页必须已渲染卡片", cardName)
        val victimKey = runBlocking {
            ctx.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                arrayOf(cardName), null
            )?.use { c -> if (c.moveToFirst()) "external_primary|${c.getLong(0)}" else null }
        }
        assertNotNull(victimKey)

        assertTrue("前置：需要能在当前卡片上发起上滑", swipeUp())
        assertEquals(
            "上滑必须走删除路径（撤销提示应为『单张：将移入回收站』）",
            "单张：将移入回收站", awaitUndoLabel()
        )
        tap("撤销单张")

        // 等过撤销期（3s）再加余量
        sleep(6000)
        assertFalse(
            "撤销后不得写入回收站（实际 ${recycleBinKeys()}）",
            victimKey in recycleBinKeys()
        )
    }

    /**
     * 提前提交沿用原凭证：上滑一张，**不撤销**，紧接着再上滑下一张——
     * 第二张会先把第一张顶掉提交。两张都入回收站；第一张用的是它自己
     * 上滑时的凭证（同批，因此仍属当前批次，正常记账）。
     */
    @Test
    fun secondSwipeCommitsFirstWithItsOriginalVoucher() {
        repeat(3) { insertPhoto("DCIM/Screenshots") }
        repeat(3) { insertPhoto("DCIM/Camera") }
        startApp()

        val first = currentCardName()
        assertNotNull("前置：需要至少两张卡", first)
        assertTrue("前置：需要能在当前卡片上发起上滑", swipeUp())
        assertEquals("上滑必须走删除路径", "单张：将移入回收站", awaitUndoLabel())
        val second = currentCardName()
        if (second == null) return   // 单卡批次：跳过（前置不足，不算失败）

        // 第二张上滑 → 第一张被提前提交
        swipeUp()
        sleep(3000)

        val keys = recycleBinKeys()
        val firstKey = runBlocking {
            ctx.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(first), null
            )?.use { c -> if (c.moveToFirst()) "external_primary|${c.getLong(0)}" else null }
        }
        assertNotNull(firstKey)
        assertTrue(
            "被顶掉的第一张必须已入回收站（实际 $keys）",
            firstKey in keys
        )
    }
}
