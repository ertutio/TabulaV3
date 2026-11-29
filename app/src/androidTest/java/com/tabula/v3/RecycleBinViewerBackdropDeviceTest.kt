package com.tabula.v3

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.data.repository.mediaIdentityKey
import com.tabula.v3.ui.components.liquidglass.BackdropFallbackReason
import com.tabula.v3.ui.components.liquidglass.LIQUID_GLASS_BACKDROP_MIN_SDK
import com.tabula.v3.ui.components.liquidglass.ViewerBackdropSync
import com.tabula.v3.ui.components.liquidglass.shouldAttachPhotoBackdrop
import com.tabula.v3.ui.components.liquidglass.shouldLoadBackdropPhoto
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream

/**
 * 真实回收站全屏查看器：背景采样在**翻页 / 放大 / 拖动**时是否同步或回退。
 *
 * ## 为什么必须有这个测试
 *
 * 采样层是**另一份**静止的 `ContentScale.Fit` Bitmap，而查看器的照片经
 * `HorizontalPager` 平移、`graphicsLayer{scale/translation}` 缩放拖动。
 * 两者只在"没翻页、没放大、没拖动"时才是同一幅画面。此前只有 JVM 层的
 * `ViewerBackdropSync` 单测，**没有任何测试操作过真实查看器**。
 *
 * ## 生产门控（这决定了本测试在每个 API 上验什么）
 *
 * `MainActivity` 里是 `liquidGlassEnabled = liquidGlassLabEnabled && SDK_INT >= 35`。
 * 也就是说：
 *
 * - **API 35+**：真实生产入口会启用液态玻璃 → 本测试验证完整六步
 *   （静止采样 / 翻页回退 / 翻页后恢复 / 放大回退 / 拖动回退 / 复原后恢复）；
 * - **API 33–34**：真实生产入口**按设计不启用**液态玻璃 → 本测试验证
 *   **符合门控的回退**（`reason=DISABLED`，按钮走普通路径、不发起采样加载）。
 *   底层采样能力由组件级/预览测试覆盖，**不在这里冒充"真实入口采样通过"**。
 *
 * 因此测试不会在 API 33 上假装验证了采样——那需要在预览页把门控强行打开，
 * 而那不是生产入口。
 *
 * ## 采样方案怎么读出来
 *
 * 顶栏的 `ViewerBackdropAuditLine` 输出的 `AUDIT ...` 行，**由驱动 UI 分支的
 * 同一个 decision 生成**（`path=glass|fallback` 直接标明走了哪条路）。测试读
 * 无障碍树里的这一行——读的是生产渲染决策，不是测试另算一遍。
 *
 * ## 夹具为什么是 4 张（不是 3 张）
 *
 * 早先版本造 3 张照片并**全部**移入回收站，于是普通图库为空。空图库时
 * `DeckScreen` 进 `EmptyState`，而 `EmptyState` 里没有 TopBar——「回收站」
 * 入口根本不存在，`waitFor("回收站")` 必然超时。run 45421997727 的
 * `timed out waiting for 回收站` 就是这个原因。
 *
 * 注意：**空图库保留顶部栏是 #84 的功能修复（`166d236`），不属于 #92**。
 * #92 这里只做两件事：夹具留一张照片在图库（让入口存在）、并把第 4 张也
 * 纳入清理。空图库入口的回归由 #84 的组合分支验证。
 */
@RunWith(AndroidJUnit4::class)
class RecycleBinViewerBackdropDeviceTest {

    private val ins get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = ins.targetContext
    private val ui get() = PartialSelectionUi

    /** 回收站 UI 的项计数锚（RecycleBinTopBar）。 */
    private val BIN_COUNT_ANCHOR = "项待处理"

    /** 查看器页码锚（FullScreenViewer 顶栏中央）。 */
    private val PAGE_ANCHOR = Regex("^\\d+ / \\d+$")

    /** 审计行前缀。 */
    private val AUDIT_PREFIX = "AUDIT "

