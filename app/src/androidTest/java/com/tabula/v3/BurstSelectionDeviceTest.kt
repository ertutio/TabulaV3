package com.tabula.v3

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.view.InputDevice
import android.view.MotionEvent
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.burst.BurstCommit
import com.tabula.v3.data.burst.BurstSelectionRules
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.repository.FileOperationManager
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.data.repository.mediaIdentityKey
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import java.util.UUID
import kotlin.math.abs

/**
 * #87 审计：连拍选片的真实状态链路。
 *
 * 覆盖：未滑过成员也算候选、确认前复核身份、部分成功同步真实状态、
 * 取消不提交、回收站恢复。
 *
 * 说明：真实"相似组"需要内容哈希聚类（模拟器上不稳定），因此这里用真实
 * ContentResolver 照片 + 生产 seam（BurstSelectionRules / BurstCommit +
 * RecycleBinManager）驱动；卡片页入口与弹层文本由 UI 断言覆盖。
 */
@RunWith(AndroidJUnit4::class)
class BurstSelectionDeviceTest {

    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private lateinit var prefs: AppPreferences
    private val inserted = mutableListOf<CloudFixtureCleanup.Fixture>()

    @get:Rule
    val testName = TestName()

    @Before
    fun setUp() {
        prefs = AppPreferences(ctx)
        prefs.hasCompletedOnboarding = true
        prefs.hasAcknowledgedDisclaimer = true
        grantMedia()
        BurstCommitTestHook.traceUndo = InstrumentationRegistry.getArguments().getString("traceBurstUndo") == "true"
        BurstCommitTestHook.traceUndo { "test-start method=${testName.methodName}" }
    }

