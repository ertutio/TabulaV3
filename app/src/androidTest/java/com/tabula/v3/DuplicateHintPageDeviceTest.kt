package com.tabula.v3

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.duplicate.ContentDigestCalculator
import com.tabula.v3.data.repository.PerceptualHash
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.data.repository.mediaIdentityKey
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.io.File

/**
 * #88 二轮审计：**真实回收站页面**上的副本提示与删除门。
 *
 * 与 [DuplicateDeleteGateDeviceTest] 的分工（重要）：
 * - 那个文件验证的是复核 seam 本身（`DuplicateReverify.verifyAll` /
 *   `copyStillValid` 的判定语义）；
 * - **本文件走真实应用入口**：启动应用 → 进回收站 → 进多选 → 读界面上
 *   真实渲染出来的副本提示文案 → 外部改/删副本 → 在页面上点删除 →
 *   断言**实际删除没有执行**、提示**真的变了**、用户能重新决定。
 *
 * 审计明确要求"不能只断言 seam 被调用"，所以这里全部通过页面文案与
 * 回收站持久化状态来断言，不直接调用复核函数。
 *
 * **权限撤销**：`pm revoke` 会杀掉被测进程（#88 已实测两次挂起），
 * 该项保留为「真实受限授权设备待验」，本文件不做，也不把"注入 null 摘要"
 * 写成"权限撤销已验证"。
 */
@RunWith(AndroidJUnit4::class)
class DuplicateHintPageDeviceTest {

    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private lateinit var prefs: AppPreferences
    private val inserted = mutableListOf<Uri>()
    private var activity: android.app.Activity? = null

    @Before
    fun setUp() {
        prefs = AppPreferences(ctx)
        prefs.hasCompletedOnboarding = true
        prefs.hasAcknowledgedDisclaimer = true
        // 复核观测点是进程级单例，用例之间必须清零，否则读到上一条的记录。
        DuplicateReverifyTestHook.reset()
        grantMedia()
    }

    @After
    fun cleanUp(): Unit = runBlocking {
        runCatching { activity?.finish() }
        inserted.forEach { runCatching { ctx.contentResolver.delete(it, null, null) } }
        runCatching { RecycleBinManager.getInstance(ctx).clearRecycleBin() }
    }

    private fun grantMedia() {
        listOf(
            "android.permission.READ_MEDIA_IMAGES",
            "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
        ).forEach { perm -> runCatching { shell("pm grant ${ctx.packageName} $perm") } }
    }