    private val seeded = mutableListOf<String>()
    private var originalLiquidGlassLabEnabled: Boolean? = null
    private var activity: Activity? = null

    /** 生产门控是否会在本机启用液态玻璃（与 MainActivity 同一判据）。 */
    private fun productionGlassEnabled(): Boolean =
        android.os.Build.VERSION.SDK_INT >= 35

    @Before
    fun requireSyntheticMediaPermission() {
        check(InstrumentationRegistry.getArguments().getString("allowSyntheticMediaProbe") == "true")

        // 硬件门槛：默认仍只允许模拟器（本类会往真实相册写合成样图）。
        //
        // 真机验证需要显式再给一个开关 `allowRealDevice=true`：
        // 只放宽硬件检查，**不动** allowSyntheticMediaProbe 这道闸——两个都要给，
        // 避免任何一次真机跑是"顺手"发生的。
        //
        // 夹具安全性已逐条核对：只创建 4 张 fullrec-* 样图到
        // Pictures/FullRecoveryFixtures/，只把这 4 张加进回收站，@After 只按
        // seeded 前缀删除，全程不做全库扫描/归档/批量删除。
        val isEmulator = android.os.Build.HARDWARE in setOf("ranchu", "goldfish")
        val realDeviceAllowed =
            InstrumentationRegistry.getArguments().getString("allowRealDevice") == "true"
        check(isEmulator || realDeviceAllowed) {
            "真机运行需显式 -e allowRealDevice true（HARDWARE=${android.os.Build.HARDWARE}）"
        }

        // 权限用 UiAutomation 的**专用 API** 授予，不走 `pm grant` 子进程：
        //
        // `shellScript()` 会触发 `getUiAutomation()`，而 run 2026-11-25 12:49
        // （API 37 真机）证明"第一次获取"正是出问题的那一步
        // （`already registered!` → `finish()` 里 `disconnect() while connecting`）。
        // AOSP 的 `UiAutomation.warnIfBetterCommand()` 也明确建议用
        // `grantRuntimePermission()` 而不是 `pm grant`。
        //
        // 这样 `@Before` 不再用 shell 子进程做权限，把"首次 UiAutomation 获取"
        // 从权限授予里剥离；获取本身仍会发生在这一行，但走的是专用 API，
        // 且失败会以 `SecurityException` 明确报出，不会被子进程读取掩盖。
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            ui.uiAutomation().grantRuntimePermission(
                ctx.packageName,
                Manifest.permission.READ_MEDIA_IMAGES
            )
        }