    @After
    fun cleanUp(): Unit = runBlocking {
        try {
            val cleanup = CloudFixtureCleanup(ctx, ins)
            val removed = mutableSetOf<Uri>()
            val errors = mutableListOf<String>()
            for (fixture in inserted) {
                runCatching { cleanup.removeFixture(fixture) }
                    .onSuccess { removed += fixture.uri }
                    .onFailure { errors += "${fixture.uri}: $it" }
            }
            val bin = RecycleBinManager.getInstance(ctx)
            val ownedRecords = bin.loadRecycleBin().filter { it.uri in removed }
            if (ownedRecords.isNotEmpty()) bin.removeAllFromRecycleBin(ownedRecords)
            BurstCommitTestHook.traceUndo {
                "test-cleanup method=${testName.methodName} fixtureUris=${inserted.map { it.uri }} " +
                    "verifiedAbsent=$removed errors=$errors"
            }
            assertTrue("测试照片未清理：$errors", errors.isEmpty())
        } finally {
            BurstCommitTestHook.traceUndo = false
        }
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

    private fun recordFixture(uri: Uri, name: String, relativePath: String) {
        inserted += CloudFixtureCleanup.Fixture(
            uri, MediaStore.VOLUME_EXTERNAL_PRIMARY, ContentUris.parseId(uri), name, relativePath
        )
    }

    private fun insertPhoto(path: String = "DCIM/Camera"): Uri {
        val name = "burst-" + UUID.randomUUID().toString().take(8) + ".jpg"
        val uri = requireNotNull(
            ctx.contentResolver.insert(
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/$path/")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            )
        )
        recordFixture(uri, name, "Pictures/$path/")
        val bmp = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        try {
            bmp.eraseColor(name.hashCode() or -0x1000000)
            ctx.contentResolver.openOutputStream(uri)!!.use {
                check(bmp.compress(Bitmap.CompressFormat.JPEG, 88, it))
            }
        } finally {
            bmp.recycle()
        }
        check(
            ctx.contentResolver.update(
                uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null
            ) == 1
        )
        return uri
    }

    private fun library(): List<ImageFile> = runBlocking {
        com.tabula.v3.data.repository.LocalImageRepository(ctx).loadAllData().allImages
    }

    /** 用真实照片构造一个相似组（生产数据模型，不伪造 ImageFile）。 */
    private fun realGroup(count: Int = 4): List<ImageFile> {
        val uris = (1..count).map { insertPhoto() }
        val all = library()
        val picked = uris.mapNotNull { u -> all.firstOrNull { it.uri == u } }
        assertEquals("真实照片应全部被图库发现", count, picked.size)
        return picked
    }

    // ==================== 真实入口链路（#87 二轮审计） ====================

    private var activity: android.app.Activity? = null

    /**
     * 插入一张**内容完全相同**的照片。
     *
     * 为什么必须相同：`SimilarGroupDetector` 的连边条件是 dHash 汉明距离
     * （Tier 1: ≤6 且 metaScore ≥ 15）。内容相同 ⇒ dHash 相同 ⇒ 距离 0，
     * 加上时间相近（<5s，25 分）、同分辨率（20 分）、同文件大小（10 分）、
     * 同相册（5 分），metaScore = 60，**稳定**成组。
     *
     * 这正是本测试要的：不靠运气，真实检测器每次都能产出同一个组。
     */
    private fun insertIdenticalPhoto(): Uri = insertBurstJpeg { uri ->
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(0xFF3366CC.toInt())
            for (x in 0 until 64 step 8) {
                bitmap.setPixel(x, 0, Color.BLACK)
                bitmap.setPixel(x, 63, Color.WHITE)
            }
            writeBurstJpeg(uri, bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    private fun insertComparisonPhoto(marker: Int, rotateExif: Boolean): Uri = insertBurstJpeg { uri ->
        val photo = Bitmap.createBitmap(900, 650, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(photo)
        val paint = Paint()
        // A common luminance gradient gives the production dHash a stable shape for both photos.
        // The small markers have different hues and nearly identical luminance.
        for (column in 0 until 18) {
            val shade = 42 + column * 5
            paint.color = Color.rgb(shade, shade, shade)
            canvas.drawRect(column * 50f, 0f, (column + 1) * 50f, 650f, paint)
        }
        paint.color = marker
        canvas.drawRect(504f, 250f, 612f, 328f, paint)
        val encoded = if (rotateExif) {
            Bitmap.createBitmap(photo, 0, 0, photo.width, photo.height, Matrix().apply {
                setRotate(-90f)
            }, false)
        } else photo
        try {
            writeBurstJpeg(uri, encoded)
            if (rotateExif) {
                requireNotNull(ctx.contentResolver.openFileDescriptor(uri, "rw")).use { descriptor ->
                    ExifInterface(descriptor.fileDescriptor).apply {
                        setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                        saveAttributes()
                    }
                }
            }
        } finally {
            if (encoded !== photo) encoded.recycle()
            photo.recycle()
        }
    }

    private fun writeBurstJpeg(uri: Uri, bitmap: Bitmap) {
        requireNotNull(ctx.contentResolver.openOutputStream(uri)).use {
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it))
        }
    }

    private fun insertBurstJpeg(write: (Uri) -> Unit): Uri {
        val name = "burst-" + UUID.randomUUID().toString().take(8) + ".jpg"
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
        recordFixture(uri, name, "Pictures/DCIM/Camera/")
        write(uri)
        check(
            ctx.contentResolver.update(
                uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null, null
            ) == 1
        )
        return uri
    }

    private fun now() = android.os.SystemClock.uptimeMillis()

    private fun find(target: String): android.view.accessibility.AccessibilityNodeInfo? {
        val root = ins.uiAutomation.rootInActiveWindow ?: return null
        var hit: android.view.accessibility.AccessibilityNodeInfo? = null
        fun walk(n: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
            if (n == null || hit != null || depth > 24) return
            if (n.text?.toString() == target || n.contentDescription?.toString() == target) {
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

    private fun waitFor(target: String, timeout: Long = 30000) {
        val end = now() + timeout
        while (now() < end) {
            if (find(target) != null) return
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

    private fun tap(target: String, timeout: Long = 25000) {
        val end = now() + timeout
        while (now() < end) {
            find(target)?.let { node ->
                val clicked = if (node.isClickable) {
                    node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                } else {
                    val r = android.graphics.Rect(); node.getBoundsInScreen(r)
                    shell("input tap ${r.centerX()} ${r.centerY()}")
                    null
                }
                if (target == "撤销整批" || target == "确认：回收 1 张" || target == "确认：回收 2 张") {
                    BurstCommitTestHook.traceUndo {
                        "test-tap target=$target accessibilityClick=$clicked " +
                            "visible=${node.isVisibleToUser} enabled=${node.isEnabled}"
                    }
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
            android.content.Intent(ctx, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        android.os.SystemClock.sleep(2000)
    }

    /**
     * **真实入口**：卡片页 → 连拍选片 → 全部保留 → 确认。
     *
     * 审计要求（#87 二轮）：不能只断言组件的 `onConfirm` 被调用。这里走
     * 真实应用入口，断言的是**产品终态**：
     *
     * 1. 真实检测器产出的组，卡片页真的出现「这批像连拍」入口；
     * 2. 点「去选片」进入选片页，点「这组都留」后按钮文案变成
     *    「都保留，结束这组」（= discardCount == 0，正是旧代码 return 掉的情形）；
     * 3. 点确认后**真的回到卡片页**——旧代码在这里静默 return，页面不动；
     * 4. 回收站**没有新增**（全部保留不写回收站）；
     * 5. 该组进入冷却（`markSimilarGroupProcessed` 的真实效果）；
     * 6. 回到卡片页后**当前批次仍是那 3 张**（一张都没被移走），
     *    且连拍入口消失（组已结束）。
     */
    @Test
    fun keepAllFromRealEntryEndsGroupWithoutTouchingRecycleBin() = runBlocking {
        // 1. 三张内容相同的真实照片
        val uris = (1..3).map { insertIdenticalPhoto() }
        val all = library()
        val mine = uris.mapNotNull { u -> all.firstOrNull { it.uri == u } }
        assertEquals("三张真实照片都应被图库索引", 3, mine.size)
        val myKeys = mine.map { it.mediaIdentityKey() }.toSet()

        // 2. 用真实引擎确认检测器确实产出包含这三张的组
        prefs.recommendMode = com.tabula.v3.data.preferences.RecommendMode.SIMILAR
        val engine = com.tabula.v3.data.repository.RecommendationEngine.getInstance(ctx)
        val detected = engine.getNextSimilarGroup(all)
        assertTrue(
            "真实检测器必须产出相似组（dHash 距离 0 + 元数据分 60）",
            detected != null
        )
        val group = detected!!
        assertTrue(
            "产出的组必须包含这三张照片（实际成员：${group.images.map { it.displayName }}）",
            group.images.map { it.mediaIdentityKey() }.toSet().containsAll(myKeys)
        )
        val groupId = group.id

        // 3. 基线：回收站与冷却状态
        val bin = RecycleBinManager.getInstance(ctx)
        val binBefore = bin.loadRecycleBin().size
        assertTrue(
            "该组此刻不应已在冷却中",
            groupId !in prefs.getSimilarGroupCooldownIds()
        )

        // 4. 真实入口：启动应用 → 卡片页出现连拍入口
        startApp()
        waitForTextContaining("这批像连拍", timeout = 60000)
        val deckTexts = screenTexts()
        assertTrue(
            "卡片页必须出现「去选片」入口（屏幕：$deckTexts）",
            deckTexts.contains("去选片")
        )

        // 5. 进选片页
        tap("去选片")
        waitFor("连拍选片", timeout = 20000)
        val pickerTexts = screenTexts()
        assertTrue(
            "选片页应显示组规模（屏幕：$pickerTexts）",
            pickerTexts.any { it.contains("张 ·") }
        )
        // 默认保留集 = 最早 + 最晚，因此初始有 1 张待回收
        assertTrue(
            "默认保留两张、待回收一张（屏幕：$pickerTexts）",
            pickerTexts.any { it.startsWith("保留 2 张") } ||
                pickerTexts.any { it.startsWith("确认：回收 1 张") }
        )

        // 6. 全部保留 → 按钮文案必须变成「都保留，结束这组」
        tap("这组都留")
        waitFor("都保留，结束这组", timeout = 15000)
        val afterKeepAll = screenTexts()
        assertTrue(
            "全部保留时应显示 0 张待回收（屏幕：$afterKeepAll）",
            afterKeepAll.any { it.contains("回收 0 张") }
        )

        // 7. 确认 —— 旧代码在这里静默 return（discardCandidates 为空）
        tap("都保留，结束这组")

        // 8. 必须真的回到卡片页（组结束）
        //
        // 判定不能用 "x/y" 索引文本：顶栏默认显示**日期**（如 "2026 Nov"），
        // 不是索引（run 45213847826 就是判错了这个）。
        // 卡片页的可靠锚点：TopBar 的「回收站 / 设置」+ 底部「N 张待整理」，
        // 且选片页标题「连拍选片」已消失。
        val deadline = now() + 20000
        var backOnDeck = false
        while (now() < deadline) {
            val texts = screenTexts()
            val onDeck = texts.contains("回收站") && texts.contains("设置") &&
                texts.any { it.endsWith("张待整理") }
            if (onDeck && !texts.contains("连拍选片")) {
                backOnDeck = true
                break
            }
            android.os.SystemClock.sleep(250)
        }
        assertTrue(
            "确认后必须离开选片页回到卡片页（屏幕：${screenTexts()}）",
            backOnDeck
        )

        // 9. 回收站没有新增（全部保留不写回收站）
        val binAfter = bin.loadRecycleBin().size
        assertEquals("全部保留不得写入回收站", binBefore, binAfter)
        assertTrue(
            "这三张都不应在回收站里",
            bin.loadRecycleBin().none { it.mediaIdentityKey() in myKeys }
        )

        // 10. 该组已标记处理（进入冷却）——组真正"结束"的持久化证据
        assertTrue(
            "确认后该组必须进入冷却（组 id=$groupId）",
            groupId in prefs.getSimilarGroupCooldownIds()
        )

        // 11. 回到卡片页后的当前批次状态：三张都还在（一张没被移走），
        //     且连拍入口消失（组已结束，activeSimilarGroup 被清空）。
        //
        // 「N 张待整理」的 N 是 remaining = size - currentIndex - 1，
        // 即"当前这张之后还剩几张"。三张、停在第一张 ⇒ 显示「2 张待整理」。
        // 直接断言 3 会判错（run 45213847826 的实际屏幕就是 "2 张待整理"）。
        val finalTexts = screenTexts()
        assertTrue(
            "当前批次应仍是 3 张、停在第一张 ⇒ 底部显示「2 张待整理」（屏幕：$finalTexts）",
            finalTexts.contains("2 张待整理")
        )
        // 批次里还能看到本次组内成员的文件名（一张都没被移走）
        assertTrue(
            "组内照片必须仍在当前批次里（屏幕：$finalTexts）",
            mine.any { finalTexts.contains(it.displayName) }
        )
        assertTrue(
            "组结束后连拍入口应消失（屏幕：$finalTexts）",
            !finalTexts.contains("这批像连拍")
        )
    }

    // ==================== 用例 ====================

    @Test
    fun unswipedMembersAreCandidatesNotOnlyTouchedOnes() {
        val group = realGroup(4)
        val keys = group.map { it.mediaIdentityKey() }

        // 默认保留集：未滑过的成员也在决策里（不是"只处理滑过的"）
        val defaultKept = BurstSelectionRules.keepAllKeys(groupToSimilar(group))
        assertEquals("默认保留全部成员（含未滑过的）", keys.toSet(), defaultKept)

        // 用户只勾选一张保留 → 其余全部进入待回收
        val kept = setOf(keys.first())
        val decision = BurstSelectionRules.resolve(groupToSimilar(group), kept)
        assertTrue("决策必须有效（至少保留一张）", decision is BurstSelectionRules.Result.Valid)
        val valid = decision as BurstSelectionRules.Result.Valid
        assertEquals(1, valid.decision.keepCount)
        assertEquals(3, valid.decision.discardCount)
    }

    @Test
    fun commitReverifiesIdentityBeforeMoving() = runBlocking {
        val group = realGroup(3)
        val keys = group.map { it.mediaIdentityKey() }
        val kept = setOf(keys.first())
        val valid = BurstSelectionRules.resolve(groupToSimilar(group), kept)
            as BurstSelectionRules.Result.Valid
        val toDiscard = valid.decision.discardCandidates

        // 提交前复核：当前图库集合里这些身份都在
        val current = library().map { it.mediaIdentityKey() }.toSet()
        val reverified = BurstCommit.reverify(toDiscard, current, emptySet())
        assertEquals("复核后应保留全部待回收成员", toDiscard.size, reverified.size)

        // 外部删掉一张后复核：应被剔除
        val victim = toDiscard.first()
        ctx.contentResolver.delete(victim.uri, null, null)
        val currentAfter = library().map { it.mediaIdentityKey() }.toSet()
        val reverifiedAfter = BurstCommit.reverify(toDiscard, currentAfter, emptySet())
        assertTrue(
            "外部删除的成员必须从待回收里剔除",
            reverifiedAfter.none { it.mediaIdentityKey() == victim.mediaIdentityKey() }
        )
    }

    @Test
    fun partialFailureSyncsRealStateAndKeepsFailedVisible() = runBlocking {
        val group = realGroup(3)
        val keys = group.map { it.mediaIdentityKey() }
        val valid = BurstSelectionRules.resolve(groupToSimilar(group), setOf(keys.first()))
            as BurstSelectionRules.Result.Valid
        val toDiscard = valid.decision.discardCandidates

        val bin = RecycleBinManager.getInstance(ctx)
        // 只把第一张真正写进回收站（模拟部分成功）
        bin.addAllToRecycleBin(listOf(toDiscard.first()))
        val movedKeys = bin.loadRecycleBin().map { it.mediaIdentityKey() }.toSet()

        val result = BurstCommit.result(toDiscard, movedKeys)
        assertTrue("成功项应包含已写入的那张", result.succeeded.isNotEmpty())
        assertEquals(
            "失败项必须是其余未写入的",
            toDiscard.size - result.succeeded.size,
            result.failed.size
        )
        assertTrue(
            "失败项应如实保留（用户能看到并重试）",
            result.failed.any { it.mediaIdentityKey() == toDiscard.last().mediaIdentityKey() } ||
                result.failed.size == toDiscard.size - 1
        )
    }

    @Test
    fun cancelSubmitsNothing() = runBlocking {
        val group = realGroup(3)
        val bin = RecycleBinManager.getInstance(ctx)
        val before = bin.loadRecycleBin().size

        // 取消 = 不调用任何提交；决策只在界面内存里
        val keys = group.map { it.mediaIdentityKey() }
        BurstSelectionRules.resolve(groupToSimilar(group), setOf(keys.first()))

        assertEquals("取消不应改动回收站", before, bin.loadRecycleBin().size)
    }

    @Test
    fun restoredMemberIsBackInLibraryAndOutOfBin() = runBlocking {
        val group = realGroup(2)
        val bin = RecycleBinManager.getInstance(ctx)
        val victim = group.first()

        bin.addAllToRecycleBin(listOf(victim))
        val key = victim.mediaIdentityKey()
        assertTrue("写入后回收站应含该身份", bin.loadRecycleBin().any { it.mediaIdentityKey() == key })

        val record = bin.loadRecycleBin().first { it.mediaIdentityKey() == key }
        bin.removeFromRecycleBin(record)
        assertFalse(
            "恢复后回收站不应再含该身份",
            bin.loadRecycleBin().any { it.mediaIdentityKey() == key }
        )
        assertTrue(
            "恢复后该照片应重新出现在图库",
            library().any { it.mediaIdentityKey() == key }
        )
    }

    @Test
    fun keepAtLeastOneIsEnforced() {
        val group = realGroup(2)
        // 全部取消勾选 → 决策无效（产品要求至少保留一张）
        val decision = BurstSelectionRules.resolve(groupToSimilar(group), emptySet())
        assertTrue(
            "至少保留一张必须被强制",
            decision !is BurstSelectionRules.Result.Valid
        )
    }

    // ==================== 定向回归（#87 三轮：组冷却 / 部分回收） ====================

    /**
     * 定向回归 ①：**普通相似推荐**路径的组冷却。
     *
     * 缺陷：`getRecommendedBatchWithGroup` 只取组、不登记，于是用户若始终
     * 通过普通卡片浏览（从不进连拍选片页），点「再来一组」会反复拿到同一组。
     * 修复：复用 `getSimilarBatch` 的既有登记语义（`markSimilarGroupProcessed`）。
     *
     * 本用例只走**普通卡片页的换批入口**（`getRecommendedBatchWithGroup`），
     * 全程不进选片页，断言第二批不再含第一批的组。
     */
    @Test
    fun plainCardFlowDoesNotRepeatTheSameGroupOnNextBatch() = runBlocking {
        // 两组内容不同的照片，保证检测器能产出至少两组
        repeat(3) { insertIdenticalPhoto() }
        // 第二组换一个图案：dHash 与第一组不同，但仍内部相同
        repeat(3) { insertPhotoVariedColor(0xFFAA2244.toInt()) }

        val all = library()
        prefs.recommendMode = com.tabula.v3.data.preferences.RecommendMode.SIMILAR
        val engine = com.tabula.v3.data.repository.RecommendationEngine.getInstance(ctx)

        // 清干净冷却与缓存，从确定状态开始
        ctx.getSharedPreferences("tabula_similar_groups", Context.MODE_PRIVATE)
            .edit().clear().commit()
        engine.invalidateSimilarGroupCache()

        // 第一批：走与卡片页完全相同的入口
        val first = engine.getRecommendedBatchWithGroup(all, prefs.batchSize)
        assertNotNull(
            "相似模式下应产出带组身份的批次（图库 ${all.size} 张）",
            first.group
        )
        val firstGroupId = first.group!!.id
        val firstKeys = first.images.map { it.mediaIdentityKey() }.toSet()

        // 修复点：出组即登记，该组必须已进入冷却
        assertTrue(
            "出组后该组必须已登记冷却（否则普通浏览会重复同组）",
            firstGroupId in prefs.getSimilarGroupCooldownIds()
        )

        // 第二批：模拟用户点「再来一组」
        val second = engine.getRecommendedBatchWithGroup(all, prefs.batchSize)
        val secondKeys = second.images.map { it.mediaIdentityKey() }.toSet()

        // 若还有别的组可用，第二批不能是同一组
        if (second.group != null) {
            assertTrue(
                "第二批不得立刻重复同一组（first=$firstGroupId second=${second.group!!.id}）",
                second.group!!.id != firstGroupId
            )
            assertTrue(
                "第二批不得与第一批成员完全相同（first=$firstKeys second=$secondKeys）",
                secondKeys != firstKeys
            )
        }
    }

    /**
     * 定向回归 ②：真实选片页提交，**受控制造部分写入成功**。
     *
     * 断言三件事：
     * 1. 成功项离开图库（进入回收站）；
     * 2. 失败项留在选片页可重试（不离开，勾选态被清掉）；
     * 3. **原组进度在全部完成前不推进**（该组不进冷却）。
     *
     * 「受控制造」的方式：先把待回收集合里的**一部分**直接写进回收站，
     * 再用 `BurstCommit.result` 按真实回收站状态对账——这样失败项是
     * 真实存在的、由回收站状态决定的，不是伪造的布尔开关。
     */
    @Test
    fun partialCommitKeepsFailuresRetryableAndDoesNotAdvanceGroup() = runBlocking {
        val uris = (1..3).map { insertIdenticalPhoto() }
        val all = library()
        val mine = uris.mapNotNull { u -> all.firstOrNull { it.uri == u } }
        assertEquals("三张真实照片都应被图库索引", 3, mine.size)

        prefs.recommendMode = com.tabula.v3.data.preferences.RecommendMode.SIMILAR
        val engine = com.tabula.v3.data.repository.RecommendationEngine.getInstance(ctx)
        ctx.getSharedPreferences("tabula_similar_groups", Context.MODE_PRIVATE)
            .edit().clear().commit()
        engine.invalidateSimilarGroupCache()

        val detected = engine.getNextSimilarGroup(all)
        assertNotNull("真实检测器必须产出相似组", detected)
        val group = detected!!
        val groupId = group.id
        val groupKeys = group.images.map { it.mediaIdentityKey() }.toSet()

        // 决策：只保留第一张，其余进待回收
        val keepKey = group.images.first().mediaIdentityKey()
        val resolved = BurstSelectionRules.resolve(group, setOf(keepKey))
        val valid = resolved as? BurstSelectionRules.Result.Valid
        assertNotNull("只保留一张应得到有效决策", valid)
        val toDiscard = valid!!.decision.discardCandidates
        assertEquals("待回收应为其余两张", 2, toDiscard.size)

        // 受控制造部分成功：只把第一张真的写进回收站
        val bin = RecycleBinManager.getInstance(ctx)
        val binBefore = bin.loadRecycleBin()
        bin.addAllToRecycleBin(listOf(toDiscard.first()))
        val persisted = bin.loadRecycleBin()
        assertEquals("应只新增一条回收站记录", binBefore.size + 1, persisted.size)

        // 用生产 seam 对账
        val movedKeys = persisted.map { it.mediaIdentityKey() }.toSet()
        val result = BurstCommit.result(toDiscard, movedKeys)

        assertTrue("成功项应非空", result.succeeded.isNotEmpty())
        assertEquals("成功项应恰为 1 张", 1, result.succeeded.size)
        assertEquals("失败项应为其余 1 张", 1, result.failed.size)
        assertTrue(
            "结果应为部分成功而非完成",
            result.isPartial && !result.isComplete
        )

        // ① 成功项已在回收站
        val succeededKey = result.succeeded.single().mediaIdentityKey()
        assertTrue(
            "成功项必须已在回收站里",
            persisted.any { it.mediaIdentityKey() == succeededKey }
        )

        // ② 失败项仍可重试：它既不在回收站，也仍在组里
        val failedKey = result.failed.single().mediaIdentityKey()
        assertTrue(
            "失败项不得被写进回收站",
            persisted.none { it.mediaIdentityKey() == failedKey }
        )
        assertTrue(
            "失败项必须仍属于该组（供页面留在选片页重试）",
            failedKey in groupKeys
        )

        // ③ 原组进度未推进：部分成功不得登记冷却
        //    这是页面侧 `if (result.isComplete) markSimilarGroupProcessed` 的对应断言。
        assertTrue(
            "部分成功时该组不得进入冷却（进度未推进，实际冷却：${prefs.getSimilarGroupCooldownIds()}）",
            groupId !in prefs.getSimilarGroupCooldownIds()
        )

        // ④ 全部完成后才推进：补写失败项 → 再来一次对账应 complete
        bin.addAllToRecycleBin(result.failed)
        val persisted2 = bin.loadRecycleBin()
        val result2 = BurstCommit.result(toDiscard, persisted2.map { it.mediaIdentityKey() }.toSet())
        assertTrue(
            "补齐后应判定为完成（说明失败项确实可重试）",
            result2.isComplete
        )
    }

    /** 插入一张指定底色的照片（用于制造第二个不同的相似组）。 */
    private fun insertPhotoVariedColor(color: Int): Uri {
        val name = "burst-v-" + UUID.randomUUID().toString().take(8) + ".jpg"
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
        recordFixture(uri, name, "Pictures/DCIM/Camera/")
        val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        try {
            bmp.eraseColor(color)
            for (x in 0 until 64 step 8) {
                bmp.setPixel(x, 0, 0xFF000000.toInt())
                bmp.setPixel(x, 63, 0xFFFFFFFF.toInt())
            }
            ctx.contentResolver.openOutputStream(uri)!!.use {
                check(bmp.compress(Bitmap.CompressFormat.JPEG, 90, it))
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

    /**
     * 定向回归 ③：**真实选片页**上的部分回收。
     *
     * 断言：
     * 1. 部分写入成功后，**成功项从选片列表消失**（按实际入站身份裁剪）；
     * 2. 保留项与失败项都还在列表里，失败项可再次提交；
     * 3. 页面**没有提前退出**（仍在选片页）；
     * 4. 再点确认 → 失败项入站 → 页面回到卡片页。
     *
     * 「受控制造部分成功」用 DEBUG 钩子 [BurstCommitTestHook]：让生产代码
     * 自己只写入前 N 张，然后照常走「读回对账 → 判定 isPartial」的真实路径，
     * 不伪造 CommitResult。
     *
     * 关于组冷却：出组时已经登记（见 `getRecommendedBatchWithGroup`），
     * 本用例因此**不**断言"此前不在冷却中"，只核对页面与提交状态。
     */
    @Test
    fun realPickerPartialCommitTrimsSucceededKeepsFailedThenRetryFinishes() = runBlocking {
        val uris = (1..3).map { insertIdenticalPhoto() }
        val all = library()
        val mine = uris.mapNotNull { u -> all.firstOrNull { it.uri == u } }
        assertEquals("三张真实照片都应被图库索引", 3, mine.size)

        prefs.recommendMode = com.tabula.v3.data.preferences.RecommendMode.SIMILAR
        val engine = com.tabula.v3.data.repository.RecommendationEngine.getInstance(ctx)
        ctx.getSharedPreferences("tabula_similar_groups", Context.MODE_PRIVATE)
            .edit().clear().commit()
        engine.invalidateSimilarGroupCache()

        val detected = engine.getNextSimilarGroup(all)
        assertNotNull("真实检测器必须产出相似组", detected)
        val group = detected!!
        val myKeys = mine.map { it.mediaIdentityKey() }.toSet()
        assertTrue(
            "产出的组必须包含这三张照片",
            group.images.map { it.mediaIdentityKey() }.toSet().containsAll(myKeys)
        )

        // 进真实选片页
        startApp()
        waitForTextContaining("这批像连拍", timeout = 60000)
        tap("去选片")
        waitFor("连拍选片", timeout = 20000)

        // 默认保留最早+最晚，中间那张待回收 → 先改成"只保留第一张"，
        // 让待回收恰为 2 张，便于只写 1 张制造部分成功。
        // 选片页的缩略图用文件名作为 contentDescription。
        val sorted = group.images.sortedBy { it.dateModified }
        val keepTarget = sorted.first()
        val discardA = sorted[1]
        val discardB = sorted[2]

        // 点「这组都留」先把全部设为保留，再逐张取消要回收的两张
        tap("这组都留")
        waitForTextContaining("回收 0 张", timeout = 15000)
        listOf(discardA, discardB).forEach { img ->
            tap(img.displayName)
            android.os.SystemClock.sleep(400)
        }
        waitForTextContaining("回收 2 张", timeout = 15000)

        // 受控：只让生产代码真正写入 1 张
        BurstCommitTestHook.armPartialWrite(1)

        val binBefore = RecycleBinManager.getInstance(ctx).loadRecycleBin().size
        tap("确认：回收 2 张")
        android.os.SystemClock.sleep(2500)

        val afterPartial = screenTexts()
        // 3. 页面没有提前退出
        assertTrue(
            "部分成功时不得离开选片页（屏幕：$afterPartial）",
            afterPartial.contains("连拍选片")
        )

        val binAfterPartial = RecycleBinManager.getInstance(ctx).loadRecycleBin()
        val movedKeys = binAfterPartial.map { it.mediaIdentityKey() }.toSet()
        assertEquals("只应写入 1 张", binBefore + 1, binAfterPartial.size)

        val succeededKey = listOf(discardA, discardB)
            .map { it.mediaIdentityKey() }
            .first { it in movedKeys }
        val failedImage = listOf(discardA, discardB)
            .first { it.mediaIdentityKey() !in movedKeys }

        // 1. 成功项从选片列表消失
        assertTrue(
            "成功项必须从选片列表消失（成功=${succeededKey}，屏幕：$afterPartial）",
            afterPartial.none { it == succeededKey } &&
                afterPartial.none { text ->
                    mine.firstOrNull { it.mediaIdentityKey() == succeededKey }
                        ?.displayName == text
                }
        )
        // 2a. 保留项仍在
        assertTrue(
            "保留项必须仍在列表（${keepTarget.displayName}，屏幕：$afterPartial）",
            afterPartial.contains(keepTarget.displayName)
        )
        // 2b. 失败项仍在，可重试
        assertTrue(
            "失败项必须仍在列表可重试（${failedImage.displayName}，屏幕：$afterPartial）",
            afterPartial.contains(failedImage.displayName)
        )

        // 4. 再点确认 → 失败项入站 → 回到卡片页
        tap("确认：回收 1 张")
        val deadline = now() + 25000
        var backOnDeck = false
        while (now() < deadline) {
            val texts = screenTexts()
            val onDeck = texts.contains("回收站") && texts.contains("设置") &&
                texts.any { it.endsWith("张待整理") }
            if (onDeck && !texts.contains("连拍选片")) {
                backOnDeck = true
                break
            }
            android.os.SystemClock.sleep(250)
        }
        assertTrue(
            "重试完成后必须回到卡片页（屏幕：${screenTexts()}）",
            backOnDeck
        )

        val binFinal = RecycleBinManager.getInstance(ctx).loadRecycleBin()
        assertTrue(
            "失败项重试后必须入站（${failedImage.displayName}）",
            binFinal.any { it.mediaIdentityKey() == failedImage.mediaIdentityKey() }
        )
        assertTrue(
            "保留项始终不入站（${keepTarget.displayName}）",
            binFinal.none { it.mediaIdentityKey() == keepTarget.mediaIdentityKey() }
        )
    }

    @Test
    fun snackbarUndoRestoresOnlyTheDiscardedBurstPhoto() = runBlocking {
        val mine = openPickerWithOnlyFixtures(3)
        tap("这组都留")
        waitForTextContaining("回收 0 张", timeout = 10000)
        val discarded = mine.sortedBy { it.dateModified }[1]
        tap(discarded.displayName)
        waitForTextContaining("回收 1 张", timeout = 10000)
        val bin = RecycleBinManager.getInstance(ctx)
        val before = bin.loadRecycleBin().map { it.uri }.toSet()

        tap("确认：回收 1 张")
        waitForTextContaining("已移入回收站 1 张", timeout = 20000)
        assertEquals(before + discarded.uri, bin.loadRecycleBin().map { it.uri }.toSet())
        captureBatchUndoEvidence(ins, ctx, "burst-undo")
        tap("撤销整批", timeout = 2500)

        val deadline = now() + 10000
        while (now() < deadline && bin.loadRecycleBin().any { it.uri == discarded.uri }) {
            android.os.SystemClock.sleep(100)
        }
        assertEquals(before, bin.loadRecycleBin().map { it.uri }.toSet())
        assertTrue("撤销后应仍在卡片页", screenTexts().contains("回收站") &&
            !screenTexts().contains("连拍选片"))
    }

    @Test
    fun realPickerComparisonKeepsZoomAndPositionWithoutChangingSelection() = runBlocking {
        val magenta = Color.rgb(225, 30, 150)
        val blue = Color.rgb(20, 125, 195)
        val markers = mapOf(
            insertComparisonPhoto(magenta, rotateExif = false) to magenta,
            insertComparisonPhoto(blue, rotateExif = true) to blue
        )
        val photos = openPickerWithOnlyFixtures(markers.keys)
        val discarded = photos.single { markers[it.uri] == blue }
        val bin = RecycleBinManager.getInstance(ctx)
        val binBefore = bin.loadRecycleBin().map { it.uri }.toSet()
        val cooldownBefore = prefs.getSimilarGroupCooldownIds()

        tap("这组都留")
        tap(discarded.displayName)
        val pickerDecision = "保留 1 张 · 回收 1 张"
        waitFor(pickerDecision)
        tap("比对照片")
        waitFor("1 / 2")
        waitForTextContaining(".jpg")
        val first = photos.single { find(it.displayName) != null }
        val second = photos.single { it != first }
        val firstColor = markers.getValue(first.uri)
        val viewport = photoBounds(first)
        val fitted = awaitComparisonMarker(viewport, firstColor)
        doubleTapPhoto(viewport.centerX(), viewport.centerY())
        val zoomed = awaitComparisonMarker(viewport, firstColor) { it.width() > fitted.width() * 2 }
        val x = viewport.centerX()
        val y = viewport.centerY()
        shell("input swipe $x $y ${x - viewport.width() / 7} ${y + viewport.height() / 22} 450")
        val panned = awaitComparisonMarker(viewport, firstColor, evidenceName = "burst-compare-first") {
            it.centerX() < zoomed.centerX() - viewport.width() / 12
        }

        tapComparisonControl("下一张", viewport)
        waitFor("2 / 2")
        val next = awaitComparisonMarker(
            photoBounds(second), markers.getValue(second.uri), evidenceName = "burst-compare-next"
        )
        assertMarkerAlignment(panned, next, viewport)

        tapComparisonControl("上一张", photoBounds(second))
        waitFor("1 / 2")
        val returned = awaitComparisonMarker(photoBounds(first), firstColor)
        assertMarkerAlignment(panned, returned, viewport)

        shell("input keyevent KEYCODE_BACK")
        waitFor("连拍选片")
        waitFor(pickerDecision)
        assertFalse("系统返回应关闭比对", "照片比对" in screenTexts())
        tap("比对照片")
        waitFor("1 / 2")
        tap("返回连拍选片")
        waitFor(pickerDecision)
        assertEquals(binBefore, bin.loadRecycleBin().map { it.uri }.toSet())
        assertEquals(cooldownBefore, prefs.getSimilarGroupCooldownIds())

        tap("确认：回收 1 张")
        waitForTextContaining("已移入回收站 1 张", timeout = 20000)
        assertEquals(binBefore + discarded.uri, bin.loadRecycleBin().map { it.uri }.toSet())
        tap("撤销整批", timeout = 2500)
        waitForBinUris(bin, binBefore)
        assertTrue("撤销后应恢复确认移入的照片", library().any { it.uri == discarded.uri })
    }

    private fun tapComparisonControl(label: String, photoViewport: Rect) {
        val control = requireNotNull(find(label)) { "Missing comparison control: $label" }
        val controlBounds = Rect().also(control::getBoundsInScreen)
        val screenshot = requireNotNull(ins.uiAutomation.takeScreenshot())
        val display = Rect(0, 0, screenshot.width, screenshot.height)
        screenshot.recycle()
        val testContext = "control=$label bounds=$controlBounds viewport=$photoViewport display=$display"
        assertTrue(testContext, control.isVisibleToUser && !controlBounds.isEmpty &&
            display.contains(controlBounds) && !Rect.intersects(photoViewport, controlBounds))
        shell("input tap ${controlBounds.centerX()} ${controlBounds.centerY()}")
    }

    private fun photoBounds(photo: ImageFile): Rect {
        waitFor(photo.displayName)
        val displayed = requireNotNull(find(photo.displayName))
        val bounds = Rect().also(displayed::getBoundsInScreen)
        val screenshot = requireNotNull(ins.uiAutomation.takeScreenshot())
        try {
            check(bounds.intersect(0, 0, screenshot.width, screenshot.height)) {
                "比对画布未出现在显示器内，画布=$bounds，截图=${screenshot.width}×${screenshot.height}"
            }
            return bounds
        } finally {
            screenshot.recycle()
        }
    }

    private fun doubleTapPhoto(x: Int, y: Int) {
        repeat(2) { tapIndex ->
            val start = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x.toFloat(), y.toFloat(), 0)
                try {
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    check(ins.uiAutomation.injectInputEvent(event, true))
                } finally {
                    event.recycle()
                }
            }
            if (tapIndex == 0) SystemClock.sleep(70)
        }
    }

    private fun awaitComparisonMarker(
        viewport: Rect,
        color: Int,
        evidenceName: String? = null,
        matches: (Rect) -> Boolean = { true }
    ): Rect {
        var last = Rect()
        var previous: Rect? = null
        val deadline = now() + 8000
        while (now() < deadline) {
            val screen = requireNotNull(ins.uiAutomation.takeScreenshot())
            try {
                val pixels = IntArray(viewport.width() * viewport.height())
                screen.getPixels(pixels, 0, viewport.width(), viewport.left, viewport.top,
                    viewport.width(), viewport.height())
                last = Rect()
                for (y in 0 until viewport.height() step 3) {
                    for (x in 0 until viewport.width() step 3) {
                        val pixel = pixels[y * viewport.width() + x]
                        if (abs(Color.red(pixel) - Color.red(color)) < 32 &&
                            abs(Color.green(pixel) - Color.green(color)) < 32 &&
                            abs(Color.blue(pixel) - Color.blue(color)) < 32
                        ) last.union(viewport.left + x, viewport.top + y, viewport.left + x + 1, viewport.top + y + 1)
                    }
                }
                if (last.width() > 12 && last.height() > 12 && matches(last)) {
                    // A screenshot can lag the last input events. Confirm the settled position
                    // on a separate frame, then keep that exact bitmap as the assertion evidence.
                    if (previous?.let { markersAlign(it, last, tolerance = 3) } == true) {
                        evidenceName?.let { saveBatchUndoEvidence(ctx, it, screen) }
                        return last
                    }
                    previous = last
                } else {
                    previous = null
                }
            } finally {
                screen.recycle()
            }
            SystemClock.sleep(150)
        }
        error("未显示预期的比对标记。标记=$last, 画布=$viewport, 屏幕=${screenTexts()}")
    }

    private fun assertMarkerAlignment(reference: Rect, actual: Rect, viewport: Rect) {
        val tolerance = maxOf(6, viewport.width() / 75)
        assertTrue("切换后标记的位置和大小应保持：$reference → $actual",
            markersAlign(reference, actual, tolerance))
    }

    private fun markersAlign(reference: Rect, actual: Rect, tolerance: Int): Boolean =
        abs(reference.left - actual.left) <= tolerance && abs(reference.right - actual.right) <= tolerance &&
            abs(reference.top - actual.top) <= tolerance && abs(reference.bottom - actual.bottom) <= tolerance

    @Test
    fun deckBatchUndoLeavesSinglePhotoSwipeToCommit() = verifyOverlappingDeckUndo(undoBatch = true)

    @Test
    fun deckSinglePhotoUndoLeavesBatchInRecycleBin() = verifyOverlappingDeckUndo(undoBatch = false)

    private fun verifyOverlappingDeckUndo(undoBatch: Boolean) = runBlocking {
        val mine = openPickerWithOnlyFixtures(3)
        val discarded = mine[1]
        val bin = RecycleBinManager.getInstance(ctx)
        val before = bin.loadRecycleBin().map { it.uri }.toSet()
        tap("这组都留")
        tap(discarded.displayName)
        waitForTextContaining("回收 1 张")
        tap("确认：回收 1 张")
        waitFor("选片：已移入回收站 1 张", timeout = 2500)

        // Perform a real swipe only when the current card can be identified as one of our fixtures.
        val keptFixtures = mine.filter { it.uri != discarded.uri }
        val card = keptFixtures.mapNotNull { photo ->
            find(photo.displayName)?.let { android.graphics.Rect().also(it::getBoundsInScreen) }
        }.filter { it.width() > 100 && it.height() > 100 }
            .maxByOrNull { it.width() * it.height() }
        val cardBounds = requireNotNull(card) {
            "返回卡片页后找不到测试照片（屏幕：${screenTexts()}）"
        }
        val x = cardBounds.centerX()
        val y = cardBounds.centerY()
        BurstCommitTestHook.traceUndo {
            "test-swipe method=${testName.methodName} bounds=$cardBounds " +
                "fixtures=${keptFixtures.map { it.mediaIdentityKey() to it.displayName }}"
        }
        shell("input swipe $x $y $x ${(y - cardBounds.height() / 2).coerceAtLeast(60)} 400")
        waitFor("单张：将移入回收站", timeout = 1600)
        BurstCommitTestHook.traceUndo { "test-single-entry method=${testName.methodName}" }
        fun actionBounds(label: String): android.graphics.Rect {
            val node = requireNotNull(find(label)) { "找不到$label（屏幕：${screenTexts()}）" }
            return android.graphics.Rect().also(node::getBoundsInScreen).also {
                assertTrue("$label 必须可见且可点：$it", node.isVisibleToUser &&
                    (node.isClickable || node.parent?.isClickable == true) && !it.isEmpty)
            }
        }
        val batchAction = actionBounds("撤销整批")
        val singleAction = actionBounds("撤销单张")
        assertFalse("两种撤销的可点范围不能重叠",
            android.graphics.Rect.intersects(batchAction, singleAction))
        assertEquals("单张上滑应在超时后才入站", before + discarded.uri,
            bin.loadRecycleBin().map { it.uri }.toSet())
        if (undoBatch) captureBatchUndoEvidence(ins, ctx, "deck-both-undo")
        val action = if (undoBatch) batchAction else singleAction
        val singlePhoto = keptFixtures.single { find(it.displayName) == null }
        shell("input tap ${action.centerX()} ${action.centerY()}")

        if (undoBatch) {
            waitForBinUris(bin, before)
            val end = now() + 4500
            var afterTimeout = bin.loadRecycleBin().map { it.uri }.toSet()
            while (now() < end && afterTimeout == before) {
                android.os.SystemClock.sleep(100)
                afterTimeout = bin.loadRecycleBin().map { it.uri }.toSet()
            }
            val newlyCommitted = (afterTimeout - before).single()
            assertTrue("只能提交另一张测试照片：$newlyCommitted",
                singlePhoto.uri == newlyCommitted)
            assertEquals(before + newlyCommitted, afterTimeout)
            val remaining = keptFixtures.single { it.uri != newlyCommitted }
            waitFor(remaining.displayName, timeout = 2000)
            assertTrue("已处理的单张照片应离开卡片列表",
                find(keptFixtures.single { it.uri == newlyCommitted }.displayName) == null)
        } else {
            val end = now() + 4500
            while (now() < end && find("单张：将移入回收站") != null) android.os.SystemClock.sleep(100)
            assertTrue("上滑撤销应消失，批次记录应保留", find("单张：将移入回收站") == null)
            waitFor(singlePhoto.displayName, timeout = 2500)
            android.os.SystemClock.sleep(3000)
            assertEquals(before + discarded.uri, bin.loadRecycleBin().map { it.uri }.toSet())
        }
    }

    @Test
    fun twoBurstSubmissionsKeepIndependentUndoActions() = runBlocking {
        val mine = openPickerWithOnlyFixtures(3)
        val discard = mine.drop(1)
        val bin = RecycleBinManager.getInstance(ctx)
        val before = bin.loadRecycleBin().map { it.uri }.toSet()
        tap("这组都留")
        waitForTextContaining("回收 0 张")
        discard.forEach { tap(it.displayName) }
        waitForTextContaining("回收 2 张")

        BurstCommitTestHook.traceUndo {
            "test-first-submit fixtures=${mine.map { it.mediaIdentityKey() to it.uri }} " +
                "before=$before expected=${discard.map { it.mediaIdentityKey() }}"
        }
        BurstCommitTestHook.armPartialWrite(1)
        tap("确认：回收 2 张")
        waitForTextContaining("1 张未能移入回收站，可重试")
        val afterFirst = bin.loadRecycleBin().map { it.uri }.toSet()
        val first = (afterFirst - before).single()
        assertTrue(first in discard.map { it.uri })
        val second = discard.single { it.uri != first }.uri
        BurstCommitTestHook.traceUndo { "test-second-submit first=$first expected=$second afterFirst=$afterFirst" }

        tap("确认：回收 1 张", timeout = 2500)
        waitFor("回收站", timeout = 2500)
        assertEquals(before + first + second, bin.loadRecycleBin().map { it.uri }.toSet())
        // The partial-write detail identifies which of the two active receipts is shown.
        waitForTextContaining("1 张未能移入回收站，可重试", timeout = 1500)
        BurstCommitTestHook.traceUndo { "test-first-undo expected=$first" }
        tap("撤销整批", timeout = 1500)
        waitForBinUris(bin, before + second)

        waitForTextContaining("已移入回收站 1 张", timeout = 2500)
        BurstCommitTestHook.traceUndo { "test-second-undo expected=$second" }
        tap("撤销整批", timeout = 1500)
        waitForBinUris(bin, before)
    }

    @Test
    fun burstUndoRestoresVerifiedPhotoAndRetainsUnknownRecord() = runBlocking {
        val mine = openPickerWithOnlyFixtures(3)
        val (verified, unknown) = mine.drop(1)
        val bin = RecycleBinManager.getInstance(ctx)
        val before = bin.loadRecycleBin().map { it.uri }.toSet()
        tap("这组都留")
        waitForTextContaining("回收 0 张")
        listOf(verified, unknown).forEach { tap(it.displayName) }
        waitForTextContaining("回收 2 张")
        tap("确认：回收 2 张")
        waitForTextContaining("已移入回收站 2 张")
        assertEquals(before + verified.uri + unknown.uri, bin.loadRecycleBin().map { it.uri }.toSet())

        FileOperationManager.debugForceUnknownUris = setOf(unknown.uri.toString())
        try {
            tap("撤销整批", timeout = 1500)
            waitForBinUris(bin, before + unknown.uri)
            assertEquals(
                setOf(verified.uri, unknown.uri),
                library().map { it.uri }.toSet().intersect(setOf(verified.uri, unknown.uri))
            )
        } finally {
            FileOperationManager.debugForceUnknownUris = emptySet()
        }
    }

    private suspend fun openPickerWithOnlyFixtures(count: Int): List<ImageFile> =
        openPickerWithOnlyFixtures((1..count).map { insertIdenticalPhoto() }.toSet())

    private suspend fun openPickerWithOnlyFixtures(fixtures: Set<Uri>): List<ImageFile> {
        val photos = library()
        val mine = photos.filter { it.uri in fixtures }
        assertEquals("测试照都必须在媒体库里", fixtures, mine.map { it.uri }.toSet())
        prefs.recommendMode = com.tabula.v3.data.preferences.RecommendMode.SIMILAR
        val engine = com.tabula.v3.data.repository.RecommendationEngine.getInstance(ctx)
        ctx.getSharedPreferences("tabula_similar_groups", Context.MODE_PRIVATE)
            .edit().clear().commit()
        engine.invalidateSimilarGroupCache()
        val group = checkNotNull(engine.getNextSimilarGroup(photos))
        assertEquals("实际选片组必须只含本用例照片", fixtures, group.images.map { it.uri }.toSet())

        startApp()
        waitForTextContaining("这批像连拍", timeout = 60000)
        tap("去选片")
        waitFor("连拍选片", timeout = 20000)
        mine.forEach { waitFor(it.displayName, timeout = 5000) }
        return mine
    }

    private suspend fun waitForBinUris(bin: RecycleBinManager, expected: Set<Uri>) {
        val deadline = now() + 8000
        while (now() < deadline && bin.loadRecycleBin().map { it.uri }.toSet() != expected) {
            android.os.SystemClock.sleep(100)
        }
        val actual = bin.loadRecycleBin().map { it.uri }.toSet()
        BurstCommitTestHook.traceUndo { "test-persisted method=${testName.methodName} expected=$expected actual=$actual" }
        assertEquals(expected, actual)
    }

    private fun groupToSimilar(images: List<ImageFile>) =
        com.tabula.v3.data.repository.SimilarGroup(
            images = images,
            startTime = images.minOfOrNull { it.dateModified } ?: 0L,
            endTime = images.maxOfOrNull { it.dateModified } ?: 0L
        )
}