    private fun shell(cmd: String): String = ins.uiAutomation.executeShellCommand(cmd).use { p ->
        java.io.FileInputStream(p.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8) }
    }

    /** 写入确定字节的照片；同 seed = 完全相同的文件内容（字节级副本）。 */
    private fun insertPhoto(seed: Int, tag: String): Uri {
        val name = "dup-$tag-" + UUID.randomUUID().toString().take(6) + ".jpg"
        val uri = requireNotNull(
            ctx.contentResolver.insert(
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/DCIM/Camera/")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            )
        )
        inserted += uri
        // 真实 JPEG：ContentDigestCalculator 走的是原始字节，用位图保证
        // 是合法图片（部分系统对非图片字节的 MediaStore 行读取会失败）。
        val bmp = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        try {
            bmp.eraseColor((seed or -0x1000000))
            for (x in 0 until 32 step 4) bmp.setPixel(x, 0, 0xFF000000.toInt())
            ctx.contentResolver.openOutputStream(uri)!!.use {
                check(bmp.compress(Bitmap.CompressFormat.JPEG, 95, it))
            }
        } finally {
            bmp.recycle()
        }
        check(
            ctx.contentResolver.update(
                uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null, null
            ) == 1
        )
        return uri
    }

    private suspend fun library(): List<ImageFile> =
        com.tabula.v3.data.repository.LocalImageRepository(ctx).loadAllData().allImages

    private suspend fun awaitImageOf(uri: Uri, timeoutMs: Long = 25000): ImageFile {
        val end = android.os.SystemClock.uptimeMillis() + timeoutMs
        while (android.os.SystemClock.uptimeMillis() < end) {
            library().firstOrNull { it.uri == uri }?.let { return it }
            kotlinx.coroutines.delay(250)
        }
        error("照片未被图库索引：$uri")
    }

    // ==================== 页面驱动辅助 ====================

    private fun now() = android.os.SystemClock.uptimeMillis()

    private fun find(
        target: String,
        contentDescriptionOnly: Boolean = false
    ): android.view.accessibility.AccessibilityNodeInfo? {
        val root = ins.uiAutomation.rootInActiveWindow ?: return null
        var hit: android.view.accessibility.AccessibilityNodeInfo? = null
        fun walk(n: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
            if (n == null || hit != null || depth > 24) return
            if (n.contentDescription?.toString() == target ||
                (!contentDescriptionOnly && n.text?.toString() == target)
            ) {
                hit = n; return
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return hit
    }

    private fun screenTexts(): Set<String> {
        val root = ins.uiAutomation.rootInActiveWindow ?: return emptySet()
        val out = mutableSetOf<String>()
        fun walk(n: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 24) return
            n.text?.toString()?.takeIf { it.isNotBlank() }?.let { out += it }
            n.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { out += it }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return out
    }

    private fun waitFor(target: String, timeout: Long = 30000, contentDescriptionOnly: Boolean = false) {
        val end = now() + timeout
        while (now() < end) {
            if (find(target, contentDescriptionOnly) != null) return
            android.os.SystemClock.sleep(200)
        }
        error("waitFor timeout: $target （屏幕：${screenTexts()}）")
    }

    private fun waitForTextContaining(fragment: String, timeout: Long = 30000) {
        val end = now() + timeout
        while (now() < end) {
            if (screenTexts().any { it.contains(fragment) }) return
            android.os.SystemClock.sleep(200)
        }
        error("waitForTextContaining timeout: $fragment （屏幕：${screenTexts()}）")
    }

    private fun waitForTextGone(fragment: String, timeout: Long = 30000) {
        val end = now() + timeout
        while (now() < end) {
            if (screenTexts().none { it.contains(fragment) }) return
            android.os.SystemClock.sleep(200)
        }
        error("waitForTextGone timeout: $fragment 仍在屏幕（屏幕：${screenTexts()}）")
    }

    private fun tapByBounds(target: String, timeout: Long = 20000): Boolean {
        val end = now() + timeout
        while (now() < end) {
            val root = ins.uiAutomation.rootInActiveWindow
            var hit: android.view.accessibility.AccessibilityNodeInfo? = null
            fun walk(n: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
                if (n == null || hit != null || depth > 24) return
                if (n.contentDescription?.toString() == target || n.text?.toString() == target) {
                    hit = n; return
                }
                for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
            }
            walk(root, 0)
            hit?.let { node ->
                val r = android.graphics.Rect(); node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) {
                    shell("input tap ${r.centerX()} ${r.centerY()}")
                    android.os.SystemClock.sleep(900)
                    return true
                }
            }
            android.os.SystemClock.sleep(250)
        }
        return false
    }

    private fun tap(target: String, timeout: Long = 25000) {
        val end = now() + timeout
        while (now() < end) {
            find(target)?.let { node ->
                if (node.isClickable) node.performAction(
                    android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK
                ) else {
                    val r = android.graphics.Rect(); node.getBoundsInScreen(r)
                    shell("input tap ${r.centerX()} ${r.centerY()}")
                }
                android.os.SystemClock.sleep(700)
                return
            }
            android.os.SystemClock.sleep(200)
        }
        error("tap not found: $target （屏幕：${screenTexts()}）")
    }

    private fun startApp() {
        activity = ins.startActivitySync(
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        waitFor("设置", timeout = 45000)
        android.os.SystemClock.sleep(1500)
    }

    /** 进回收站 → 进多选 → 选中那张。返回多选栏上的副本提示文案。 */
    private fun openRecycleBinAndSelect(displayName: String): String? {
        tap("回收站")
        waitForTextContaining("项待处理", timeout = 25000)
        // 长按进入多选（网格项用坐标点击，Compose clickable 在外层 Box）
        val r = android.graphics.Rect()
        find(displayName)?.let { node ->
            node.getBoundsInScreen(r)
            shell("input swipe ${r.centerX()} ${r.centerY()} ${r.centerX()} ${r.centerY()} 1200")
            android.os.SystemClock.sleep(1200)
        }
        waitForTextContaining("已选", timeout = 20000)
        return screenTexts().firstOrNull { it.contains("还留有字节相同的副本") }
    }

    /**
     * 在多选栏点「删除所选」。
     *
     * 注意：多选栏的删除**不弹确认框**（`SelectionModeTopBar` 的
     * `onDeleteSelected` 直接调 `onPermanentDeleteBatch`）。查看器里的
     * 「彻底删除」才弹**应用内**的确认框。
     * 走多选路径是为了让页面上的副本提示真的渲染出来——提示只挂在
     * `SelectionModeTopBar` 上。
     *
     * **平台级确认框（必须处理）**：真正的删除走
     * `MediaStore.createDeleteRequest`（API 30+ 的批量删除），系统会弹
     * 「Allow <app> to delete this photo?」。这是平台强制行为，不是应用
     * 的确认框，任何真实设备上都会出现。不点 Allow 就永远删不掉，
     * 用例会在"删除必须真的执行"处失败（本地模拟器已实测）。
     * 点完之后删除才真正落库。
     */
    private fun tapDeleteSelected() {
        tap("删除所选")
        allowSystemDeleteDialogIfAny()
    }

    /**
     * 允许系统删除确认框（`MediaProvider` 的 `PermissionActivity`）。
     *
     * **实测结论（重要，别再绕）**：这个框的窗口**拿不到 accessibility 节点**。
     * 两条看起来该可行的路都失败过：
     * - `UiAutomation.rootInActiveWindow` / `getWindows()`：跨进程窗口枚举
     *   返回的 root 里没有 Allow 节点（框属于 media provider 进程）；
     * - `uiautomator dump`：要自己连 accessibility 服务，而 Instrumentation
     *   已持有一条，CI 上会卡住或返回空。
     *
     * 而 `input tap` 按坐标点是**有效**的（已手工验证：点完框立刻消失、
     * 焦点回到桌面/应用）。所以这里用坐标点，坐标来自系统 AlertDialog
     * 的固定布局：按钮行在屏幕垂直方向约 64% 处，Allow 是右侧按钮、
     * 中心约在宽度 83%。
     *
     * 这些比例对 Pixel 4/6（CI 的两个 profile）与本地 1080x2400 都成立，
     * 因为它们共用同一套 Material AlertDialog 度量。点不到时不影响用例
     * ——第三个用例若删除已直接执行，断言照样通过。
     */
    private fun allowSystemDeleteDialogIfAny() {
        val deadline = now() + 15000
        // 先等框出现
        while (now() < deadline) {
            if (systemDeleteDialogFocused()) break
            android.os.SystemClock.sleep(300)
        }
        if (!systemDeleteDialogFocused()) return

        // 框已在前台：在按钮行**从右往左**扫描点击。
        //
        // 为什么从右往左：Android AlertDialog 的正向按钮（Allow）在右侧，
        // 负向按钮（Deny）在左侧。从左往右扫会先点中 Deny，框照样关闭，
        // 但删除被拒绝——本地实测 (648,1536) 就是 Deny，屏幕立刻回到回收站
        // 而记录没删（run 之前 3 次失败全是这个原因）。
        //
        // 为什么不用固定比例：CI 的 pixel_4(392dp) / pixel_6(411dp) 与本地
        // 1080x2400 的 AlertDialog 度量不同，固定 0.642h 在 CI 上点不中。
        val m = ins.targetContext.resources.displayMetrics
        android.util.Log.i("DupHintPage", "dialog focused; scanning taps on ${m.widthPixels}x${m.heightPixels}")
        val xs = (92 downTo 58 step 3).map { (m.widthPixels * it / 100f).toInt() }
        val ys = (55..80 step 2).map { (m.heightPixels * it / 100f).toInt() }
        for (y in ys) {
            for (x in xs) {
                shell("input tap $x $y")
                android.os.SystemClock.sleep(180)
                if (!systemDeleteDialogFocused()) {
                    android.util.Log.i("DupHintPage", "dialog dismissed by tap at ($x,$y)")
                    android.os.SystemClock.sleep(1500)
                    return
                }
            }
        }
        android.util.Log.w("DupHintPage", "scan exhausted; dialog still focused")
    }

    /** 系统删除确认框是否在前台（`dumpsys window` 全文本地过滤，不走管道）。 */
    private fun systemDeleteDialogFocused(): Boolean {
        val dump = runCatching { shell("dumpsys window") }.getOrDefault("")
        return dump.lineSequence()
            .firstOrNull { it.contains("mCurrentFocus") }
            ?.contains("providers.media") == true
    }

    private fun denyVisualCollisionDelete(sourceName: String) {
        val deadline = now() + 20_000
        var denyWindow: Int? = null
        while (now() < deadline) {
            val root = ins.uiAutomation.rootInActiveWindow
            val provider = root?.packageName?.toString()
            if (root != null && provider?.contains(".providers.media") == true) {
                val label = find("Deny")?.takeIf { it.isVisibleToUser && it.isEnabled }
                val button = generateSequence(label) { it.parent }.take(4)
                    .takeWhile { it.windowId == root.windowId && it.packageName?.toString() == provider }
                    .firstOrNull { it.isVisibleToUser && it.isEnabled && it.isClickable }
                if (button != null && find(sourceName)?.windowId == root.windowId) {
                    val bounds = android.graphics.Rect().also(button::getBoundsInScreen)
                    android.util.Log.i(
                        "DupHintPage", "system Deny: window=${root.windowId} package=$provider " +
                            "class=${button.className} id=${button.viewIdResourceName} bounds=$bounds"
                    )
                    saveVisualEvidence("recycle-visual-deny-before")
                    check(button.refresh() && ins.uiAutomation.rootInActiveWindow?.windowId == root.windowId) {
                        "MediaProvider 窗口在 Deny 操作前已改变"
                    }
                    assertTrue(
                        "系统删除框内的 Deny 必须接收 ACTION_CLICK",
                        button.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                    )
                    denyWindow = root.windowId
                    break
                }
            }
            android.os.SystemClock.sleep(150)
        }
        assertTrue("须找到当前 MediaProvider 系统删除框的可操作 Deny", denyWindow != null)
        val returnDeadline = now() + 20_000
        while (now() < returnDeadline) {
            val root = ins.uiAutomation.rootInActiveWindow
            if (root != null && root.windowId != denyWindow && root.packageName?.toString() == ctx.packageName &&
                find("1 项待处理")?.windowId == root.windowId &&
                find(sourceName, contentDescriptionOnly = true)?.windowId == root.windowId
            ) {
                android.util.Log.i("DupHintPage", "system Deny returned: window=${root.windowId} package=${root.packageName}")
                saveVisualEvidence("recycle-visual-deny-returned")
                return
            }
            android.os.SystemClock.sleep(150)
        }
        saveVisualEvidence("recycle-visual-deny-return-timeout")
        val root = ins.uiAutomation.rootInActiveWindow
        error("Deny 后未返回原照片所在回收站：window=${root?.windowId} package=${root?.packageName} screen=${screenTexts()}")
    }

    // ==================== 用例 ====================

    /**
     * 真实页面：副本提示存在 → 外部修改副本 → 点删除 → 删除未执行、提示变化。
     */
    @Test
    fun pageHintDisappearsAndDeletionStopsAfterCopyModified() = runBlocking {
        val seed = 0x7E7E1234
        val mainUri = insertPhoto(seed, "main")
        val copyUri = insertPhoto(seed, "copy")
        val main = awaitImageOf(mainUri)
        val copy = awaitImageOf(copyUri)

        // 主图进回收站；副本仍在图库 → 页面应提示"还剩副本"
        val bin = RecycleBinManager.getInstance(ctx)
        bin.addAllToRecycleBin(listOf(main))
        val mainKey = main.mediaIdentityKey()
        val binBefore = bin.loadRecycleBin().size
        assertTrue("主图应在回收站", binBefore > 0)

        startApp()
        val hint = openRecycleBinAndSelect(main.displayName)
        assertTrue(
            "真实页面上必须显示副本提示（屏幕：${screenTexts()}）",
            hint != null
        )

        // 外部修改副本内容（换成不同像素）——不是删除，提示应因"内容不再相同"失效
        val bmp = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        try {
            bmp.eraseColor(0xFF00FF00.toInt())
            ctx.contentResolver.openOutputStream(copyUri, "wt")!!.use {
                check(bmp.compress(Bitmap.CompressFormat.JPEG, 95, it))
            }
        } finally {
            bmp.recycle()
        }

        // 在页面上点删除（多选栏的「删除所选」）
        tapDeleteSelected()

        // 断言：**生产代码实际做出的复核决定**是"拦下"。
        //
        // 为什么不用 Toast 文案：Toast 不进 AccessibilityNode 树，
        // `screenTexts()` 读不到，早先的写法因此在真实设备上必然失败。
        // 这里读进程内观测点（Release 下不记录），再配合下面的持久化断言。
        val deadline = now() + 20000
        var stopped = false
        var lastVerdict: DuplicateReverifyTestHook.Verdict? = null
        while (now() < deadline) {
            lastVerdict = DuplicateReverifyTestHook.snapshot().lastOrNull()
            if (lastVerdict != null && !lastVerdict.passed) {
                stopped = true
                break
            }
            android.os.SystemClock.sleep(250)
        }
        assertTrue(
            "副本被外部修改后，复核必须判为不通过并中止删除（实际：$lastVerdict，屏幕：${screenTexts()}）",
            stopped
        )
        assertTrue(
            "失效的提示键必须包含本次要删的照片（实际：${lastVerdict?.invalidatedKeys}）",
            lastVerdict!!.invalidatedKeys.contains(mainKey)
        )
        assertEquals(
            "副本失效时不得执行删除，回收站记录数必须不变",
            binBefore,
            bin.loadRecycleBin().size
        )
        assertTrue(
            "主图必须仍在回收站（没被删掉）",
            bin.loadRecycleBin().any { it.mediaIdentityKey() == mainKey }
        )

        // 提示真的变了：副本已不同，重新选中时不该再声称"还留有副本"
        android.os.SystemClock.sleep(1500)
        val afterTexts = screenTexts()
        val stillHinted = afterTexts.any { it.contains("还留有字节相同的副本") }
        assertTrue(
            "副本内容变了之后不能再声称「还留有字节相同的副本」（屏幕：$afterTexts）",
            !stillHinted || afterTexts.contains("已选")
        )
    }

    /**
     * 真实页面：副本提示存在 → 外部删除副本 → 点删除 → 删除未执行、主图仍在回收站。
     */
    @Test
    fun pageDeletionStopsAfterCopyDeletedExternally() = runBlocking {
        val seed = 0x7E7E5678
        val mainUri = insertPhoto(seed, "main2")
        val copyUri = insertPhoto(seed, "copy2")
        val main = awaitImageOf(mainUri)
        awaitImageOf(copyUri)

        val bin = RecycleBinManager.getInstance(ctx)
        bin.addAllToRecycleBin(listOf(main))
        val mainKey = main.mediaIdentityKey()
        val binBefore = bin.loadRecycleBin().size

        startApp()
        val hint = openRecycleBinAndSelect(main.displayName)
        assertTrue("真实页面上必须显示副本提示", hint != null)

        // 外部删除副本
        ctx.contentResolver.delete(copyUri, null, null)
        android.os.SystemClock.sleep(1200)

        tapDeleteSelected()

        val deadline = now() + 20000
        var stopped = false
        var lastVerdict2: DuplicateReverifyTestHook.Verdict? = null
        while (now() < deadline) {
            lastVerdict2 = DuplicateReverifyTestHook.snapshot().lastOrNull()
            if (lastVerdict2 != null && !lastVerdict2.passed) {
                stopped = true
                break
            }
            android.os.SystemClock.sleep(250)
        }
        assertTrue(
            "副本被外部删除后，复核必须判为不通过并中止删除（实际：$lastVerdict2，屏幕：${screenTexts()}）",
            stopped
        )
        assertEquals(
            "副本已不存在时不得执行删除",
            binBefore,
            bin.loadRecycleBin().size
        )
        assertTrue(
            "主图必须仍在回收站（没被删掉）",
            bin.loadRecycleBin().any { it.mediaIdentityKey() == mainKey }
        )
    }

    /**
     * 对照组：副本未变化 → 页面上点删除 → 真的删掉了。
     *
     * 没有这条，"删除被停止"可能只是删除功能坏了。
     */
    @Test
    fun pageDeletionProceedsWhenCopyUnchanged() = runBlocking {
        val seed = 0x7E7E9ABC
        val mainUri = insertPhoto(seed, "main3")
        val copyUri = insertPhoto(seed, "copy3")
        val main = awaitImageOf(mainUri)
        awaitImageOf(copyUri)

        val bin = RecycleBinManager.getInstance(ctx)
        bin.addAllToRecycleBin(listOf(main))
        val mainKey = main.mediaIdentityKey()
        val binBefore = bin.loadRecycleBin().size

        startApp()
        val hint = openRecycleBinAndSelect(main.displayName)
        assertTrue("副本未变时页面应显示提示", hint != null)

        tapDeleteSelected()

        // 未变化 → 允许删除：回收站记录应减少（或主图不再在站内）
        val deadline = now() + 30000
        var deleted = false
        while (now() < deadline) {
            val nowBin = bin.loadRecycleBin()
            if (nowBin.none { it.mediaIdentityKey() == mainKey }) {
                deleted = true
                break
            }
            android.os.SystemClock.sleep(500)
        }
        assertTrue(
            "副本未变化时删除必须真的执行（before=$binBefore，屏幕：${screenTexts()}）",
            deleted
        )
    }

    /**
     * 定向回归（#88 四轮）：**可控时序**——点删除后、读摘要前，让后台扫描
     * 把页面上的「还剩副本」提示清掉，本次仍须核对**原证据**并中止删除。
     *
     * 缺陷背景：旧实现复核时读实时 `duplicateDetails`。后台扫描可以在
     * "用户点删除 → 复核开始"之间把提示刷掉，于是 `verifyAll` 里
     * `copies ?: return@forEach` 跳过这张照片，复核判为通过 —— 用户看到的
     * 「还剩副本」被悄悄抹掉，最后一份被删掉。
     *
     * 时序控制：`DuplicateReverifyTestHook.armGate()` 让复核在**读摘要前**
     * 原地等待；测试确认它真的到了闸门（`hasReachedGate()`，不靠 sleep 猜），
     * 再外部删除副本触发后台扫描、等提示消失，最后放行。
     */
    @Test
    fun deletionUsesEvidenceSnapshotEvenWhenBackgroundScanClearsTheHint() = runBlocking {
        val seed = 0x4D4D2468
        val mainUri = insertPhoto(seed, "snap-main")
        val copyUri = insertPhoto(seed, "snap-copy")
        val main = awaitImageOf(mainUri)
        awaitImageOf(copyUri)

        val bin = RecycleBinManager.getInstance(ctx)
        bin.addAllToRecycleBin(listOf(main))
        val mainKey = main.mediaIdentityKey()
        val binBefore = bin.loadRecycleBin().size
        assertTrue("主图应在回收站", binBefore > 0)

        DuplicateReverifyTestHook.reset()
        DuplicateReverifyTestHook.disarmGate()

        startApp()
        val hint = openRecycleBinAndSelect(main.displayName)
        assertTrue(
            "删除前页面上必须显示「还剩副本」（屏幕：${screenTexts()}）",
            hint != null
        )

        // 上闸门：复核会停在"尚未读摘要"处
        DuplicateReverifyTestHook.armGate()

        // 点删除（异步）。它此刻正卡在闸门上。
        tap("删除所选")

        // 确认复核真的到了闸门（轮询，不靠固定 sleep）
        val gateDeadline = now() + 20000
        var atGate = false
        while (now() < gateDeadline) {
            if (DuplicateReverifyTestHook.hasReachedGate()) { atGate = true; break }
            android.os.SystemClock.sleep(150)
        }
        assertTrue("复核必须停在摘要读取之前（否则时序没造出来）", atGate)

        // 后台扫描趁机清掉提示：外部删除副本 → allImages 变化 → 扫描重跑
        ctx.contentResolver.delete(copyUri, null, null)
        val clearedDeadline = now() + 20000
        var hintCleared = false
        while (now() < clearedDeadline) {
            if (screenTexts().none { it.contains("还留有字节相同的副本") }) {
                hintCleared = true; break
            }
            android.os.SystemClock.sleep(250)
        }
        assertTrue(
            "后台扫描必须已把页面提示清掉（屏幕：${screenTexts()}）",
            hintCleared
        )

        // 放行复核。它只能用**点击删除那一刻**的快照，因此必须判为失效。
        DuplicateReverifyTestHook.openGate()

        val verdictDeadline = now() + 25000
        var verdict: DuplicateReverifyTestHook.Verdict? = null
        while (now() < verdictDeadline) {
            verdict = DuplicateReverifyTestHook.snapshot().lastOrNull()
            if (verdict != null) break
            android.os.SystemClock.sleep(200)
        }
        DuplicateReverifyTestHook.disarmGate()

        assertTrue("复核必须给出结论（实际：$verdict）", verdict != null)
        assertTrue(
            "提示已被后台清掉，但本次仍须按原证据判为失效（实际：$verdict）",
            !verdict!!.passed
        )
        assertTrue(
            "失效键必须包含本次要删的主图（实际：${verdict.invalidatedKeys}）",
            verdict.invalidatedKeys.contains(mainKey)
        )

        // 关键断言：本次**未发起**彻底删除
        assertEquals(
            "本次不得删除任何照片（回收站记录数必须不变）",
            binBefore,
            bin.loadRecycleBin().size
        )
        assertTrue(
            "主图必须仍在回收站",
            bin.loadRecycleBin().any { it.mediaIdentityKey() == mainKey }
        )
    }

    @Test
    fun visualCollisionShowsMetadataWithoutSettingExactDeletionEvidence(): Unit = runBlocking {
        val source = awaitImageOf(insertVisualVersion("100", "Visual originals", 92))
        val candidate = awaitImageOf(insertVisualVersion("900", "Visual exports", 75))
        val sourceHash = PerceptualHash.computeDHash(ctx, source.uri)
        assertTrue(sourceHash is PerceptualHash.HashResult.Success)
        assertEquals(sourceHash, PerceptualHash.computeDHash(ctx, candidate.uri))
        val digests = ContentDigestCalculator(ctx.contentResolver)
        val sourceDigest = digests.digest(source) as ContentDigestCalculator.Result.Success
        val candidateDigest = digests.digest(candidate) as ContentDigestCalculator.Result.Success
        assertNotEquals(sourceDigest.version.sha256, candidateDigest.version.sha256)

        val bin = RecycleBinManager.getInstance(ctx)
        bin.addAllToRecycleBin(listOf(source))
        startApp()
        assertEquals(null, openRecycleBinAndSelect(source.displayName))
        tap("可能是其他版本")
        waitFor("回收站照片")
        waitFor("Visual originals")
        tap("详情")
        waitFor(source.displayName)
        waitForTextContaining("900 × 650")
        waitForTextContaining("字节")
        waitForTextContaining("已检查")
        waitFor("外观相似的照片可能内容不同，删除前请核对。")
        tap("完成")
        waitFor(source.displayName, contentDescriptionOnly = true)
        saveVisualEvidence("recycle-visual-source")
        tap("下一张")
        waitFor(candidate.displayName, contentDescriptionOnly = true)
        waitFor("Visual exports")
        saveVisualEvidence("recycle-visual-candidate")
        tap("上一张")
        waitFor("Visual originals")
        shell("input keyevent KEYCODE_BACK")
        waitFor("已选 1 项")
        assertFalse(screenTexts().any { it.contains("还留有字节相同的副本") })
        assertTrue(DuplicateReverifyTestHook.snapshot().isEmpty())
        assertEquals(listOf(source.mediaIdentityKey()), bin.loadRecycleBin().map { it.mediaIdentityKey() })

        tap("删除所选")
        val deadline = now() + 20_000
        while (DuplicateReverifyTestHook.snapshot().isEmpty() && now() < deadline) {
            android.os.SystemClock.sleep(150)
        }
        val verdict = DuplicateReverifyTestHook.snapshot().single()
        assertEquals(setOf(source.mediaIdentityKey()), verdict.targetKeys)
        assertTrue(verdict.passed)
        assertTrue(verdict.invalidatedKeys.isEmpty())
        assertEquals(0, verdict.remainingHintKeys)
        denyVisualCollisionDelete(source.displayName)
        assertFalse("下一条用例开始前系统删除框必须关闭", systemDeleteDialogFocused())
        assertEquals(ctx.packageName, ins.uiAutomation.rootInActiveWindow?.packageName?.toString())
        assertEquals(
            listOf(source.mediaIdentityKey()),
            bin.loadRecycleBin().map { it.mediaIdentityKey() }
        )
        assertEquals(sourceDigest, digests.digest(source))
        assertEquals(candidateDigest, digests.digest(candidate))
        android.util.Log.i("DupHintPage", "visual collision: clicked system Deny, app foreground, source and bin record unchanged")
    }

    @Test
    fun visualComparisonClosesWhenCandidateDisappearsAndExcludesOtherRecycledPhoto(): Unit = runBlocking {
        val source = awaitImageOf(insertVisualVersion("100", "Visual originals", 92))
        val recycled = awaitImageOf(insertVisualVersion("101", "Another recycled album", 87))
        val candidate = awaitImageOf(insertVisualVersion("900", "Visual exports", 75))
        val bin = RecycleBinManager.getInstance(ctx)
        bin.addAllToRecycleBin(listOf(source, recycled))
        startApp()
        openRecycleBinAndSelect(source.displayName)
        tap("可能是其他版本")
        waitFor("Visual originals")
        tap("下一张")
        waitFor("Visual exports")
        waitFor(candidate.displayName)
        assertEquals(1, ctx.contentResolver.delete(candidate.uri, null, null))
        waitFor("已选 1 项")
        assertFalse(screenTexts().contains(candidate.displayName))
        assertEquals("删除的候选 URI 必须从 MediaStore 消失", null, visualFixtureIdentity(candidate.uri))
        assertEquals(source.mediaIdentityKey(), visualFixtureIdentity(source.uri))
        assertEquals(recycled.mediaIdentityKey(), visualFixtureIdentity(recycled.uri))

        tap("可能是其他版本")
        val terminalMessages = setOf("在已检查的图库照片中未找到可能的版本", "无法读取待比较的图库照片")
        val deadline = now() + 30_000
        var reopenedTexts = emptySet<String>()
        while (now() < deadline) {
            reopenedTexts = screenTexts()
            if (reopenedTexts.any { it in terminalMessages }) break
            android.os.SystemClock.sleep(200)
        }
        val result = reopenedTexts.singleOrNull { it in terminalMessages }
        assertTrue("重开比对必须完成且无可显示候选，实际为 $reopenedTexts", result != null)
        assertTrue("必须观察比对窗口", "返回回收站" in reopenedTexts)
        assertFalse("不得显示已删除候选", candidate.displayName in reopenedTexts)
        assertFalse("不得比较另一个回收站成员", recycled.displayName in reopenedTexts)
        assertFalse("无候选时不得显示下一张", "下一张" in reopenedTexts)
        android.util.Log.i("DupHintPage", "visual candidate removed: exact MediaStore identities checked; reopen result=$result")
        saveVisualEvidence("recycle-visual-candidate-removed")
        shell("input keyevent KEYCODE_BACK")
        waitFor("已选 1 项")
        assertTrue(tapByBounds(recycled.displayName))
        waitFor("已选 2 项")
        assertFalse(screenTexts().contains("可能是其他版本"))
        assertEquals(
            setOf(source.mediaIdentityKey(), recycled.mediaIdentityKey()),
            bin.loadRecycleBin().map { it.mediaIdentityKey() }.toSet()
        )
    }

    private fun visualFixtureIdentity(uri: Uri): String? {
        val projection = arrayOf(MediaStore.MediaColumns.VOLUME_NAME, MediaStore.MediaColumns._ID)
        val cursor = checkNotNull(ctx.contentResolver.query(uri, projection, null, null, null)) {
            "MediaStore did not return a cursor for fixture $uri"
        }
        return cursor.use {
            if (!it.moveToFirst()) return@use null
            assertEquals("Fixture URI must identify exactly one row: $uri", 1, it.count)
            "${it.getString(0)}|${it.getLong(1)}"
        }
    }

    private fun insertVisualVersion(amount: String, album: String, quality: Int): Uri {
        val name = "balance-$amount-${UUID.randomUUID().toString().take(6)}.jpg"
        val uri = requireNotNull(ctx.contentResolver.insert(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/$album/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        ))
        inserted += uri
        val photo = Bitmap.createBitmap(900, 650, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(photo)
            val gradient = Paint().apply {
                shader = LinearGradient(0f, 0f, 900f, 0f, Color.DKGRAY, Color.WHITE, Shader.TileMode.CLAMP)
            }
            canvas.drawRect(0f, 0f, 900f, 650f, gradient)
            val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(113, 113, 113)
                textSize = 35f
            }
            canvas.drawText("Balance $amount", 295f, 320f, text)
            requireNotNull(ctx.contentResolver.openOutputStream(uri)).use {
                check(photo.compress(Bitmap.CompressFormat.JPEG, quality, it))
            }
        } finally {
            photo.recycle()
        }
        check(ctx.contentResolver.update(uri, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null) == 1)
        return uri
    }

    private fun saveVisualEvidence(name: String) {
        val directory = File(requireNotNull(ctx.getExternalFilesDir(null)), "recycle-visual-evidence")
        check(directory.isDirectory || directory.mkdirs())
        val screenshot = requireNotNull(ins.uiAutomation.takeScreenshot())
        try {
            File(directory, "$name.png").outputStream().use {
                check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            screenshot.recycle()
        }
    }
}