        AppPreferences(ctx).apply {
            hasCompletedOnboarding = true
            hasAcknowledgedDisclaimer = true
        }
    }

    @After
    fun cleanup() {
        activity?.let { app ->
            ins.runOnMainSync { app.finish() }
            ins.waitForIdleSync()
        }
        kotlinx.coroutines.runBlocking {
            runCatching {
                val manager = RecycleBinManager.getInstance(ctx)
                val rows = manager.loadRecycleBin().filter { row ->
                    seeded.any { row.displayName.startsWith(it) }
                }
                if (rows.isNotEmpty()) {
                    manager.removeAllFromRecycleBin(rows, permanentlyRemoved = true)
                }
            }
            runCatching {
                seeded.forEach { prefix ->
                    ctx.contentResolver.delete(
                        android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
                        arrayOf("$prefix%")
                    )
                }
            }
            Unit
        }
        originalLiquidGlassLabEnabled?.let { enabled ->
            AppPreferences(ctx).liquidGlassLabEnabled = enabled
        }
    }

    @Test
    fun viewerBackdropFallsBackWhileScrollingZoomingAndPanning() {
        kotlinx.coroutines.runBlocking {
            if (android.os.Build.VERSION.SDK_INT < LIQUID_GLASS_BACKDROP_MIN_SDK) {
                Log.i(TAG, "skip: API ${android.os.Build.VERSION.SDK_INT} < $LIQUID_GLASS_BACKDROP_MIN_SDK")
                return@runBlocking
            }

            // ===== 夹具：4 张，3 张进回收站、1 张留在图库 =====
            //
            // 留一张在图库是**必需**的：全空图库时 DeckScreen 进 EmptyState，
            // 那里没有 TopBar，「回收站」入口不存在（run 45421997727 的超时）。
            // 空图库入口本身由 #84 修（166d236），不在本 PR 范围。
            val allNames = (1..4).map { index ->
                val uri = FullRecoveryStateContract.seedPhoto(ctx, index)
                val name = requireNotNull(
                    ctx.contentResolver.query(
                        uri,
                        arrayOf(android.provider.MediaStore.MediaColumns.DISPLAY_NAME),
                        null, null, null
                    )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                )
                seeded += name
                writeTexturedPhoto(uri, index)
                name
            }
            // 第 4 张留在图库（不加入回收站）
            val binNames = allNames.take(3)

            val rows = LocalImageRepository(ctx).loadAllData().allImages
                .filter { row -> binNames.any { row.displayName == it } }
            assertEquals("前置：3 张夹具照片都要能被图库读到", 3, rows.size)
            val manager = RecycleBinManager.getInstance(ctx)
            manager.addAllToRecycleBin(rows)
            // The viewer starts in the recycle grid's newest-first order.
            val pages = manager.loadRecycleBin().sortedByDescending { it.deletedAt }
            val persisted = pages.map { it.mediaIdentityKey() }.toSet()
            assertTrue("Recycle bin must contain all fixture photos", rows.all { it.mediaIdentityKey() in persisted })

            // ===== 实验室开关：必须在**首次启动之前**设好 =====
            //
            // `MainActivity` 在 `setContent` 里读一次这个偏好，之后不重读。
            // 所以只有两个时机可选：
            //   a) 启动前写入 → Activity 首次创建就带着正确的门控 ✅
            //   b) 启动后再改 → 必须让 Activity 重建，而重建手段都有问题：
            //      · `am force-stop` 会杀掉跑 instrumentation 的进程
            //        （run 45460100076 `shortMsg=Process crashed.`）；
            //      · HOME + `am start` 走 onNewIntent，不重建
            //        （run 45464442907：Activity 停在 STOPPED 再不回来）；
            //      · `--activity-clear-task` 会把测试正在交互的那个 Activity
            //        收掉（run 45472515059：`MonitoringInstr: Finishing activity`
            //        之后一路 STOPPED → 被杀）。
            //
            // 各版本都开启偏好，以验证低版本回退由系统版本门槛触发。
            val preferences = AppPreferences(ctx)
            originalLiquidGlassLabEnabled = preferences.liquidGlassLabEnabled
            preferences.liquidGlassLabEnabled = true
            assertTrue("启动前必须读到开启的液态玻璃偏好", AppPreferences(ctx).liquidGlassLabEnabled)

            // 走真实入口：图库 → 回收站 → 点开照片 → 全屏查看器
            activity = ins.startActivitySync(
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            ui.waitFor("设置", timeoutMs = 45000)
            openRecycleBin()
            openFirstPhoto()

            if (!productionGlassEnabled()) {
                // ===== API 33–34：验证**符合生产门控的回退** =====
                //
                // 即使偏好已开启，旧版 Android 的顶栏仍应走普通按钮路径。
                // 这里**不**验证底层采样能力——那需要绕过生产门控，属于预览/组件测试。
                val fallback = awaitAudit { it["sampled"] == "false" }
                assertNotNull(
                    "API ${android.os.Build.VERSION.SDK_INT}：生产门控关闭时必须回退" +
                        "（实际：${latestAuditText()}）",
                    fallback
                )
                assertEquals(
                    "回退原因必须是 DISABLED（生产门控未开启），不是别的分支",
                    BackdropFallbackReason.DISABLED.name,
                    fallback!!["reason"]
                )
                assertEquals(
                    "按钮必须走回退路径（path=fallback）",
                    "fallback",
                    fallback["path"]
                )
                Log.i(TAG, "API ${android.os.Build.VERSION.SDK_INT}: 按生产门控回退，已验证")
                return@runBlocking
            }

            // ===== API 35+：真实生产入口启用液态玻璃，验证完整六步 =====
            //
            // 门控在**首次启动前**已经设好（见上面的夹具段），Activity 首次创建
            // 就带着正确的值，因此这里不需要重启任何东西。
            assertTrue(
                "前置：API 35+ 且开关打开时生产入口必须加载采样照片",
                shouldLoadBackdropPhoto(liquidGlassEnabled = true, sdkInt = android.os.Build.VERSION.SDK_INT)
            )

            // ----- 1. 静止（翻页完成）：必须采样 -----
            val initialPage = currentPageNumber()
            captureReadyEvidence("initial", initialPage, pages, binNames)

            // ----- 2. 翻页中：必须回退，且页码真的变了 -----
            val pageBefore = currentPageNumber()
            val scrolling = swipeAndReadMidScroll()
            assertNotNull("翻页中必须回退（实际：${latestAuditText()}）", scrolling)
            assertEquals(
                "翻页中的回退原因必须是 VIEWER_SCROLLING",
                BackdropFallbackReason.VIEWER_SCROLLING.name,
                scrolling!!["reason"]
            )
            assertEquals("翻页中不能继续采样", "false", scrolling["sampled"])
            assertEquals("翻页中按钮必须走回退路径", "fallback", scrolling["path"])

            // 页码真的变了：证明这次滑动确实翻了页，而不是"原地震动"就通过
            val pageAfter = awaitPageNumberChange(pageBefore, timeoutMs = 8000)
            assertNotEquals(
                "翻页必须真的改变页码（滑动前后都是 $pageBefore，说明没翻过去）",
                pageBefore,
                pageAfter
            )

            // ----- 3. 翻页完成后：必须恢复采样 -----
            captureReadyEvidence("after-swipe", pageAfter, pages, binNames)

            // ----- 4. 放大后：必须回退 -----
            doubleTapCenter()
            val zoomed = awaitAudit { audit ->
                audit["sampled"] == "false" &&
                    audit["reason"] == BackdropFallbackReason.VIEWER_TRANSFORMED.name
            }
            assertNotNull(
                "放大后必须回退为 VIEWER_TRANSFORMED（实际：${latestAuditText()}）",
                zoomed
            )
            assertEquals("放大后按钮必须走回退路径", "fallback", zoomed!!["path"])
            val zoomedScale = zoomed["scale"]?.toFloatOrNull() ?: 1f
            assertTrue(
                "放大态必须真的放大（scale=$zoomedScale，应 >1.05）",
                zoomedScale > 1.05f
            )

            // ----- 5. 拖动后：必须回退，且平移量真的非零 -----
            //
            // 只断言 "sampled=false" 是不够的：如果一直停在放大态，
            // 那条断言即使拖动没生效也会通过。必须证明 pan 真的变了。
            val panBefore = zoomed["pan"]
            val panBeforeValue = parsePan(panBefore)
            assertNotNull("放大状态必须报告有效平移坐标", panBeforeValue)
            dragOnce()
            val panned = awaitAudit { audit ->
                audit["sampled"] == "false" &&
                    audit["reason"] == BackdropFallbackReason.VIEWER_TRANSFORMED.name &&
                    audit["page"] == pageAfter.toString() &&
                    parsePan(audit["pan"])?.let { it != panBeforeValue } == true
            }
            assertNotNull(
                "拖动后必须产生非零位移且保持回退（pan 前=$panBefore 后=${latestAuditText()}）",
                panned
            )
            assertNotEquals(
                "拖动必须真的改变平移量（前后都是 $panBefore，说明拖动没生效）",
                panBefore,
                panned!!["pan"]
            )

            // ----- 6. 复原原比例后：必须恢复采样 -----
            doubleTapCenter()
            captureReadyEvidence("restored", pageAfter, pages, binNames)
        }
    }

    /** Rewrite only the uniquely named fixture just created by seedPhoto. */
    private fun writeTexturedPhoto(uri: android.net.Uri, index: Int) {
        val bitmap = Bitmap.createBitmap(600, 1200, Bitmap.Config.ARGB_8888)
        try {
            val canvas = android.graphics.Canvas(bitmap)
            val paint = android.graphics.Paint()
            canvas.drawColor(android.graphics.Color.rgb(35 * index, 45, 150 - 20 * index))
            for (stripe in 0 until 12) {
                paint.color = if ((stripe + index) % 2 == 0) android.graphics.Color.WHITE else android.graphics.Color.BLACK
                val x = stripe * 50f
                canvas.drawRect(x, 0f, x + 25f + index * 4f, 400f, paint)
            }
            paint.color = android.graphics.Color.rgb(240, 55 * index, 35)
            canvas.drawCircle(75f + index * 100f, 200f, 60f, paint)
            requireNotNull(ctx.contentResolver.openOutputStream(uri, "wt")).use {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    /** Wait for the page, the sampled photo, and the visible viewer photo to agree. */
    private fun captureReadyEvidence(
        stage: String,
        expectedPage: Int,
        pages: List<ImageFile>,
        binNames: List<String>
    ) {
        val fixture = pages.getOrNull(expectedPage - 1)?.takeIf { it.displayName in binNames }
        val expectedPageText = "$expectedPage / ${pages.size}"
        val expectedIdentity = fixture?.mediaIdentityKey()
        val viewport = requireNotNull(activity).windowManager.currentWindowMetrics.bounds
        val deadline = SystemClock.uptimeMillis() + 8000
        var observedPage: String? = null
        var observedAudit: String? = null
        var observedPhotos = emptySet<String>()

        while (fixture != null && SystemClock.uptimeMillis() < deadline) {
            val root = ins.uiAutomation.rootInActiveWindow
            observedPage = findTextIn(root, PAGE_ANCHOR)?.text?.toString()
            observedAudit = latestAuditText(root)
            val sampled = observedAudit?.let(::parseAudit)
            observedPhotos = mutableSetOf<String>().apply { collectCenteredPhotos(root, viewport, this) }
            if (observedPage == expectedPageText &&
                sampled != null && samplingReady(sampled) &&
                sampled["page"] == expectedPage.toString() &&
                sampled["photo"] == expectedIdentity &&
                observedPhotos == setOf(fixture.displayName)
            ) {
                saveReadyScreenshot(stage, fixture.displayName, requireNotNull(observedAudit))
                return
            }
            SystemClock.sleep(80)
        }

        val details = "Refusing screenshot: $stage viewer fixture identity not confirmed" +
            " (expected page=$expectedPageText photo=$expectedIdentity name=${fixture?.displayName};" +
            " observed page=$observedPage centered photos=$observedPhotos; raw audit=$observedAudit)"
        Log.e(TAG, details)
        saveEvidence("$stage-identity", includeScreenshot = false)
        error(details)
    }

    private fun collectCenteredPhotos(
        node: AccessibilityNodeInfo?,
        viewport: Rect,
        out: MutableSet<String>
    ) {
        if (node == null) return
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        // The viewer image fills its page. Ignore smaller grid cells behind the viewer.
        if (node.isVisibleToUser && bounds.contains(viewport.centerX(), viewport.centerY()) &&
            bounds.width() > viewport.width() / 2 && bounds.height() > viewport.height() / 2
        ) {
            node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { out += it }
        }
        for (i in 0 until node.childCount) collectCenteredPhotos(node.getChild(i), viewport, out)
    }

    private fun saveReadyScreenshot(stage: String, visibleName: String, audit: String) {
        Log.i(TAG, "$stage visible=$visibleName $audit")
        val dir = File(requireNotNull(ctx.getExternalFilesDir(null)), "liquid-glass-ready")
        check(dir.isDirectory || dir.mkdirs())
        val auditFile = dir.resolve("audit.txt")
        if (stage == "initial") auditFile.writeText("")
        auditFile.appendText("$stage visible=$visibleName $audit\n")
        val bitmap = requireNotNull(ins.uiAutomation.takeScreenshot())
        try {
            dir.resolve("$stage.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
        Log.i(TAG, "$stage screenshot=${dir.resolve("$stage.png")}")
    }

    // ==================== 真实 UI 驱动 ====================

    private fun openRecycleBin() {
        var entry: AccessibilityNodeInfo? = null
        ui.await("enabled Deck recycle-bin control", {
            val label = ui.find(ins.uiAutomation.rootInActiveWindow, "回收站")
            entry = generateSequence(label) { it.parent }
                .firstOrNull { it.isClickable }?.takeIf { it.isEnabled && it.isVisibleToUser }
            entry != null
        }, timeoutMs = 45_000)
        ui.clickNode(requireNotNull(entry), "deck recycle bin")
        try {
            ui.waitFor(BIN_COUNT_ANCHOR, timeoutMs = 15_000)
        } catch (failure: IllegalStateException) {
            saveEvidence("recycle-bin-entry")
            throw failure
        }
    }

    private fun openFirstPhoto() {
        val node = ui.waitFor(seeded.first(), timeoutMs = 30000)
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        check(!bounds.isEmpty) { "照片格 bounds 为空" }
        ui.shell("input tap ${bounds.centerX()} ${bounds.centerY()}")
        awaitText(PAGE_ANCHOR, timeoutMs = 20000)
    }

    /** 当前页码（`3 / 5` 里的 3）；读不到返回 -1。 */
    private fun currentPageNumber(): Int {
        val node = findText(PAGE_ANCHOR) ?: return -1
        return node.text?.toString()?.substringBefore(' ')?.toIntOrNull() ?: -1
    }

    /** 等页码离开 [from]；超时返回当前页码（调用方据此断言"没变"）。 */
    private fun awaitPageNumberChange(from: Int, timeoutMs: Long): Int {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val now = currentPageNumber()
            if (now > 0 && now != from) return now
            SystemClock.sleep(100)
        }
        return currentPageNumber()
    }

    /**
     * 滑动一次并在**滑动进行中**读审计行。
     *
     * `input swipe` 是同步阻塞的：命令返回时手势已结束、pager 已开始吸附，
     * 所以不能"滑完再读"。这里把 swipe 放到后台线程，主线程在滑动期间轮询
     * 审计行，抓到 `sampled=false` 就立刻返回。
     */
    private fun swipeAndReadMidScroll(): Map<String, String>? {
        val viewport = requireNotNull(activity).windowManager.currentWindowMetrics.bounds
        val pageCount = findText(PAGE_ANCHOR)?.text?.toString()?.substringAfterLast(' ')?.toIntOrNull()
            ?: error("Page count missing before swipe")
        val left = viewport.left + viewport.width() / 6
        val right = viewport.right - viewport.width() / 6
        val y = viewport.centerY()
        val (start, end) = if (currentPageNumber() < pageCount) right to left else left to right
        val swiper = Thread {
            ui.shell("input swipe $start $y $end $y 420")
        }
        swiper.start()
        val deadline = SystemClock.uptimeMillis() + 4000
        var hit: Map<String, String>? = null
        while (SystemClock.uptimeMillis() < deadline) {
            val audit = readAudit()
            if (audit != null &&
                audit["sampled"] == "false" &&
                audit["reason"] == BackdropFallbackReason.VIEWER_SCROLLING.name
            ) {
                hit = audit
                break
            }
            SystemClock.sleep(30)
        }
        swiper.join(5000)
        SystemClock.sleep(1200)
        return hit
    }

    /** 双击画面中心 → 放大（生产 `doubleTapScale`）。 */
    private fun doubleTapCenter() {
        val (x, y) = screenCenter()
        repeat(2) {
            val downTime = SystemClock.uptimeMillis()
            val down = android.view.MotionEvent.obtain(downTime, downTime, android.view.MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat(), 0)
            val up = android.view.MotionEvent.obtain(downTime, downTime + 30, android.view.MotionEvent.ACTION_UP, x.toFloat(), y.toFloat(), 0)
            try {
                check(ins.uiAutomation.injectInputEvent(down, true))
                SystemClock.sleep(30)
                check(ins.uiAutomation.injectInputEvent(up, true))
            } finally {
                down.recycle()
                up.recycle()
            }
            SystemClock.sleep(80)
        }
        SystemClock.sleep(600)
    }

    /** 放大态下拖一次（单指拖动，生产 `detectDragGestures` 承接）。 */
    private fun dragOnce() {
        val (x, y) = screenCenter()
        ui.shell("input swipe $x $y ${x - 160} ${y - 120} 260")
        SystemClock.sleep(400)
    }

    private fun screenCenter(): Pair<Int, Int> {
        val viewport = requireNotNull(activity).windowManager.currentWindowMetrics.bounds
        return viewport.centerX() to viewport.centerY()
    }

    // ==================== 审计行读取 ====================

    private fun latestAuditText(
        root: AccessibilityNodeInfo? = ins.uiAutomation.rootInActiveWindow
    ): String? {
        val node = auditNodes(root).firstOrNull() ?: return null
        val raw = node.text?.toString()?.takeIf { it.startsWith(AUDIT_PREFIX) }
            ?: node.contentDescription?.toString()?.takeIf { it.startsWith(AUDIT_PREFIX) }
            ?: return null
        return raw.substringAfter(AUDIT_PREFIX)
    }

    private fun auditNodes(root: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        collectAudit(root, out)
        return out
    }

    private fun collectAudit(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        if (node == null) return
        val text = node.text?.toString()
        val desc = node.contentDescription?.toString()
        if ((text != null && text.startsWith(AUDIT_PREFIX)) ||
            (desc != null && desc.startsWith(AUDIT_PREFIX))
        ) {
            out += node
        }
        for (i in 0 until node.childCount) collectAudit(node.getChild(i), out)
    }

    /**
     * `AUDIT sampled=.. reason=.. path=.. glass=.. pan=(x,y) ..` → map。
     *
     * `pan=(12.5,-3.0)` 这类带括号/逗号的值会按 `=` 切开后原样保留，
     * 因此可以直接做"前后不相等"的比较。
     */
    private fun readAudit(): Map<String, String>? = latestAuditText()?.let(::parseAudit)

    private fun parseAudit(line: String): Map<String, String>? {
        val parsed = mutableMapOf<String, String>()
        line.split(" ").forEach { token ->
            val index = token.indexOf('=')
            if (index > 0) {
                parsed[token.substring(0, index)] = token.substring(index + 1)
            }
        }
        return parsed.takeIf { it.containsKey("sampled") }
    }

    private fun parsePan(value: String?): Pair<Float, Float>? {
        if (value == null || !value.startsWith('(') || !value.endsWith(')')) return null
        val parts = value.substring(1, value.length - 1).split(',')
        if (parts.size != 2) return null
        val x = parts[0].toFloatOrNull() ?: return null
        val y = parts[1].toFloatOrNull() ?: return null
        return if (x.isFinite() && y.isFinite()) x to y else null
    }

    private fun samplingReady(audit: Map<String, String>): Boolean {
        fun positiveSize(key: String): Boolean {
            val parts = audit[key]?.split('x') ?: return false
            return parts.size == 2 && parts.all { (it.toIntOrNull() ?: 0) > 0 }
        }
        return audit["sampled"] == "true" && audit["ready"] == "true" && audit["path"] == "glass" &&
            audit["reason"] == "NONE" && audit["plan"] == "SAMPLED" &&
            audit["planreason"] == "NONE" && positiveSize("glass") &&
            positiveSize("layer") && positiveSize("bitmap") && audit["effect"] == "Ok" &&
            audit["drawplan"] == "true" &&
            (audit["buttondraw"]?.toIntOrNull() ?: 0) > 0 &&
            audit["drawrev"] == audit["rev"] && audit["rev"]?.toIntOrNull() != null
    }

    private fun awaitAudit(
        timeoutMs: Long = 8000,
        predicate: (Map<String, String>) -> Boolean
    ): Map<String, String>? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val audit = readAudit()
            if (audit != null && predicate(audit)) return audit
            SystemClock.sleep(80)
        }
        return null
    }

    private fun awaitText(pattern: Regex, timeoutMs: Long): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            findText(pattern)?.let { return it }
            SystemClock.sleep(100)
        }
        saveEvidence("viewer-missing")
        error("等待超时：$pattern")
    }

    private fun findText(pattern: Regex): AccessibilityNodeInfo? =
        findTextIn(ins.uiAutomation.rootInActiveWindow, pattern)

    private fun findTextIn(node: AccessibilityNodeInfo?, pattern: Regex): AccessibilityNodeInfo? {
        if (node == null) return null
        val text = node.text?.toString()
        if (node.isVisibleToUser && text != null && pattern.matches(text)) return node
        for (i in 0 until node.childCount) findTextIn(node.getChild(i), pattern)?.let { return it }
        return null
    }

    // ==================== 失败取证 ====================

    /**
     * 失败现场：截图 + 无障碍树 + 前台 Activity + 权限 + logcat。
     *
     * 写进 `getExternalFilesDir(null)/liquid-glass-failures/`，由
     * `tools/run-emulator-evidence.sh` 在失败时整体拉回 CI artifact。
     * 没有这些，"超时"只能靠猜（上一轮就是这样）。
     */
    private fun saveEvidence(tag: String, includeScreenshot: Boolean = true) {
        val dir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "liquid-glass-failures")
            .apply { mkdirs() }
        val stamp = SystemClock.uptimeMillis()

        // 身份未确认时只保留诊断文本。
        if (includeScreenshot) runCatching {
            ins.uiAutomation.takeScreenshot()?.let { bitmap ->
                try {
                    dir.resolve("$tag-$stamp.png").outputStream().use {
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                } finally {
                    bitmap.recycle()
                }
            }
        }

        // 无障碍树（含每条文本，用于判断停在哪个界面）
        runCatching {
            val sb = StringBuilder()
            fun walk(node: AccessibilityNodeInfo?, depth: Int) {
                if (node == null || depth > 25) return
                if (node.isVisibleToUser) {
                    val rect = Rect().also { node.getBoundsInScreen(it) }
                    sb.append("  ".repeat(depth))
                        .append(node.className).append(" text=").append(node.text)
                        .append(" desc=").append(node.contentDescription)
                        .append(" bounds=").append(rect.toShortString())
                        .append('\n')
                }
                for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
            }
            walk(ins.uiAutomation.rootInActiveWindow, 0)
            dir.resolve("$tag-$stamp-tree.txt").writeText(sb.toString())
        }

        // 前台 Activity + 权限状态
        runCatching {
            val focus = ui.shell("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'")
            val grants = ui.shell(
                "dumpsys package ${ctx.packageName} | grep -E 'READ_MEDIA|READ_EXTERNAL'"
            )
            dir.resolve("$tag-$stamp-focus.txt").writeText("$focus\n$grants")
        }

        // logcat + crash buffer
        runCatching {
            val main = ui.shell("logcat -d -v threadtime")
            val crash = ui.shell("logcat -d -b crash -v threadtime")
            dir.resolve("$tag-$stamp-logcat.txt").writeText("$main\n=== crash ===\n$crash")
        }

        Log.i(TAG, "evidence saved: $tag (dir=$dir)")
    }

    companion object {
        private const val TAG = "ViewerBackdropDevice"
    }
}
